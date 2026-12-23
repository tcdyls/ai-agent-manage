package com.agent.manage.continuation;

import com.agent.manage.agent.AgentService;
import com.agent.manage.approval.ApprovalService;
import com.agent.manage.artifact.ArtifactService;
import com.agent.manage.common.ApiErrors;
import com.agent.manage.common.ApiException;
import com.agent.manage.common.Events;
import com.agent.manage.config.PlatformProperties;
import com.agent.manage.continuation.ContinuationService.Request;
import com.agent.manage.conversation.ConversationService;
import com.agent.manage.memory.MemoryService;
import com.agent.manage.monitor.MonitorRuleService;
import com.agent.manage.notification.NotificationService;
import com.agent.manage.task.TaskCheckpointService;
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
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 续接与旧会话读写共用单连接 SQLite，仅隔离模型调度和外部投递。 */
class ContinuationServiceTest {
    private static final String AGENT = "writer";
    private static final Request REQUEST = new Request("继续整理", List.of("PROGRESS", "NEXT_STEP"), null, null, null);
    private static final TaskCheckpointService.Input STEPS = new TaskCheckpointService.Input(
        List.of("已写初稿"), List.of("是否保留插图"), "确认排序");
    private final TaskService tasks = mock(TaskService.class);
    private final Events events = mock(Events.class);
    private final Clock clock = mock(Clock.class);
    @TempDir
    Path directory;
    private HikariDataSource source;
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private AgentService agents;
    private ConversationService conversations;
    private ApprovalService approvals;
    private TaskStore store;
    private TaskCheckpointService checkpoints;
    private ContinuationService continuations;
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
        var artifacts = new ArtifactService(jdbc, new PlatformProperties(directory, null, ""));
        var notifications = mock(NotificationService.class);
        approvals = new ApprovalService(jdbc, tx, artifacts, notifications, events, mock(ApplicationEventPublisher.class));
        agents = new AgentService(jdbc, mock(MonitorRuleService.class));
        conversations = new ConversationService(jdbc, agents, mock(MemoryService.class));
        store = new TaskStore(jdbc, approvals, notifications);
        checkpoints = new TaskCheckpointService(jdbc, store, agents, artifacts, events);
        when(clock.millis()).thenReturn(1000L);
        when(tasks.prepareDerived()).thenReturn(7L);
        continuations = newService();
        chat = conversations.create(AGENT, "源会话").id();
        Task task = store.enqueue(AGENT, chat, "旧目标", "TEXT", null);
        taskId = task.id();
        finish(task, "COMPLETED");
        store.saveProgress(AGENT, taskId, "第一章已完成");
        saveCheckpoint();
        clearInvocations(events);
    }

    private ContinuationService newService() {
        return new ContinuationService(jdbc, tx, agents, conversations, store, tasks, checkpoints,
            events, Optional.of(clock));
    }

    private void saveCheckpoint() {
        tx.executeWithoutResult(status -> checkpoints.save(AGENT, taskId, STEPS));
    }

    private void finish(Task task, String status) {
        assertTrue(store.claim(task));
        tx.executeWithoutResult(txStatus -> assertTrue(store.finish(task, status,
            "FAILED".equals(status) ? "RESUME_FAILED" : null, "旧的完整回复")));
    }

    @AfterEach
    void close() {
        source.close();
    }

    /** 并发双击与重启后重试均返回同一记录，材料不会出现在新会话的用户消息或普通后续任务里。 */
    @Test
    void bindsOnlyChosenMaterialToOneNewTask() throws Exception {
        var preview = continuations.preview(AGENT, taskId, REQUEST);
        String id = preview.continuationId();
        assertEquals("{\"progress\":\"第一章已完成\",\"nextStep\":\"确认排序\"}", preview.content());
        assertEquals(preview.content().getBytes(StandardCharsets.UTF_8).length, preview.sizeBytes());
        assertEquals(1, conversations.list(AGENT, 10, 0).size());
        verifyNoInteractions(tasks, events);
        when(tasks.prepareDerived()).thenAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            return 7L;
        });
        doAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            assertEquals(1, continuations.related(AGENT, taskId, 1, 10).total());
            return null;
        }).when(events).send(eq("continuation.created"), any());
        ContinuationService.Item result;
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var start = new CountDownLatch(1);
            var one = executor.submit(() -> {
                start.await();
                return continuations.confirm(AGENT, taskId, id);
            });
            var two = executor.submit(() -> {
                start.await();
                return continuations.confirm(AGENT, taskId, id);
            });
            start.countDown();
            result = one.get(10, TimeUnit.SECONDS);
            assertEquals(result, two.get(10, TimeUnit.SECONDS));
        }
        assertEquals(id, result.id());
        assertEquals(result, newService().confirm(AGENT, taskId, id));
        Task target = store.get(AGENT, result.targetTaskId());
        assertEquals("USER", target.sourceType());
        assertEquals(id, target.sourceId());
        assertNotEquals(chat, target.conversationId());
        assertNull(conversations.requireOwned(AGENT, target.conversationId()));
        assertEquals(REQUEST.instruction(), conversations.messages(AGENT, target.conversationId(), 10, 0)
            .getFirst().content());
        verify(tasks).prepareDerived();
        verify(tasks).dispatchDerived(target, 7L);
        verify(events).send("continuation.created", Map.of("continuationId", id, "agentId", AGENT,
            "sourceTaskId", taskId, "conversationId", target.conversationId(), "taskId", target.id()));
        assertEquals(List.of(result), continuations.related(AGENT, target.id(), 1, 10).items());
        assertTrue(continuations.related(AGENT, taskId, 2, 1).items().isEmpty());
        store.saveProgress(AGENT, taskId, "后来更新的进度");
        assertEquals(preview.content(), newService().material(target));
        Task other = store.enqueue(AGENT, target.conversationId(), "后续", "TEXT", null);
        assertThrows(ApiException.class, () -> continuations.material(other));
        jdbc.update("UPDATE task_continuation SET content='变更' WHERE id=?", id);
        assertEquals("CONTINUATION_MATERIAL_INVALID", assertThrows(ApiException.class,
            () -> continuations.material(target)).code());
    }

    @Test
    void invalidatesReplacedExpiredRestartedAndCrossRolePreviews() {
        var first = continuations.preview(AGENT, taskId, REQUEST);
        var latest = continuations.preview(AGENT, taskId, REQUEST);
        String id = latest.continuationId();
        assertThrows(ApiException.class, () -> continuations.confirm(AGENT, taskId, first.continuationId()));
        assertThrows(ApiException.class, () -> newService().confirm(AGENT, taskId, id));
        assertEquals(404, assertThrows(ApiException.class, () -> continuations.preview("designer", taskId, REQUEST)).status());
        assertEquals(404, assertThrows(ApiException.class, () -> continuations.confirm("designer", taskId, id)).status());
        assertEquals(404, assertThrows(ApiException.class, () -> continuations.related("designer", taskId, 1, 10)).status());
        when(clock.millis()).thenReturn(latest.expiresAt());
        assertEquals("CONTINUATION_PREVIEW_INVALID", assertThrows(ApiException.class,
            () -> continuations.confirm(AGENT, taskId, id)).code());
        verifyNoInteractions(tasks, events);
    }

    /** 失败任务没有自身进度时使用同会话较早的记录。即使正文未变，重新保存也要使旧授权失效。 */
    @Test
    void revalidatesFallbackCheckpointProgressAndSourceStatus() {
        Task failed = store.enqueue(AGENT, chat, "继续写作", "TEXT", null);
        finish(failed, "FAILED");
        String sourceId = failed.id();
        assertEquals(taskId, checkpoints.get(AGENT, sourceId).checkpointTaskId());
        var first = continuations.preview(AGENT, sourceId, REQUEST);
        assertTrue(first.content().contains("确认排序"));
        saveCheckpoint();
        assertThrows(ApiException.class, () -> continuations.confirm(AGENT, sourceId, first.continuationId()));
        var second = continuations.preview(AGENT, sourceId, REQUEST);
        store.saveProgress(AGENT, taskId, "新摘要");
        assertThrows(ApiException.class, () -> continuations.confirm(AGENT, sourceId, second.continuationId()));
        var third = continuations.preview(AGENT, sourceId, REQUEST);
        jdbc.update("UPDATE task SET status='INTERRUPTED' WHERE id=?", sourceId);
        assertThrows(ApiException.class, () -> continuations.confirm(AGENT, sourceId, third.continuationId()));
        assertEquals(1, conversations.list(AGENT, 10, 0).size());
        var latest = continuations.preview(AGENT, sourceId, REQUEST);
        assertEquals("INTERRUPTED", latest.sourceTaskStatus());
        assertEquals("QUEUED", continuations.confirm(AGENT, sourceId, latest.continuationId()).targetTaskStatus());
    }

    @Test
    void requiresEligibleTaskAndNonemptyUnambiguousSelection() {
        for (var bad : List.of(new Request("继续", List.of(), null, null, null),
            new Request("继续", List.of("GOAL", "GOAL"), null, null, null),
            new Request("继续", List.of("MESSAGES"), null, null, null),
            new Request("继续", List.of("ARTIFACT"), null, null, null),
            new Request("继续", List.of("GOAL"), "file", null, null),
            new Request("继续", List.of("GOAL"), null, "TEXT_FILE", "../越界.txt"),
            new Request("继续", List.of("GOAL"), null, "TEXT", "非法.txt"),
            new Request("x".repeat(32000), List.of("GOAL"), null, null, null))) {
            assertEquals(400, assertThrows(ApiException.class, () -> continuations.preview(AGENT, taskId, bad)).status());
        }
        for (String status : List.of("QUEUED", "RUNNING", "INTERRUPTING", "CANCELLED",
            "PENDING_REVIEW", "WAITING_APPROVAL", "SAVING")) {
            jdbc.update("UPDATE task SET status=? WHERE id=?", status, taskId);
            assertEquals("CONTINUATION_NOT_READY", assertThrows(ApiException.class,
                () -> continuations.preview(AGENT, taskId, REQUEST)).code());
        }
        jdbc.update("UPDATE task SET status='COMPLETED',source_type='MONITOR' WHERE id=?", taskId);
        assertEquals("CONTINUATION_NOT_READY", assertThrows(ApiException.class,
            () -> continuations.preview(AGENT, taskId, REQUEST)).code());
        verifyNoInteractions(tasks, events);
    }

    /** 已确认的源产物只能提供当时的正文，新文件仍须针对新任务单独审批。 */
    @Test
    void verifiesArtifactAtConfirmationAndRequiresNewFileApproval() throws Exception {
        Task file = store.enqueue(AGENT, chat, "生成标题", "TEXT_FILE", "原文.txt");
        finish(file, "COMPLETED");
        String approvalId = store.detail(AGENT, file.id()).approvalId();
        var changed = approvals.revise(AGENT, approvalId,
            new ApprovalService.Scope(1, "TEXT_FILE", "定稿.txt", "定稿内容"));
        var saved = approvals.approve(AGENT, changed.item().id(), 2);
        var request = new Request("继续", List.of("ARTIFACT"), saved.artifactId(), "MARKDOWN_FILE", "新稿.md");
        assertEquals(404, assertThrows(ApiException.class, () -> continuations.preview(AGENT, taskId, request)).status());
        var preview = continuations.preview(AGENT, file.id(), request);
        assertEquals("{\"artifact\":\"定稿内容\"}", preview.content());
        Path path = directory.resolve(saved.relativePath());
        Files.writeString(path, "修改内容");
        assertEquals(409, assertThrows(ApiException.class,
            () -> continuations.confirm(AGENT, file.id(), preview.continuationId())).status());
        assertEquals("ARTIFACT_MODIFIED", assertThrows(ApiException.class,
            () -> continuations.preview(AGENT, file.id(), request)).code());
        Files.writeString(path, "定稿内容");
        var next = continuations.preview(AGENT, file.id(), request);
        var item = continuations.confirm(AGENT, file.id(), next.continuationId());
        Task target = store.get(AGENT, item.targetTaskId());
        Files.delete(path);
        assertEquals(next.content(), continuations.material(target));
        finish(target, "COMPLETED");
        var targetResult = store.detail(AGENT, target.id());
        assertEquals("WAITING_APPROVAL", targetResult.task().status());
        assertNotEquals(changed.item().id(), targetResult.approvalId());
        assertNull(targetResult.artifactId());
    }

    @Test
    void unavailableAuthorizationOrRollbackCannotCreateOrDispatchAnOrphan() {
        String id = continuations.preview(AGENT, taskId, REQUEST).continuationId();
        when(tasks.prepareDerived()).thenThrow(new ApiException(409, "AUTH_CHANGED", "授权已变更")).thenReturn(7L);
        assertEquals("AUTH_CHANGED", assertThrows(ApiException.class, () -> continuations.confirm(AGENT, taskId, id)).code());
        tx.executeWithoutResult(txStatus -> assertThrows(IllegalStateException.class,
            () -> continuations.confirm(AGENT, taskId, id)));
        jdbc.execute("""
            CREATE TRIGGER reject_continuation BEFORE INSERT ON task_continuation
            BEGIN SELECT RAISE(ABORT, 'rollback'); END
            """);
        assertThrows(org.springframework.dao.DataAccessException.class, () -> continuations.confirm(AGENT, taskId, id));
        assertEquals(1, conversations.list(AGENT, 10, 0).size());
        assertEquals(0, continuations.related(AGENT, taskId, 1, 10).total());
        verify(tasks, never()).dispatchDerived(any(), anyLong());
        verifyNoInteractions(events);
    }

    @Test
    void previewAndConfirmationRejectUnapprovedFields() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(new ContinuationController(continuations))
            .setControllerAdvice(new ApiErrors()).build();
        String path = "/api/tasks/" + taskId + "/continuation";
        String body = """
            {"instruction":"继续","include":["GOAL","COMPLETED_STEPS","PENDING_DECISIONS"]}
            """;
        mvc.perform(post(path + "-preview").header("X-Agent-Id", AGENT).contentType(MediaType.APPLICATION_JSON)
                .content(body)).andExpect(status().isOk()).andExpect(jsonPath("$.continuationId").isNotEmpty())
            .andExpect(jsonPath("$.content").value("{\"goal\":\"旧目标\",\"completedSteps\":[\"已写初稿\"],\"pendingDecisions\":[\"是否保留插图\"]}"));
        mvc.perform(post(path + "-preview").header("X-Agent-Id", AGENT).contentType(MediaType.APPLICATION_JSON)
                .content(body.replace("}", ",\"content\":\"任意原文\"}"))).andExpect(status().isBadRequest());
        String id = continuations.preview(AGENT, taskId, REQUEST).continuationId();
        mvc.perform(post(path + "s").header("X-Agent-Id", AGENT).contentType(MediaType.APPLICATION_JSON)
                .content("{\"continuationId\":\"" + id + "\",\"instruction\":null}")).andExpect(status().isBadRequest());
        mvc.perform(post(path + "s").header("X-Agent-Id", AGENT).contentType(MediaType.APPLICATION_JSON)
                .content("{\"continuationId\":\"" + id + "\"}")).andExpect(status().isOk())
            .andExpect(jsonPath("$.id").value(id));
        mvc.perform(get(path + "s")).andExpect(status().isBadRequest());
        mvc.perform(get(path + "s").header("X-Agent-Id", AGENT)).andExpect(status().isOk())
            .andExpect(jsonPath("$.items[0].id").value(id)).andExpect(jsonPath("$.items[0].content").doesNotExist());
    }
}
