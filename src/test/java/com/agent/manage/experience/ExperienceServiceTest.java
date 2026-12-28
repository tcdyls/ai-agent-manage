package com.agent.manage.experience;

import com.agent.manage.agent.AgentService;
import com.agent.manage.approval.ApprovalService;
import com.agent.manage.common.ApiErrors;
import com.agent.manage.common.ApiException;
import com.agent.manage.common.Events;
import com.agent.manage.experience.ExperienceService.Draft;
import com.agent.manage.experience.ExperienceService.Experience;
import com.agent.manage.monitor.MonitorRuleService;
import com.agent.manage.notification.NotificationService;
import com.agent.manage.task.TaskStore;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 使用真实的单连接 SQLite，验证经验的来源、版本、提交边界和上下文隔离。 */
class ExperienceServiceTest {
    private static final Draft INPUT = new Draft(null, null, "ADOPTED", "实际完成", "仅本角色经验");
    private final Events events = mock(Events.class);
    private HikariDataSource source;
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private AgentService agents;
    private ExperienceService service;

    /** 使用项目建表脚本和默认角色，不读取或修改本机业务数据。 */
    @BeforeEach
    void prepare() {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:sqlite::memory:");
        config.addDataSourceProperty("foreign_keys", "on");
        config.setMaximumPoolSize(1);
        source = new HikariDataSource(config);
        new ResourceDatabasePopulator(new ClassPathResource("db/schema.sql")).execute(source);
        jdbc = new JdbcTemplate(source);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        agents = new AgentService(jdbc, mock(MonitorRuleService.class));
        var tasks = new TaskStore(jdbc, mock(ApprovalService.class), mock(NotificationService.class));
        service = new ExperienceService(jdbc, tasks, agents, events);
        jdbc.update("""
            INSERT INTO conversation(id,agent_id,title,created_at) VALUES ('chat','writer','会话',1)
            """);
        task("task", null);
    }

    @AfterEach
    void close() {
        source.close();
    }

    /** 监控来源必须同时匹配任务来源标识和建议反向关联。 */
    private void task(String id, String advice) {
        jdbc.update("""
            INSERT INTO task(id,agent_id,conversation_id,status,goal,created_at,source_type,source_id)
            VALUES (?,'writer','chat','COMPLETED','原任务内容不注入',1,?,?)
            """, id, advice == null ? "USER" : "MONITOR", advice);
    }

    private Experience save(String task, Draft draft) {
        return tx.execute(t -> service.save("writer", task, draft));
    }

    private Experience confirm(Experience value) {
        return tx.execute(t -> service.confirm("writer", value.sourceTaskId(), value.id(), value.version()));
    }

    /** 同一角色的项目经验不能自动流入另一个项目或无项目对话。 */
    @Test
    void confirmedProjectExperienceStaysInItsProject() {
        jdbc.update("""
            INSERT INTO project(id,name,root_path,root_key,created_at,updated_at)
            VALUES ('p1','项目一','one','one',1,1),('p2','项目二','two','two',1,1)
            """);
        jdbc.update("UPDATE conversation SET project_id='p1' WHERE id='chat'");
        jdbc.update("UPDATE task SET project_id='p1' WHERE id='task'");
        confirm(save("task", INPUT));
        assertTrue(service.context("writer", null, "p1").contains(INPUT.conclusion()));
        assertTrue(service.context("writer", null, "p2").isEmpty());
        assertTrue(service.context("writer", null).isEmpty());
        assertTrue(service.context("designer", null, "p1").isEmpty());
    }

    /** 旧页面重试确认或编辑时，既要匹配版本，也要匹配当前任务上的这条记录。 */
    @Test
    void editingRevokesConfirmationAndRecreatingCannotReuseOldDecision() {
        Experience first = save("task", INPUT);
        assertEquals("DRAFT", first.status());
        assertEquals(1, first.version());
        assertNull(first.confirmedAt());
        assertNull(first.adviceId());
        assertTrue(service.context("writer", null).isEmpty());
        assertEquals("EXPERIENCE_VERSION_CONFLICT", assertThrows(ApiException.class, () -> save("task", INPUT)).code());
        Experience confirmed = confirm(first);
        assertEquals("CONFIRMED", confirmed.status());
        assertNotNull(confirmed.confirmedAt());
        assertEquals(confirmed, confirm(first));
        verify(events).send("experience.changed", Map.of("agentId", "writer", "taskId", "task",
            "experienceId", first.id(), "status", "CONFIRMED", "version", 1));
        assertTrue(service.context("writer", null).contains(INPUT.conclusion()));
        assertFalse(service.context("writer", null).contains("原任务内容"));
        assertTrue(service.context("designer", null).isEmpty());
        var edit = new Draft(first.id(), 1, "NOT_ADOPTED", "结果不同", "新结论");
        Experience second = save("task", edit);
        assertEquals(2, second.version());
        assertNull(second.confirmedAt());
        assertTrue(service.context("writer", null).isEmpty());
        assertThrows(ApiException.class, () -> confirm(first));
        assertThrows(ApiException.class, () -> save("task", edit));
        confirm(second);
        assertTrue(service.context("writer", null).contains("新结论"));
        tx.executeWithoutResult(t -> service.delete("writer", "task"));
        assertTrue(service.context("writer", null).isEmpty());
        assertEquals("EXPERIENCE_NOT_FOUND", assertThrows(ApiException.class,
            () -> service.get("writer", "task")).code());
        Experience recreated = save("task", INPUT);
        assertNotEquals(first.id(), recreated.id());
        assertThrows(ApiException.class, () -> confirm(first));
        assertThrows(ApiException.class, () -> save("task", edit));
        assertEquals(recreated, service.get("writer", "task"));
    }

