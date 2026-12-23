package com.agent.manage.handoff;

import com.agent.manage.agent.AgentService;
import com.agent.manage.approval.ApprovalService;
import com.agent.manage.artifact.ArtifactService;
import com.agent.manage.common.ApiErrors;
import com.agent.manage.common.ApiException;
import com.agent.manage.common.Events;
import com.agent.manage.config.PlatformProperties;
import com.agent.manage.conversation.ConversationService;
import com.agent.manage.handoff.HandoffService.Request;
import com.agent.manage.memory.MemoryService;
import com.agent.manage.monitor.MonitorRuleService;
import com.agent.manage.notification.NotificationService;
import com.agent.manage.task.TaskService;
import com.agent.manage.task.TaskStore;
import com.agent.manage.task.TaskStore.Task;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 使用单连接 SQLite 和真实的会话、审批及任务存储，隔离授权、调度和通知投递。 */
class HandoffServiceTest {
    private static final String SUMMARY = "封面只保留这句话。";
    private static final Request REQUEST = new Request("designer", "设计封面", "SUMMARY", SUMMARY, null, null, null);
    private final TaskService tasks = mock(TaskService.class);
    private final NotificationService notifications = mock(NotificationService.class);
    private final Clock clock = mock(Clock.class);
    @TempDir
    Path directory;
    private HikariDataSource source;
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private AgentService agents;
    private ConversationService conversations;
    private TaskStore store;
    private ApprovalService approvals;
    private ArtifactService artifacts;
    private HandoffService handoffs;
    private String chat;
    private String taskId;

    @BeforeEach
    void setup() {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:sqlite::memory:");
        config.addDataSourceProperty("foreign_keys", "on");
        config.setMaximumPoolSize(1);
        source = new HikariDataSource(config);
        new ResourceDatabasePopulator(new ClassPathResource("db/schema.sql")).execute(source);
        jdbc = new JdbcTemplate(source);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        artifacts = new ArtifactService(jdbc, new PlatformProperties(directory, null, ""));
        approvals = new ApprovalService(jdbc, tx, artifacts, notifications, mock(Events.class),
            mock(ApplicationEventPublisher.class));
        agents = new AgentService(jdbc, mock(MonitorRuleService.class));
        conversations = new ConversationService(jdbc, agents, mock(MemoryService.class));
        store = new TaskStore(jdbc, approvals, notifications);
        when(clock.millis()).thenReturn(1000L);
        when(tasks.prepareDerived()).thenReturn(7L);
        handoffs = newService();
        chat = conversations.create("writer", "源会话").id();
        Task task = store.enqueue("writer", chat, "源指令不交接", "TEXT", null);
        taskId = task.id();
        finish(task, "完整原文不交接");
        clearInvocations(notifications);
    }

    private HandoffService newService() {
        return new HandoffService(jdbc, tx, agents, conversations, store, tasks, artifacts, notifications,
            Optional.of(clock));
    }

    private void finish(Task task, String output) {
        assertTrue(store.claim(task));
        tx.executeWithoutResult(status -> assertTrue(store.finish(task, "COMPLETED", null, output)));
    }

    @AfterEach
    void close() {
        source.close();
    }

    @Test
    void previewExpiresOnReplacementTimeoutOrRestartAndIsBoundToSource() {
        var old = handoffs.preview("writer", taskId, REQUEST);
        assertEquals(SUMMARY.getBytes(StandardCharsets.UTF_8).length, old.sizeBytes());
        assertEquals("TEXT", old.deliveryType());
        var preview = handoffs.preview("writer", taskId, REQUEST);
        String id = preview.handoffId();
        assertThrows(ApiException.class, () -> handoffs.confirm("writer", taskId, old.handoffId()));
        assertThrows(ApiException.class, () -> handoffs.confirm("designer", taskId, id));
        assertThrows(ApiException.class, () -> handoffs.confirm("writer", "other", id));
        assertThrows(ApiException.class, () -> newService().confirm("writer", taskId, id));
        when(clock.millis()).thenReturn(preview.expiresAt());
        assertEquals("HANDOFF_PREVIEW_INVALID", assertThrows(ApiException.class,
            () -> handoffs.confirm("writer", taskId, id)).code());
        assertTrue(conversations.list("designer", 10, 0).isEmpty());
        verifyNoInteractions(tasks, notifications);
    }

