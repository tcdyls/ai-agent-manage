package com.agent.manage.task;

import com.agent.manage.agent.AgentService;
import com.agent.manage.approval.ApprovalService;
import com.agent.manage.artifact.ArtifactService;
import com.agent.manage.common.ApiException;
import com.agent.manage.common.Events;
import com.agent.manage.monitor.MonitorRuleService;
import com.agent.manage.notification.NotificationService;
import com.agent.manage.task.TaskCheckpointService.Input;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 在真实数据库中验证旧进度兼容、回退边界和提交后的通知。 */
class TaskCheckpointServiceTest {
    private final Events events = mock(Events.class);
    private final Input input = new Input(List.of("大纲", "初稿"), List.of("定稿配色"), "先校对");
    private JdbcTemplate jdbc;
    private TaskCheckpointService checkpoints;
    private TaskStore tasks;
    private AgentService agents;
    private TransactionTemplate tx;

    @BeforeEach
    void prepare(@TempDir Path dir) {
        var data = new DriverManagerDataSource("jdbc:sqlite:" + dir.resolve("steps.db") + "?foreign_keys=on");
        new ResourceDatabasePopulator(new ClassPathResource("db/schema.sql")).execute(data);
        jdbc = new JdbcTemplate(data);
        agents = new AgentService(jdbc, mock(MonitorRuleService.class));
        tasks = new TaskStore(jdbc, mock(ApprovalService.class), mock(NotificationService.class));
        checkpoints = new TaskCheckpointService(jdbc, tasks, agents, mock(ArtifactService.class), events);
        tx = new TransactionTemplate(new DataSourceTransactionManager(data));
        tx.executeWithoutResult(status -> {
            jdbc.update("""
                INSERT INTO conversation(id,agent_id,title,created_at)
                VALUES ('one','writer','原会话',1),('two','writer','新会话',1),('other','designer','设计',1)
                """);
            jdbc.update("""
                INSERT INTO task(id,agent_id,conversation_id,status,goal,progress,created_at,error_code)
                VALUES ('a','writer','one','COMPLETED','写大纲','初稿摘要',1,NULL),
                       ('b','writer','one','FAILED','润色','',1,'RESUME_FAILED'),
                       ('c','writer','two','COMPLETED','全新任务','',2,NULL),
                       ('d','designer','other','COMPLETED','其他角色','',2,NULL)
                """);
        });
    }

    @Test
    void keepsLastKnownStepsOnResumeFailureAndRespectsRowOrder() {
        tx.executeWithoutResult(t -> checkpoints.save("writer", "a", input));
        var current = checkpoints.get("writer", "b");
        assertEquals("a", current.checkpointTaskId());
        assertEquals("润色", current.goal());
        assertEquals("初稿摘要", current.progress());
        assertEquals("RESUME_FAILED", current.errorCode());
        assertEquals(input.completedSteps(), current.completedSteps());
        assertTrue(checkpoints.context(tasks.get("writer", "b")).contains("先校对"));
        assertEquals("", checkpoints.context(tasks.get("writer", "c")));
        assertEquals("", checkpoints.context(tasks.get("designer", "d")));
        assertEquals(404, assertThrows(ApiException.class, () -> checkpoints.get("designer", "a")).status());
        tx.executeWithoutResult(t -> checkpoints.save("writer", "b", new Input(List.of(), List.of(), "")));
        assertEquals("", checkpoints.get("writer", "b").nextStep());
        assertEquals("先校对", checkpoints.get("writer", "a").nextStep());
        tasks.saveProgress("writer", "a", "已更新");
        assertEquals("已更新", checkpoints.get("writer", "a").progress());
        assertEquals(input.pendingDecisions(), checkpoints.get("writer", "a").pendingDecisions());
        verify(events, times(2)).send(eq("task.checkpoint.changed"), any());
    }

    @Test
    void rollbackPublishesNothingAndArchivedConversationRejectsEdits() {
        tx.executeWithoutResult(t -> {
            checkpoints.save("writer", "a", input);
            t.setRollbackOnly();
        });
        assertNull(checkpoints.get("writer", "a").updatedAt());
        verifyNoInteractions(events);
        jdbc.update("UPDATE conversation SET archived_at=3 WHERE id='one'");
        assertEquals("CONVERSATION_ARCHIVED", assertThrows(ApiException.class,
            () -> tx.execute(t -> checkpoints.save("writer", "a", input))).code());
    }

    @Test
    void editsInvalidateDeletionScopeAndDeletedOwnerIsHidden() {
        tx.executeWithoutResult(t -> checkpoints.save("writer", "a", input));
        var before = agents.preview("writer");
        assertEquals(1L, before.checkpointCount());
        var old = checkpoints.get("writer", "a");
        tx.executeWithoutResult(t -> checkpoints.save("writer", "a", input));
        assertTrue(checkpoints.get("writer", "a").updatedAt() > old.updatedAt());
        assertThrows(ApiException.class, () -> agents.delete("writer", before.deletionToken()));
        agents.delete("writer", agents.preview("writer").deletionToken());
        assertEquals(404, assertThrows(ApiException.class, () -> checkpoints.get("writer", "a")).status());
    }
}
