package com.agent.manage.conversation;

import com.agent.manage.monitor.MonitorRuleService;
import static org.mockito.Mockito.mock;

import com.agent.manage.agent.AgentService;
import com.agent.manage.common.ApiException;
import com.agent.manage.memory.MemoryService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 使用正式建表脚本验证隔离边界，不连接用户的应用数据库。 */
class ConversationServiceTest {
    private JdbcTemplate jdbc;
    private AgentService agents;
    private MemoryService memories;
    private ConversationService conversations;

    /** 每条用例独立建库，保证二次初始化不会依赖运行顺序。 */
    @BeforeEach
    void prepare(@TempDir Path directory) {
        var dataSource = new DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("test.db")
            + "?foreign_keys=on");
        new ResourceDatabasePopulator(new ClassPathResource("db/schema.sql")).execute(dataSource);
        jdbc = new JdbcTemplate(dataSource);
        agents = new AgentService(jdbc, mock(MonitorRuleService.class));
        memories = new MemoryService(jdbc, agents);
        conversations = new ConversationService(jdbc, agents, memories);
    }

    /** 角色改名后，原会话和已确认记忆继续属于原角色，旧会话内容不注入新线程。 */
    @Test
    void rebuildsOnlyConfirmedRoleContextAfterRestart() {
        var session = conversations.create("writer", "W-OLD-SESSION");
        assertNull(conversations.requireOwned("writer", session.id()));
        jdbc.update("UPDATE conversation SET thread_id = ? WHERE id = ?", "thread-w", session.id());
        memories.create("writer", new MemoryService.Input("PREFERENCE", "W-PREF"));
        memories.create("writer", new MemoryService.Input("DECISION", "W-DECISION"));
        memories.create("designer", new MemoryService.Input("PREFERENCE", "D-PREF"));
        agents.update("writer", new AgentService.Profile("新名字", "新职责", "角色指令"));

        var restoredAgents = new AgentService(jdbc, mock(MonitorRuleService.class));
        var restored = new ConversationService(jdbc, restoredAgents, new MemoryService(jdbc, restoredAgents));
        assertEquals("thread-w", restored.requireOwned("writer", session.id()));
        assertEquals("新名字", restoredAgents.get("writer").name());
        assertTrue(restored.list("designer", 50, 0).isEmpty());
        String context = restored.context("writer");
        assertTrue(context.contains("W-PREF"));
        assertTrue(context.contains("W-DECISION"));
        assertTrue(context.contains("角色指令"));
        assertFalse(context.contains("D-PREF"));
        assertFalse(context.contains("W-OLD-SESSION"));
        assertFalse(restored.context("designer").contains("W-PREF"));
    }

    /** 校验更新和删除同样限定角色，且修改后的上下文立即生效。 */
    @Test
    void preventsForeignMemoryEditsAndRebuildsAfterCorrections() {
        var memory = memories.create("writer", new MemoryService.Input("PREFERENCE", "first-rule"));
        var correction = new MemoryService.Input("DECISION", "final-rule");
        assertThrows(ApiException.class, () -> memories.update("designer", memory.id(), correction));
        assertThrows(ApiException.class, () -> memories.delete("designer", memory.id()));
        assertEquals(List.of(memory), memories.list("writer"));
        var updated = memories.update("writer", memory.id(), correction);
        assertEquals(memory.createdAt(), updated.createdAt());
        assertTrue(conversations.context("writer").contains("final-rule"));
        assertFalse(conversations.context("writer").contains("first-rule"));
        memories.delete("writer", memory.id());
        assertFalse(conversations.context("writer").contains("final-rule"));
        assertThrows(ApiException.class, () -> memories.delete("writer", memory.id()));
    }

    /** 新会话尚未绑定 Thread 时也必须拒绝其他角色读取。 */
    @Test
    void rejectsUnknownAgentsAndCrossRoleReads() {
        String id = conversations.create("writer", "计划").id();
        var error = assertThrows(ApiException.class, () -> conversations.requireOwned("designer", id));
        assertEquals(404, error.status());
        assertEquals("CONVERSATION_NOT_FOUND", error.code());
        assertThrows(ApiException.class, () -> conversations.messages("designer", id, 50, 0));
        assertThrows(ApiException.class, () -> conversations.create("unknown", "计划"));
        assertThrows(ApiException.class, () -> memories.list("unknown"));
        assertThrows(ApiException.class, () -> agents.get("unknown"));
    }

    /** 同毫秒追加消息时，以标识分页；活动状态优先返回正在执行的任务。 */
    @Test
    void readsOrderedHistoryAndLatestTaskWithoutLeakingProgressIntoContext() {
        String id = conversations.create("writer", "故事大纲").id();
        assertEquals("IDLE", agents.get("writer").status());
        jdbc.update("""
            INSERT INTO task (id, agent_id, conversation_id, status, goal, progress, created_at)
            VALUES ('t1', 'writer', ?, 'RUNNING', '起草', 'W-PROGRESS', 10),
                   ('t2', 'writer', ?, 'QUEUED', '润色', '', 10)
            """, id, id);
        jdbc.update("""
            INSERT INTO message (conversation_id, task_id, role, content, created_at)
            VALUES (?, 't1', 'USER', 'W-QUESTION', 10), (?, 't1', 'ASSISTANT', 'W-ANSWER', 10)
            """, id, id);
        assertEquals("RUNNING", agents.get("writer").status());
        assertEquals("IDLE", agents.get("designer").status());
        assertEquals("t2", conversations.list("writer", 1, 0).getFirst().lastTaskId());
        assertEquals("QUEUED", conversations.list("writer", 1, 0).getFirst().lastTaskStatus());
        String nextId = conversations.messages("writer", id, 1, 0).getFirst().id();
        var secondPage = conversations.messages("writer", id, 50, Long.parseLong(nextId));
        assertEquals(1, secondPage.size());
        assertEquals("W-ANSWER", secondPage.getFirst().content());
        String context = conversations.context("writer");
        assertFalse(context.contains("W-PROGRESS"));
        assertFalse(context.contains("W-ANSWER"));
        assertFalse(context.contains("W-QUESTION"));
        assertThrows(ApiException.class, () -> conversations.messages("designer", id, 100, 0));
    }

    /** 归档历史可读且不能改名；其他会话有活动任务，也不应阻止本会话归档。 */
    @Test
    void preservesThreadAndMessagesAcrossArchiveAndRename() {
        String past = conversations.create("writer", "第一章").id();
        String active = conversations.create("writer", "第二章").id();
        jdbc.update("UPDATE conversation SET thread_id = ? WHERE id = ?", "thread-a", past);
        jdbc.update("""
            INSERT INTO task (id, agent_id, conversation_id, status, goal, created_at)
            VALUES ('done', 'writer', ?, 'COMPLETED', '定稿', 10), ('running', 'writer', ?, 'RUNNING', '润色', 11)
            """, past, active);
        jdbc.update("""
            INSERT INTO message (conversation_id, task_id, role, content, created_at)
            VALUES (?, 'done', 'ASSISTANT', '第一章内容', 11)
            """, past);
        assertThrows(ApiException.class, () -> conversations.rename("designer", past, "错误归属"));
        assertThrows(ApiException.class, () -> conversations.archive("designer", past, true));
        assertEquals("第一章定稿", conversations.rename("writer", past, "第一章定稿").title());
        var archived = conversations.archive("writer", past, true);
        assertTrue(archived.archived());
        assertEquals("thread-a", archived.threadId());
        assertEquals("COMPLETED", archived.lastTaskStatus());
        assertEquals("done", archived.lastTaskId());
        assertEquals(archived, conversations.archive("writer", past, true));
        assertEquals(active, conversations.list("writer", 5, 0).getFirst().id());
        assertEquals(List.of(archived), conversations.list("writer", true, 5, 0));
        assertEquals("第一章内容", conversations.messages("writer", past, 50, 0).getFirst().content());
        var error = assertThrows(ApiException.class, () -> conversations.rename("writer", past, "不能修改"));
        assertEquals("CONVERSATION_ARCHIVED", error.code());
        assertThrows(ApiException.class, () -> conversations.archive("designer", past, false));
        var restored = conversations.archive("writer", past, false);
        assertNull(restored.archivedAt());
        assertFalse(restored.archived());
        assertEquals("第一章定稿", restored.title());
        assertEquals("thread-a", restored.threadId());
        assertTrue(conversations.list("writer", true, 5, 0).isEmpty());
    }
}
