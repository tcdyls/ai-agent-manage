package com.agent.manage.task;

import com.agent.manage.monitor.MonitorRuleService;
import com.agent.manage.advice.AdviceService;
import com.agent.manage.handoff.HandoffService;
import com.agent.manage.agent.AgentService;
import com.agent.manage.auth.AuthService;
import com.agent.manage.codex.CodexEngine;
import com.agent.manage.approval.ApprovalService;
import com.agent.manage.notification.NotificationService;
import com.agent.manage.common.AccountReset;
import com.agent.manage.common.ApiException;
import com.agent.manage.common.Events;
import com.agent.manage.conversation.ConversationService;
import com.agent.manage.continuation.ContinuationService;
import com.agent.manage.experience.ExperienceService;
import com.agent.manage.artifact.ArtifactService;
import com.agent.manage.memory.MemoryService;
import com.agent.manage.task.TaskStore.Task;
import com.agent.manage.model.ModelService;
import com.agent.manage.project.ProjectService;
import com.agent.manage.project.ProjectCommands;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 真实 SQLite 配合可控的轮次回调，分别验证入队、追加、中断和重启边界。 */
class TaskServiceTest {
    private final ApprovalService approvals = mock(ApprovalService.class);
    private final NotificationService notifications = mock(NotificationService.class);
    private final ModelService models = mock(ModelService.class);
    private final AuthService auth = mock(AuthService.class);
    private final CodexEngine engine = mock(CodexEngine.class);
    private final Map<String, Turn> active = new ConcurrentHashMap<>();
    private final ExperienceService experiences = mock(ExperienceService.class);
    private final ContinuationService continuations = mock(ContinuationService.class);
    private TaskCheckpointService checkpoints;
    private TaskStore store;
    private AgentService agents;
    private QueueState queue;
    private TaskService tasks;
    private ConversationService conversations;
    private String writer;
    private String designer;

    private record Turn(String input, Consumer<String> delta, BiConsumer<String, String> finish) {
    }