    /** 未提交的数据不推送。即使经验总数未变，内容变更也必须重新预览角色删除。 */
    @Test
    void onlyCommittedChangesEmitMetadataAndInvalidateTheDeletionPreview() {
        tx.executeWithoutResult(t -> {
            service.save("writer", "task", INPUT);
            t.setRollbackOnly();
        });
        verifyNoInteractions(events);
        assertEquals(0, service.list("writer", null, 1, 20).total());
        Experience draft = save("task", INPUT);
        String token = agents.preview("writer").deletionToken();
        save("task", new Draft(draft.id(), draft.version(), "PARTIALLY_ADOPTED", "执行一半", "调整方案"));
        assertEquals("DELETION_PREVIEW_INVALID", assertThrows(ApiException.class,
            () -> agents.delete("writer", token)).code());
        verify(events).send("experience.changed", Map.of("agentId", "writer", "taskId", "task",
            "experienceId", draft.id(), "status", "DRAFT", "version", 2));
    }

    /** 来源必须是本角色已完成的任务，确认、读取和删除都受同样的角色隔离约束。 */
    @Test
    void rejectsWrongOwnerAndUnfinishedSources() {
        jdbc.update("UPDATE task SET status='PENDING_REVIEW' WHERE id='task'");
        assertEquals("EXPERIENCE_SOURCE_INVALID", assertThrows(ApiException.class, () -> save("task", INPUT)).code());
        jdbc.update("UPDATE task SET status='COMPLETED' WHERE id='task'");
        assertThrows(ApiException.class, () -> service.save("designer", "task", INPUT));
        Experience draft = save("task", INPUT);
        assertThrows(ApiException.class, () -> service.get("designer", "task"));
        assertThrows(ApiException.class, () -> service.confirm("designer", "task", draft.id(), 1));
        assertThrows(ApiException.class, () -> service.delete("designer", "task"));
        assertEquals(0, service.list("designer", null, 1, 20).total());
        assertEquals(List.of(draft), service.list("writer", "DRAFT", 1, 1).items());
        assertTrue(service.list("writer", "CONFIRMED", 1, 1).items().isEmpty());
        assertThrows(ApiException.class, () -> service.list("writer", "UNKNOWN", 1, 1));
        assertThrows(ApiException.class, () -> service.list("writer", null, 0, 1));
        confirm(draft);
        jdbc.update("UPDATE agent SET deleted_at=100 WHERE id='writer'");
        assertTrue(service.context("writer", null).isEmpty());
        assertThrows(ApiException.class, () -> service.list("writer", null, 1, 20));
        assertThrows(ApiException.class, () -> service.get("writer", "task"));
    }

    /** 创建同一规则不同版本的监控任务及其已校验结果。 */
    private void monitor(String id, String rule, int version) {
        task(id, id);
        jdbc.update("""
            INSERT OR IGNORE INTO monitor_rule(id,agent_id,name,target,metric,unit,direction,warning_threshold,
                critical_threshold,recovery_threshold,ttl_seconds,goal,version,status,created_at,updated_at)
            VALUES (?,'writer','补给','背包','余粮','份','BELOW',30,15,40,60,'返程',?,'ENABLED',1,1)
            """, rule, version);
        jdbc.update("""
            INSERT INTO monitor_event(id,rule_id,rule_version,type,context,created_at)
            VALUES (?,?,?,'WARNING','{}',1)
            """, id, rule, version);
        jdbc.update("""
            INSERT INTO monitor_advice(id,rule_id,event_id,attempt,task_id,status,summary,recommendation,
                reason,alternative,created_at,started_at,finished_at)
            VALUES (?,?,?,1,?,'VALID','风险','返程','补给不足','回补',1,2,3)
            """, id, rule, id, id);
    }