    /** 同一个已确认 ID 的并发重试和重启后重试都不能再次请求授权或触发调度。 */
    @Test
    void confirmsOnceAndPreservesOnlyTheTargetSnapshot() throws Exception {
        String id = handoffs.preview("writer", taskId, REQUEST).handoffId();
        doAnswer(call -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            return null;
        }).when(notifications).handoff(any());
        doAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            assertEquals(1, handoffs.list(null, null, 1, 10).total());
            return null;
        }).when(tasks).dispatchDerived(any(), eq(7L));
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var start = new CountDownLatch(1);
            var results = new ArrayList<Future<HandoffService.Detail>>();
            for (int i = 0; i < 8; i++) {
                results.add(executor.submit(() -> {
                    start.await();
                    return handoffs.confirm("writer", taskId, id);
                }));
            }
            start.countDown();
            for (var result : results) {
                assertEquals(id, result.get(10, TimeUnit.SECONDS).item().id());
            }
        }
        var saved = newService().confirm("writer", taskId, id);
        Task target = store.get("designer", saved.item().targetTaskId());
        verify(tasks).prepareDerived();
        verify(tasks).dispatchDerived(target, 7L);
        verify(notifications).handoff(target);
        assertEquals(1, conversations.list("designer", 10, 0).size());
        assertNull(conversations.requireOwned("designer", target.conversationId()));
        assertEquals(REQUEST.instruction(), target.goal());
        assertEquals(REQUEST.instruction(), conversations.messages("designer", target.conversationId(), 10, 0)
            .getFirst().content());
        assertEquals(SUMMARY, handoffs.material(target));
        assertThrows(ApiException.class, () -> handoffs.material(store.get("writer", taskId)));
        assertEquals(saved, handoffs.detail("designer", id));
        assertEquals(404, assertThrows(ApiException.class, () -> handoffs.detail("other", id)).status());
        assertThrows(ApiException.class, () -> handoffs.related("writer", target.id(), 1, 10));
        assertEquals(1, handoffs.related("designer", target.id(), 1, 10).total());
        assertEquals(1, handoffs.related("writer", taskId, 1, 10).total());
        assertEquals(1, handoffs.list("writer", "designer", 1, 10).total());
        assertEquals(0, handoffs.list("designer", null, 1, 10).total());
        assertThrows(ApiException.class, () -> handoffs.list(null, null, 1, 101));
        jdbc.update("UPDATE agent SET deleted_at=2 WHERE id='writer'");
        assertNull(handoffs.detail("designer", id).item().sourceTaskId());
        assertThrows(ApiException.class, () -> handoffs.detail("writer", id));
        assertEquals(SUMMARY, newService().material(target));
    }

    /** 使用审批范围调整后的正文，预览后被替换的文件不能通过确认。目标保存另走独立审批。 */
    @Test
    void verifiesApprovedBytesAgainAndNeverReusesSourcePermission() throws Exception {
        Task file = store.enqueue("writer", chat, "准备文档", "TEXT_FILE", "草稿.txt");
        finish(file, "旧版原文");
        assertEquals("HANDOFF_NOT_READY", assertThrows(ApiException.class,
            () -> handoffs.preview("writer", file.id(), REQUEST)).code());
        String approvalId = store.detail("writer", file.id()).approvalId();
        var revision = approvals.revise("writer", approvalId,
            new ApprovalService.Scope(1, "TEXT_FILE", "定稿.txt", "已批准正文"));
        var saved = approvals.approve("writer", revision.item().id(), 2);
        var request = new Request("designer", "提炼要点", "ARTIFACT", null, saved.artifactId(),
            "MARKDOWN_FILE", "要点.md");
        assertEquals("ARTIFACT_NOT_FOUND", assertThrows(ApiException.class,
            () -> handoffs.preview("writer", taskId, request)).code());
        var preview = handoffs.preview("writer", file.id(), request);
        assertEquals("已批准正文", preview.content());
        assertEquals(saved.item().sha256(), preview.sha256());
        Path path = directory.resolve(saved.relativePath());
        Files.writeString(path, "未批准正文");
        assertEquals("ARTIFACT_MODIFIED", assertThrows(ApiException.class,
            () -> handoffs.confirm("writer", file.id(), preview.handoffId())).code());
        assertTrue(conversations.list("designer", 10, 0).isEmpty());
        Files.writeString(path, "已批准正文");
        var handoff = handoffs.confirm("writer", file.id(), preview.handoffId());
        Task target = store.get("designer", handoff.item().targetTaskId());
        Files.delete(path);
        assertEquals(handoff, handoffs.confirm("writer", file.id(), preview.handoffId()));
        assertEquals("已批准正文", handoffs.material(target));
        finish(target, "目标正文");
        var result = store.detail("designer", target.id());
        assertEquals("WAITING_APPROVAL", result.task().status());
        assertNotEquals(saved.item().id(), result.approvalId());
        assertNull(result.artifactId());
        assertEquals("WAITING_APPROVAL", handoffs.detail("writer", handoff.item().id()).item().targetTaskStatus());
    }

    @Test
    void validationAndFailureNeverLeaveOrphanTasksOrConversations() {
        for (Request bad : List.of(new Request("writer", "目标", "SUMMARY", SUMMARY, null, null, null),
            new Request("designer", "目标", "SUMMARY", " ", null, null, null),
            new Request("designer", "目标", "SUMMARY", "a".repeat(32000), null, null, null),
            new Request("designer", "目标", "ARTIFACT", SUMMARY, "file", null, null),
            new Request("designer", "目标", "SUMMARY", SUMMARY, null, null, "冒用.txt"),
            new Request("designer", "目标", "SUMMARY", SUMMARY, null, "TEXT_FILE", "../冒用.txt"))) {
            assertEquals(400, assertThrows(ApiException.class, () -> handoffs.preview("writer", taskId, bad)).status());
        }
        String id = handoffs.preview("writer", taskId, REQUEST).handoffId();
        when(tasks.prepareDerived()).thenThrow(new ApiException(409, "AUTH_CHANGED", "授权已变更")).thenReturn(7L);
        assertEquals("AUTH_CHANGED", assertThrows(ApiException.class, () -> handoffs.confirm("writer", taskId, id)).code());
        agents.setEnabled("designer", false);
        assertEquals("AGENT_DISABLED", assertThrows(ApiException.class, () -> handoffs.confirm("writer", taskId, id)).code());
        agents.setEnabled("designer", true);
        doThrow(new IllegalStateException()).when(notifications).handoff(any());
        assertThrows(IllegalStateException.class, () -> handoffs.confirm("writer", taskId, id));
        assertTrue(conversations.list("designer", 10, 0).isEmpty());
        assertEquals(0, handoffs.list(null, null, 1, 10).total());
        verify(tasks, never()).dispatchDerived(any(), anyLong());
    }

    /** 确认只接受预览标识，额外字段即使为空也不能静默忽略。 */
    @Test
    void endpointsRequireExplicitScopeAndDoNotExposeContentInLists() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(new HandoffController(handoffs))
            .setControllerAdvice(new ApiErrors()).build();
        String path = "/api/tasks/" + taskId + "/handoffs";
        mvc.perform(post("/api/tasks/" + taskId + "/handoff-preview").header("X-Agent-Id", "writer")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"targetAgentId":"designer","handoffType":"SUMMARY","instruction":"设计","summary":"标题"}
                    """))
            .andExpect(status().isOk()).andExpect(jsonPath("$.sizeBytes").value(6));
        String id = handoffs.preview("writer", taskId, REQUEST).handoffId();
        mvc.perform(post(path).header("X-Agent-Id", "writer").contentType(MediaType.APPLICATION_JSON)
                .content("{\"handoffId\":\"" + id + "\",\"targetAgentId\":null}"))
            .andExpect(status().isBadRequest());
        mvc.perform(post(path).header("X-Agent-Id", "writer").contentType(MediaType.APPLICATION_JSON)
                .content("{\"handoffId\":\"" + id + "\"}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(id));
        mvc.perform(get("/api/handoffs")).andExpect(status().isOk())
            .andExpect(jsonPath("$.items[0].content").doesNotExist());
        mvc.perform(get(path).header("X-Agent-Id", "writer")).andExpect(status().isOk())
            .andExpect(jsonPath("$.items[0].id").value(id));
        mvc.perform(get("/api/handoffs/" + id)).andExpect(status().isBadRequest());
        mvc.perform(get("/api/handoffs/" + id).header("X-Agent-Id", "designer"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.content").value(SUMMARY));
    }
}