    @BeforeEach
    void setup(@TempDir Path directory) {
        var source = new DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("test.db")
            + "?foreign_keys=on&busy_timeout=5000");
        new ResourceDatabasePopulator(new ClassPathResource("db/schema.sql")).execute(source);
        JdbcTemplate jdbc = new JdbcTemplate(source);
        agents = new AgentService(jdbc, mock(MonitorRuleService.class));
        queue = new QueueState(auth);
        when(auth.status()).thenReturn(Map.of("status", "READY"));
        MemoryService memories = new MemoryService(jdbc, agents);
        memories.create("writer", new MemoryService.Input("PREFERENCE", "W-PREF"));
        memories.create("designer", new MemoryService.Input("DECISION", "D-ONLY"));
        conversations = new ConversationService(jdbc, agents, memories);
        writer = conversations.create("writer", "写作").id();
        designer = conversations.create("designer", "设计").id();
        store = new TaskStore(jdbc, approvals, notifications);
        checkpoints = new TaskCheckpointService(jdbc, store, agents, mock(ArtifactService.class), new Events());
        when(experiences.context(anyString(), nullable(String.class))).thenReturn("");
        tasks = new TaskService(store, conversations, auth, engine, new Events(), queue, agents, approvals,
            checkpoints, experiences, models, mock(ProjectService.class), mock(ProjectCommands.class));
        tasks.bindSources(mock(AdviceService.class), mock(HandoffService.class), continuations);
        when(models.resolve(any(), any(), any(), any())).thenReturn(
            new ModelService.Selection("alpha", "medium", "PLATFORM", "MODEL_DEFAULT"));
        when(auth.verifiedModels()).thenReturn(java.util.Set.of("alpha"));
        when(auth.isVerified("alpha")).thenReturn(true);
        when(auth.lease(anyBoolean(), any())).thenReturn(new AuthService.Lease("test-only", 1));
        when(auth.lease(anyBoolean())).thenReturn(new AuthService.Lease("test-only", 1));
        when(engine.open(anyString(), nullable(String.class), anyString(), anyLong(), any(), anyBoolean()))
            .thenAnswer(call -> call.getArgument(1) == null ? "thread-" + call.getArgument(0) : call.getArgument(1));
        when(engine.start(anyString(), anyString(), anyString(), any(), any(), any(), any(), any())).thenAnswer(call -> {
            Turn turn = new Turn(call.getArgument(2), call.getArgument(3), call.getArgument(4));
            active.put(call.getArgument(0), turn);
            return "turn-" + call.getArgument(0);
        });
    }

    /** 工作线程完成最后一次状态通知并释放 SQLite 后，JUnit 才能删除临时目录。 */
    @AfterEach
    void stopTasks() {
        tasks.shutdown();
    }

    /** 交接只注入目标本人的资料及明确授权的材料，不能继承来源的进度和长期记忆。 */
    @Test
    void receivesOnlyAuthorizedMaterialWithTargetMemory() {
        var handoffs = mock(HandoffService.class);
        tasks.bindSources(mock(AdviceService.class), handoffs, continuations);
        Task source = store.enqueue("writer", writer, "private-source", "TEXT", null);
        store.saveProgress("writer", source.id(), "private-progress");
        store.cancel(source);
        Task target = store.enqueueDerived("designer", designer, "设计封面", "TEXT", null, "HANDOFF", "h1");
        when(handoffs.material(target)).thenReturn("only-approved-passage");
        tasks.dispatchDerived(target, tasks.prepareDerived());
        awaitTurn(target);
        Turn turn = active.get("designer");
        turn.delta().accept("已收到材料");
        turn.finish().accept("COMPLETED", null);
        awaitState(target, "COMPLETED");
        assertTrue(turn.input().contains("only-approved-passage"));
        assertTrue(turn.input().contains("D-ONLY"));
        assertFalse(turn.input().contains("W-PREF"));
        assertFalse(turn.input().contains("private-"));
        assertEquals("设计封面", conversations.messages("designer", designer, 10, 0).getFirst().content());
    }

    /** 续接只在目标轮次读取确认快照，注入经验时遵循目标角色。 */
    @Test
    void continuationUsesSelectedSnapshotOnlyOnceAndNeverCopiesOldProgress() {
        String fresh = conversations.create("writer", "续接任务").id();
        Task source = store.enqueue("writer", writer, "私有任务", "TEXT", null);
        store.saveProgress("writer", source.id(), "不应传入的摘要");
        store.cancel(source);
        Task target = store.enqueueDerived("writer", fresh, "继续", "TEXT", null, "USER", "cont1");
        when(continuations.material(target)).thenReturn("选择的步骤");
        when(experiences.context("writer", null)).thenReturn("本人确认经验");
        tasks.dispatchDerived(target, tasks.prepareDerived());
        awaitTurn(target);
        String text = active.get("writer").input();
        assertTrue(text.contains("选择的步骤"));
        assertTrue(text.contains("本人确认经验"));
        assertFalse(text.contains("私有任务"));
        assertFalse(text.contains("不应传入的摘要"));
        complete(target);
        Task next = tasks.submit("writer", fresh, "第二轮", null, null);
        awaitTurn(next);
        assertFalse(active.get("writer").input().contains("选择的步骤"));
        complete(next);
        verify(continuations, only()).material(target);
    }

    /** 打开线程后已恢复的监控事件不得再调用模型，也不生成普通任务结束提醒。 */
    @Test
    void cancelsStaleAnalysisBeforeSendingModelRequest() {
        var advice = mock(AdviceService.class);
        tasks.bindSources(advice, mock(HandoffService.class), continuations);
        store.bindAdvice(advice);
        Task target = store.enqueueDerived("writer", writer, "分析", "TEXT", null, "MONITOR", "m1");
        when(advice.begin(target)).thenReturn(false);
        tasks.dispatchDerived(target, tasks.prepareDerived());
        awaitState(target, "CANCELLED");
        verify(advice, timeout(2000)).finish(target.id(), "CANCELLED", "ADVICE_EXPIRED", "");
        verify(experiences).context("writer", "m1");
        verify(engine, never()).start(anyString(), anyString(), anyString(), any(), any(), any(), any(), any());
        verifyNoInteractions(notifications);
    }

    /** 必须观察到两条活动轮次，再单独中断其中一个。 */
    @Test
    void keepsParallelTasksAndQueuedControlsSeparate() {
        Task a = tasks.submit("writer", writer, "writer-a", null, null);
        Task b = tasks.submit("designer", designer, "designer-b", null, null);
        awaitTurn(a);
        awaitTurn(b);
        Turn w = active.get("writer");
        Turn d = active.get("designer");
        assertTrue(w.input().contains("W-PREF"));
        assertFalse(w.input().contains("D-ONLY"));
        assertTrue(d.input().contains("D-ONLY"));
        assertFalse(d.input().contains("W-PREF"));
        w.delta().accept("W-first");
        d.delta().accept("D-first");
        Task queued = tasks.submit("writer", writer, "cancel me", null, null);
        assertEquals("CANCELLED", tasks.interrupt("writer", queued.id()).status());
        assertThrows(ApiException.class, () -> tasks.interrupt("designer", a.id()));
        assertThrows(ApiException.class, () -> tasks.steer("writer", b.id(), "wrong"));
        tasks.steer("writer", a.id(), "修订");
        verify(engine).steer("writer", "thread-writer", "turn-writer", "修订");
        assertEquals("INTERRUPTING", tasks.interrupt("writer", a.id()).status());
        verify(engine).interrupt("writer", "thread-writer", "turn-writer");
        w.finish().accept("INTERRUPTED", null);
        awaitState(a, "INTERRUPTED");
        assertEquals("RUNNING", store.get("designer", b.id()).status());
        d.delta().accept("-end");
        d.finish().accept("COMPLETED", null);
        awaitState(b, "COMPLETED");
        assertEquals("D-first-end", conversations.messages("designer", designer, 10, 0).getLast().content());
        assertFalse(store.finish(a, "COMPLETED", null, "late"));
        assertEquals("INTERRUPTED", store.get("writer", a.id()).status());
    }

    @Test
    void dequeuesOnlyAfterFinalReceiptAndResumesWithProgress() {
        Task first = tasks.submit("writer", writer, "first", null, null);
        awaitTurn(first);
        store.saveProgress("writer", first.id(), "CHAPTER-3");
        Task second = tasks.submit("writer", writer, "next", null, null);
        Task later = tasks.submit("writer", writer, "later", null, null);
        store.saveProgress("writer", later.id(), "FUTURE");
        assertEquals("CHAPTER-3", store.lastProgress(second));
        tasks.interrupt("writer", later.id());
        assertEquals("QUEUED", store.get("writer", second.id()).status());
        Turn old = active.get("writer");
        old.delta().accept("chapter");
        old.finish().accept("COMPLETED", null);
        awaitTurn(second);
        verify(engine).open("writer", "thread-writer", "test-only", 1L, "alpha", false);
        Turn next = active.get("writer");
        assertTrue(next.input().contains("CHAPTER-3"));
        next.finish().accept("PENDING_REVIEW", "CODEX_DISCONNECTED");
        awaitState(second, "PENDING_REVIEW");
        verify(engine, times(2)).start(anyString(), anyString(), anyString(), any(), any(), any(), any(), any());
    }

    @Test
    void neverReplaysUncertainTurnsAfterRestart() {
        Task running = store.enqueue("writer", writer, "goal", "TEXT", null);
        assertTrue(store.claim(running));
        store.snapshot(running, "partial");
        Task queued = store.enqueue("writer", writer, "waiting", "TEXT", null);
        tasks.recover();
        assertEquals("PENDING_REVIEW", store.get("writer", running.id()).status());
        assertEquals("QUEUED", store.get("writer", queued.id()).status());
        assertTrue(store.get("writer", queued.id()).restartPaused());
        assertEquals("partial", conversations.messages("writer", writer, 10, 0).get(1).content());
        assertNull(store.next());
        verifyNoInteractions(engine);
    }

    @Test
    void onlyValidSuccessfulProbeEnablesTasks() {
        when(engine.start(eq("verify"), anyString(), anyString(), any(), any(), any(), any(), any())).thenAnswer(call -> {
            String input = call.getArgument(2);
            Consumer<String> delta = call.getArgument(3);
            BiConsumer<String, String> finish = call.getArgument(4);
            delta.accept(input.substring(input.indexOf("P0-")));
            finish.accept("COMPLETED", null);
            return "v1";
        });
        tasks.verify();
        verify(auth).verified(1, "alpha");
        verify(engine).close("verify");
    }

    @Test
    void earlyQuotaFailureDoesNotEnableModel() {
        doThrow(new ApiException(502, "USAGE_LIMIT", "quota")).when(engine)
            .open("verify", null, "test-only", 1L, "alpha", false);
        assertEquals(429, assertThrows(ApiException.class, tasks::verify).status());
        verify(auth).rejected(1, "USAGE_LIMIT", "alpha");
        verify(auth, never()).verified(anyLong(), any());
    }

    /** 甚至第一段输出在 start 返回前到达时，SSE 也必须先通知任务已可操作。 */
    @Test
    void emitsStartedBeforeEarlyDelta() {
        Events events = mock(Events.class);
        tasks = new TaskService(store, conversations, auth, engine, events, queue, agents, approvals,
            checkpoints, experiences, models, mock(ProjectService.class), mock(ProjectCommands.class));
        doAnswer(call -> {
            Consumer<String> delta = call.getArgument(3);
            BiConsumer<String, String> finish = call.getArgument(4);
            delta.accept("快速响应");
            finish.accept("COMPLETED", null);
            return "fast";
        }).when(engine).start(anyString(), anyString(), anyString(), any(), any(), any(), any(), any());
        Task task = tasks.submit("writer", writer, "立即返回", null, null);
        awaitState(task, "COMPLETED");
        verify(events, timeout(2000)).send(eq("task.completed"), any());
        var order = inOrder(events);
        order.verify(events).send(eq("task.started"), any());
        order.verify(events).send(eq("message.delta"), any());
        order.verify(events).send(eq("task.completed"), any());
        assertEquals("快速响应", conversations.messages("writer", writer, 10, 0).getLast().content());
    }

    /** 五个角色共七个任务，忙碌角色的后续任务不能阻塞其它可执行的队首。 */
    @Test
    void dispatchesOldestReadyHeadsAcrossFiveRoles() {
        String[] ids = new String[3];
        String[] conversationsByRole = new String[3];
        for (int i = 0; i < 3; i++) {
            ids[i] = agents.create(new AgentService.Create("同名", "", "只回复标记", true)).id();
            conversationsByRole[i] = conversations.create(ids[i], "独立会话").id();
        }
        Task first = tasks.submit("writer", writer, "w1", null, null);
        Task next = tasks.submit("writer", writer, "w2", null, null);
        Task last = tasks.submit("writer", writer, "w3", null, null);
        Task second = tasks.submit("designer", designer, "d", null, null);
        Task third = tasks.submit(ids[0], conversationsByRole[0], "a", null, null);
        Task fourth = tasks.submit(ids[1], conversationsByRole[1], "b", null, null);
        Task fifth = tasks.submit(ids[2], conversationsByRole[2], "c", null, null);
        awaitTurn(first);
        awaitTurn(second);
        assertEquals(2, store.detail("writer", last.id()).position());
        assertEquals("AGENT_BUSY", queue.reason("writer", false, 1, null));
        assertEquals("GLOBAL_LIMIT", queue.reason(ids[0], false, 1, null));
        assertEquals("BUSY", assertThrows(ApiException.class, tasks::verify).code());
        complete(second);
        awaitTurn(third);
        assertEquals("QUEUED", store.get(ids[1], fourth.id()).status());
        complete(first);
        awaitTurn(next);
        complete(third);
        awaitTurn(fourth);
        complete(next);
        awaitTurn(last);
        assertEquals("QUEUED", store.get(ids[2], fifth.id()).status());
        complete(last);
        awaitTurn(fifth);
        complete(fourth);
        complete(fifth);
        verify(engine, times(7)).start(anyString(), anyString(), anyString(), any(), any(), any(), any(), any());
    }

    /** 先恢复后面的任务仍须等队首，核对与恢复都不能重复执行。 */
    @Test
    void reviewsWithoutReplayAndResumesEachPausedHeadOnce() {
        Task running = store.enqueue("writer", writer, "old", "TEXT", null);
        assertTrue(store.claim(running));
        store.snapshot(running, "保留");
        Task first = store.enqueue("writer", writer, "head", "TEXT", null);
        Task next = store.enqueue("writer", writer, "tail", "TEXT", null);
        tasks.recover();
        Task pending = store.get("writer", running.id());
        Task reviewed = tasks.review("writer", running.id(), "INTERRUPTED");
        assertEquals("SERVICE_RESTART", reviewed.errorCode());
        assertEquals(pending.finishedAt(), reviewed.finishedAt());
        assertNotNull(reviewed.reviewedAt());
        assertEquals("INTERRUPTED", reviewed.reviewResult());
        assertThrows(ApiException.class, () -> tasks.review("writer", running.id(), "COMPLETED"));
        tasks.resume("writer", next.id());
        assertNull(store.next());
        verifyNoInteractions(engine);
        assertThrows(ApiException.class, () -> tasks.resume("writer", next.id()));
        tasks.resume("writer", first.id());
        awaitTurn(first);
        assertEquals("QUEUED", store.get("writer", next.id()).status());
        complete(first);
        awaitTurn(next);
        complete(next);
        assertEquals(6, conversations.messages("writer", writer, 20, 0).size());
        verify(engine, times(2)).start(anyString(), anyString(), anyString(), any(), any(), any(), any(), any());
    }

    /** 已提交的模型不会随默认值变化。队首模型失效时同角色不能插队，其他角色可以工作。 */
    @Test
    void keepsSelectedModelAndSkipsOnlyUnavailableHeads() {
        var alpha = new ModelService.Selection("alpha", "medium", "AGENT", "MODEL_DEFAULT");
        var beta = new ModelService.Selection("beta", "high", "TASK", "TASK");
        Task head = store.enqueueDerived("writer", writer, "第一条", "TEXT", null, "USER", null, beta);
        Task tail = store.enqueueDerived("writer", writer, "第二条", "TEXT", null, "USER", null, alpha);
        Task independent = store.enqueueDerived("designer", designer, "独立", "TEXT", null, "USER", null, alpha);
        assertEquals(independent, store.next(java.util.Set.of("alpha")));
        assertEquals(head, store.next(java.util.Set.of("beta", "alpha")));
        assertEquals("MODEL_UNAVAILABLE", queue.reason("writer", false, 1, null, "beta"));
        tasks.recover();
        when(models.resolve(any(), any(), any(), any())).thenReturn(alpha);
        tasks.resume("writer", head.id());
        assertEquals("beta", store.get("writer", head.id()).model());
        assertEquals("high", store.get("writer", head.id()).reasoningEffort());
        assertTrue(store.get("writer", tail.id()).restartPaused());
        verifyNoInteractions(engine);
    }

    /** 高档切到不支持强度的模型时重开空闲进程，复用会话标识并省略本轮档位。 */
    @Test
    void switchesToAnEffortlessModelWithoutInheritingThePreviousTurn() {
        when(auth.verifiedModels()).thenReturn(java.util.Set.of("alpha", "plain"));
        when(models.resolve(any(), any(), any(), any())).thenReturn(
            new ModelService.Selection("alpha", "high", "TASK", "TASK"),
            new ModelService.Selection("plain", null, "TASK", null));
        Task first = tasks.submit("writer", writer, "深入分析", null, null);
        awaitTurn(first);
        complete(first);
        Task next = tasks.submit("writer", writer, "普通问答", null, null);
        awaitTurn(next);
        var order = inOrder(engine);
        order.verify(engine).closeIdle("writer");
        order.verify(engine).open("writer", "thread-writer", "test-only", 1L, "plain", false);
        order.verify(engine).start(eq("writer"), eq("thread-writer"), anyString(), any(), any(),
            eq("plain"), isNull(), isNull());
        complete(next);
    }

    /** 模型拒绝会话后若恰逢退出，旧交接不能在清空队列后被归还。 */
    @Test
    void logoutWhileReportingAuthFailureDoesNotRequeueHandoff() {
        when(engine.open("designer", null, "test-only", 1L, "alpha", false))
            .thenThrow(new ApiException(401, "AUTH_EXPIRED", "授权失效"));
        doAnswer(call -> {
            tasks.reset(new AccountReset(true));
            return null;
        }).when(auth).rejected(1L, "AUTH_EXPIRED", "alpha");
        var target = store.enqueueDerived("designer", designer, "交接", "TEXT", null, "HANDOFF", "h2",
            tasks.derivedModel("designer"));
        tasks.dispatchDerived(target, tasks.prepareDerived());
        awaitState(target, "CANCELLED");
        assertEquals("AUTH_CHANGED", store.get("designer", target.id()).errorCode());
        verify(engine, never()).start(anyString(), anyString(), anyString(), any(), any(), any(), any(), any());
    }

    /** 打开会话时被拒绝，尚未发送用户输入。成功验证后只执行一次。 */
    @Test
    void retainsUnsentTaskUntilQuotaVerification() {
        when(engine.open("writer", null, "test-only", 1L, "alpha", false))
            .thenThrow(new ApiException(429, "USAGE_LIMIT", "用量不足")).thenReturn("thread-writer");
        AtomicReference<String> state = new AtomicReference<>("READY");
        when(auth.status()).thenAnswer(call -> Map.of("status", state.get()));
        doAnswer(call -> {
            state.set("USAGE_LIMIT");
            return null;
        }).when(auth).rejected(1L, "USAGE_LIMIT", "alpha");
        Task waiting = tasks.submit("writer", writer, "limit", null, null);
        awaitState(waiting, "QUEUED");
        verify(auth).rejected(1L, "USAGE_LIMIT", "alpha");
        assertNull(store.get("writer", waiting.id()).startedAt());
        assertEquals("USAGE_LIMIT", queue.reason("writer", false, 1, null));
        verify(engine, never()).start(anyString(), anyString(), anyString(), any(), any(), any(), any(), any());
        doAnswer(call -> {
            state.set("READY");
            return null;
        }).when(auth).verified(1L, "alpha");
        doAnswer(call -> {
            String input = call.getArgument(2);
            Consumer<String> delta = call.getArgument(3);
            BiConsumer<String, String> finish = call.getArgument(4);
            delta.accept(input);
            finish.accept("COMPLETED", null);
            return "verified";
        }).when(engine).start(eq("verify"), anyString(), anyString(), any(), any(), any(), any(), any());
        tasks.verify();
        awaitTurn(waiting);
        complete(waiting);
        verify(engine).start(eq("writer"), anyString(), anyString(), any(), any(), any(), any(), any());
    }

    /** 等待用户决定时释放模型名额，同一角色后续任务须继续排队。 */
    @Test
    void releasesCapacityButKeepsRoleBlockedForFileApproval() {
        var file = tasks.submit("writer", writer, "写作", "MARKDOWN_FILE", "正文.md");
        awaitTurn(file);
        var turn = active.remove("writer");
        turn.delta().accept("待批准正文");
        turn.finish().accept("COMPLETED", null);
        awaitState(file, "WAITING_APPROVAL");
        verify(approvals, timeout(3000)).request(any(), eq("待批准正文"));
        verify(notifications, never()).task(eq(file.id()), eq("COMPLETED"), any(), any());
        var next = tasks.submit("writer", writer, "后续", null, null);
        assertEquals("WAITING_APPROVAL", store.detail("writer", next.id()).blockedBy());
        var other = tasks.submit("designer", designer, "另一个任务", null, null);
        awaitTurn(other);
        assertFalse(queue.full());
        assertEquals("QUEUED", store.get("writer", next.id()).status());
        assertEquals(409, assertThrows(ApiException.class, () -> agents.setEnabled("writer", false)).status());
        assertEquals(409, assertThrows(ApiException.class, () -> conversations.archive("writer", writer, true)).status());
        complete(other);
        tasks.interrupt("writer", next.id());
        verify(notifications).task(next.id(), "CANCELLED", null, null);
    }

    @Test
    void validatesFileScopeBeforeCallingModelOrSavingRequests() {
        assertThrows(ApiException.class, () -> tasks.submit("writer", writer, "a", "TEXT", "x.txt"));
        assertThrows(ApiException.class, () -> tasks.submit("writer", writer, "a", "TEXT_FILE", "../x.txt"));
        assertThrows(ApiException.class, () -> tasks.submit("writer", writer, "a", "MARKDOWN_FILE", null));
        verifyNoInteractions(engine);
        assertTrue(conversations.messages("writer", writer, 50, 0).isEmpty());
    }

    private void complete(Task task) {
        Turn turn = active.remove(task.agentId());
        turn.delta().accept("ok");
        turn.finish().accept("COMPLETED", null);
        awaitState(task, "COMPLETED");
    }

    private void awaitTurn(Task task) {
        await().atMost(Duration.ofSeconds(8)).until(() -> store.get(task.agentId(), task.id()).turnId() != null);
    }

    private void awaitState(Task task, String state) {
        await().atMost(Duration.ofSeconds(8)).until(() -> state.equals(store.get(task.agentId(), task.id()).status()));
    }
}