    /** 恢复后可记录曾有效的建议，下一次分析仅可使用相同角色、规则和版本的经验。 */
    @Test
    void monitorContextUsesOnlyConfirmedHistoryForTheSameRuleAndVersion() {
        monitor("old", "r", 1);
        monitor("current", "r", 1);
        monitor("other", "separate", 1);
        jdbc.update("UPDATE monitor_advice SET status='EXPIRED',expired_at=4 WHERE id='old'");
        confirm(save("task", INPUT));
        Experience history = confirm(save("old", new Draft(null, null, "ADOPTED", "按时返程", "先确认补给")));
        assertEquals("old", history.adviceId());
        assertFalse(service.context("writer", null).contains("先确认补给"));
        String context = service.context("writer", "current");
        assertTrue(context.contains("先确认补给"));
        assertFalse(context.contains(INPUT.conclusion()));
        assertTrue(service.context("designer", "current").isEmpty());
        assertTrue(service.context("writer", "other").isEmpty());
        jdbc.update("UPDATE monitor_rule SET version=2 WHERE id='r'");
        monitor("new", "r", 2);
        assertTrue(service.context("writer", "current").isEmpty());
        assertTrue(service.context("writer", "new").isEmpty());
        confirm(save("new", INPUT));
        assertTrue(service.context("writer", "new").contains(INPUT.conclusion()));
        jdbc.update("UPDATE monitor_rule SET deleted_at=5 WHERE id='r'");
        assertTrue(service.context("writer", "new").isEmpty());
        tx.executeWithoutResult(t -> service.delete("writer", "old"));
    }

    /** 迟到结果、无效建议、任务来源不匹配或确认前规则已删除，都不能写成可注入经验。 */
    @Test
    void rejectsUnverifiedOrMismatchedEvidenceAndRechecksOnConfirmation() {
        monitor("bad", "r", 1);
        monitor("valid", "r", 1);
        jdbc.update("UPDATE monitor_advice SET status='FAILED' WHERE id='bad'");
        assertThrows(ApiException.class, () -> save("bad", INPUT));
        jdbc.update("UPDATE monitor_advice SET status='EXPIRED',summary=NULL WHERE id='bad'");
        assertThrows(ApiException.class, () -> save("bad", INPUT));
        jdbc.update("UPDATE task SET source_id='valid' WHERE id='bad'");
        assertThrows(ApiException.class, () -> save("bad", INPUT));
        Experience draft = save("valid", INPUT);
        jdbc.update("UPDATE monitor_rule SET deleted_at=10 WHERE id='r'");
        assertThrows(ApiException.class, () -> confirm(draft));
        assertEquals("DRAFT", service.get("writer", "valid").status());
    }

    /** 先限制最近五条，再按字符预算保留完整经验，防止结论被截断。 */
    @Test
    void limitsContextAndPreservesPaginationTotals() {
        for (int i = 0; i < 6; i++) {
            String id = "short" + i;
            task(id, null);
            confirm(save(id, new Draft(null, null, "ADOPTED", "结果", id)));
        }
        String context = service.context("writer", null);
        assertFalse(context.contains("short0"));
        assertTrue(context.contains("short1"));
        assertTrue(context.contains("short5"));
        var beyond = service.list("writer", null, 4, 2);
        assertTrue(beyond.items().isEmpty());
        assertEquals(6, beyond.total());
        Draft longDraft = new Draft(null, null, "ADOPTED", "甲".repeat(1000), "乙".repeat(1000));
        task("long", null);
        confirm(save("task", longDraft));
        confirm(save("long", longDraft));
        context = service.context("writer", null);
        assertTrue(context.length() <= 4000);
        assertTrue(context.contains(longDraft.conclusion()));
    }

    /** 确认请求不得夹带正文或使用可被强制转换的非整数版本，草稿也不得伪造建议来源。 */
    @Test
    void checksHeadersAndRejectsInvalidBodiesBeforeWriting() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(new ExperienceController(service))
            .setControllerAdvice(new ApiErrors()).build();
        String path = "/api/tasks/task/experience";
        mvc.perform(get(path)).andExpect(status().isBadRequest());
        mvc.perform(get("/api/agents/writer/experiences")).andExpect(status().isOk());
        for (String input : List.of("""
            {"experienceId":"e","version":1.5}
            """, """
            {"experienceId":"e","version":"1"}
            """, """
            {"experienceId":"e","version":1,"conclusion":"其他正文"}
            """)) {
            mvc.perform(post(path + "/confirm").header("X-Agent-Id", "writer")
                .contentType(MediaType.APPLICATION_JSON).content(input)).andExpect(status().isBadRequest());
        }
        mvc.perform(put(path).header("X-Agent-Id", "writer").contentType(MediaType.APPLICATION_JSON).content("""
            {"adoption":"ADOPTED","actualResult":"实际结果","conclusion":"结论","adviceId":"other"}
            """)).andExpect(status().isBadRequest());
        verifyNoInteractions(events);
    }
}
