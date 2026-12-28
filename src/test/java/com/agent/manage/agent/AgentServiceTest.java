package com.agent.manage.agent;

import com.agent.manage.monitor.MonitorRuleService;

import com.agent.manage.common.ApiException;
import com.agent.manage.conversation.ConversationService;
import com.agent.manage.memory.MemoryService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 只使用独立测试库，验证角色标识、删除确认范围和数据可见性。 */
class AgentServiceTest {
    private final Clock clock = mock(Clock.class);
    private JdbcTemplate jdbc;
    private AgentService agents;
    private MemoryService memories;
    private ConversationService conversations;

    @BeforeEach
    void prepare(@TempDir Path directory) {
        var source = new DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("roles.db") + "?foreign_keys=on");
        new ResourceDatabasePopulator(new ClassPathResource("db/schema.sql")).execute(source);
        jdbc = new JdbcTemplate(source);
        agents = new AgentService(jdbc, clock, mock(MonitorRuleService.class));
        memories = new MemoryService(jdbc, agents);
        conversations = new ConversationService(jdbc, agents, memories);
    }

    /** 同名角色必须有不同运行身份。搜索中的 % 和 _ 不能被当作通配符。 */
    @Test
    void isolatesSameNamesAndFiltersByState() {
        var first = agents.create(new AgentService.Create("编辑%_A", null, "撰写文字", null));
        var second = agents.create(new AgentService.Create("编辑%_A", "文章排版", "排版", false));
        assertEquals(first.id(), UUID.fromString(first.id()).toString());
        assertNotEquals(first.id(), second.id());
        assertTrue(first.enabled());
        assertEquals("", first.description());
        assertEquals("DISABLED", second.status());
        assertEquals(List.of(first), agents.list("编辑%_a", "IDLE", true));
        assertEquals(List.of(second), agents.list("排版", null, false));
        assertTrue(agents.list("编辑%%", null, null).isEmpty());
        assertTrue(agents.list("编辑", "DISABLED", true).isEmpty());
        String session = conversations.create(first.id(), "稿件").id();
        assertThrows(ApiException.class, () -> conversations.requireOwned(second.id(), session));
        agents.setEnabled(first.id(), false);
        assertEquals(session, conversations.list(first.id(), 5, 0).getFirst().id());
        assertEquals(409, assertThrows(ApiException.class, () -> conversations.create(first.id(), "新稿")).status());
        agents.update(first.id(), new AgentService.Profile("更名", "", "更新偏好"));
        assertEquals("更名", agents.setEnabled(first.id(), true).name());
        assertEquals(first.id(), conversations.create(first.id(), "新稿").agentId());
    }

    /** 未核对的项目操作需要能回到原角色和会话，确认其实际影响。 */
    @Test
    void keepsTheProjectReviewEntryAccessible() {
        jdbc.update("INSERT INTO project(id,name,root_path,root_key,created_at,updated_at) VALUES ('p','项目','a','a',1,1)");
        String chat = conversations.create("writer", "项目会话", "p").id();
        jdbc.update("""
            INSERT INTO task(id,agent_id,conversation_id,status,goal,created_at,project_id)
            VALUES ('t','writer',?,'PENDING_REVIEW','核对',1,'p')
            """, chat);
        var preview = agents.preview("writer");
        assertEquals(List.of("t"), preview.activeTaskIds());
        assertEquals("ACTIVE_TASKS", assertThrows(ApiException.class,
            () -> agents.delete("writer", preview.deletionToken())).code());
        assertThrows(ApiException.class, () -> conversations.archive("writer", chat, true));
        assertThrows(ApiException.class, () -> agents.setEnabled("writer", false));
    }

    /** 已删除角色不可再查询，已保存的业务记录仍在。 */
    @Test
    void hidesAllResourcesWithoutErasingRecordsOnDelete() {
        String id = conversations.create("writer", "正文").id();
        var input = new MemoryService.Input("PREFERENCE", "第一人称");
        String memoryId = memories.create("writer", input).id();
        var before = agents.preview("writer");
        assertEquals(1, before.memoryCount());
        assertEquals(1, before.conversationCount());
        assertEquals("agents/writer", before.directory());
        assertEquals(409, assertThrows(ApiException.class,
            () -> agents.delete("designer", before.deletionToken())).status());
        agents.delete("writer", before.deletionToken());
        assertEquals(404, assertThrows(ApiException.class,
            () -> agents.delete("writer", before.deletionToken())).status());
        assertTrue(new AgentService(jdbc, mock(MonitorRuleService.class)).list().stream().noneMatch(role -> "writer".equals(role.id())));
        assertThrows(ApiException.class, () -> conversations.context("writer"));
        assertThrows(ApiException.class, () -> conversations.requireOwned("writer", id));
        assertThrows(ApiException.class, () -> memories.update("writer", memoryId, input));
        assertThrows(ApiException.class, () -> memories.delete("writer", memoryId));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM agent_memory WHERE id=?", Integer.class, memoryId));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM conversation WHERE id=?", Integer.class, id));
        assertEquals("designer", agents.get("designer").id());
    }

    /** 同角色重新预览、过期或影响范围变化时，都需要用户查看最新预览。 */
    @Test
    void invalidatesOutdatedConfirmation() {
        String old = agents.preview("writer").deletionToken();
        var current = agents.preview("writer");
        assertThrows(ApiException.class, () -> agents.delete("writer", old));
        when(clock.millis()).thenReturn(current.expiresAt());
        assertThrows(ApiException.class, () -> agents.delete("writer", current.deletionToken()));
        var next = agents.preview("writer");
        memories.create("writer", new MemoryService.Input("DECISION", "角色姓名"));
        assertThrows(ApiException.class, () -> agents.delete("writer", next.deletionToken()));
        var edited = agents.preview("writer");
        agents.update("writer", new AgentService.Profile("新的名称", "", "更新"));
        assertThrows(ApiException.class, () -> agents.delete("writer", edited.deletionToken()));
        assertEquals("新的名称", agents.get("writer").name());
    }

    /** 预览需要列出活动任务，停用、删除和归档都不能隐式中断这些任务。 */
    @Test
    void blocksMutationsWhileTasksAreActive() {
        String id = conversations.create("writer", "排队测试").id();
        for (String status : List.of("QUEUED", "RUNNING", "INTERRUPTING")) {
            jdbc.update("""
                INSERT INTO task(id, agent_id, conversation_id, goal, status, created_at)
                VALUES (?, 'writer', ?, '测试', ?, 10)
                """, status, id, status);
        }
        var preview = agents.preview("writer");
        assertEquals(3, preview.taskCount());
        assertEquals(3, preview.activeTaskCount());
        assertTrue(preview.activeTaskIds().containsAll(List.of("QUEUED", "RUNNING", "INTERRUPTING")));
        assertEquals(409, assertThrows(ApiException.class, () -> agents.setEnabled("writer", false)).status());
        assertEquals(409, assertThrows(ApiException.class, () -> conversations.archive("writer", id, true)).status());
        assertEquals(409, assertThrows(ApiException.class,
            () -> agents.delete("writer", preview.deletionToken())).status());
        jdbc.update("UPDATE task SET status='COMPLETED' WHERE conversation_id=?", id);
        assertThrows(ApiException.class, () -> agents.delete("writer", preview.deletionToken()));
        assertTrue(agents.get("writer").enabled());
    }
}
