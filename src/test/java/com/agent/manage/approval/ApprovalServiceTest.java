package com.agent.manage.approval;

import com.agent.manage.approval.ApprovalService.Filter;
import com.agent.manage.approval.ApprovalService.Scope;
import com.agent.manage.artifact.ArtifactService;
import com.agent.manage.common.ApiErrors;
import com.agent.manage.common.ApiException;
import com.agent.manage.common.DeliveryFinished;
import com.agent.manage.common.Events;
import com.agent.manage.config.PlatformProperties;
import com.agent.manage.notification.NotificationService;
import com.agent.manage.task.TaskStore;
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
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 使用与正式环境相同的单连接约束，审批读写均走真实 SQLite，产物只保存在临时目录。 */
class ApprovalServiceTest {
    private static final Filter ALL = new Filter(null, null, null);
    private static final String OUTPUT = "桥下的雨。\n";
    private final NotificationService notifications = mock(NotificationService.class);
    private final Events events = mock(Events.class);
    private final ApplicationEventPublisher publisher = mock(ApplicationEventPublisher.class);
    @TempDir
    Path directory;
    private HikariDataSource source;
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private ApprovalService approvals;
    private TaskStore tasks;
    private String taskId;
    private String id;
    private Path target;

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
        approvals = new ApprovalService(jdbc, tx, artifacts, notifications, events, publisher);
        tasks = new TaskStore(jdbc, approvals, notifications);
        jdbc.update("INSERT INTO conversation(id,agent_id,title,created_at) VALUES ('chat','writer','章节',1)");
        var task = tasks.enqueue("writer", "chat", "写作", "MARKDOWN_FILE", "草稿.md");
        taskId = task.id();
        assertTrue(tasks.claim(task));
        tx.executeWithoutResult(status -> assertTrue(tasks.finish(task, "COMPLETED", null, OUTPUT)));
        assertFalse(tasks.finish(task, "COMPLETED", null, "迟到的回复"));
        id = approvals.list(ALL, 1, 10).items().getFirst().id();
        target = directory.resolve(approvals.detail("writer", id).relativePath());
    }

    @AfterEach
    void close() {
        source.close();
    }

    /** 错误审批参数不得触发保存、拒绝或替换用户实际看过的版本。 */
    @Test
    void decisionsRequireOnlyAnExactIntegerVersion() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(new ApprovalController(approvals))
            .setControllerAdvice(new ApiErrors()).build();
        String path = "/api/approvals/" + id;
        for (String action : List.of("/approve", "/reject")) {
            for (String body : List.of("{\"version\":1,\"fileName\":\"other.md\"}",
                "{\"content\":\"change\",\"version\":1}", "{\"version\":1,\"unknown\":null}", "{}")) {
                mvc.perform(post(path + action).header("X-Agent-Id", "writer")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("BAD_REQUEST"));
            }
        }
        for (String version : List.of("1.5", "1.0", "\"1\"", "0", "-1", "2147483648", "null", "true")) {
            for (String action : List.of("/approve", "/reject")) {
                mvc.perform(post(path + action).header("X-Agent-Id", "writer")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"version\":" + version + "}"))
                    .andExpect(status().isBadRequest());
            }
            mvc.perform(put(path + "/scope").header("X-Agent-Id", "writer")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"version\":" + version + ",\"fileName\":\"new.txt\",\"deliveryType\":\"TEXT_FILE\"}"))
                .andExpect(status().isBadRequest());
        }
        assertFalse(Files.exists(target));
        assertEquals(1, approvals.statistics(ALL).pending());
        assertEquals(1, approvals.history("writer", taskId).size());
        mvc.perform(post(path + "/reject").header("X-Agent-Id", "writer")
                .contentType(MediaType.APPLICATION_JSON).content("{\"version\":1}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("REJECTED"));
    }

    @Test
    void rejectsWithoutFileAndKeepsOriginalMessages() {
        approvals.recover();
        assertFalse(Files.exists(target.getParent()));
        assertEquals("WAITING_APPROVAL", tasks.get("writer", taskId).status());
        var next = tasks.enqueue("writer", "chat", "后续", "TEXT", null);
        assertNull(tasks.next());
        assertEquals(404, assertThrows(ApiException.class, () -> approvals.approve("designer", id, 1)).status());
        assertEquals(409, assertThrows(ApiException.class, () -> approvals.reject("writer", id, 2)).status());
        var result = approvals.reject("writer", id, 1);
        assertEquals("REJECTED", result.item().status());
        assertEquals("CANCELLED", result.item().taskStatus());
        assertEquals("APPROVAL_REJECTED", result.errorCode());
        assertEquals(OUTPUT, jdbc.queryForObject("SELECT content FROM message WHERE role='ASSISTANT'", String.class));
        assertEquals(next.id(), tasks.next().id());
        assertEquals(409, assertThrows(ApiException.class, () -> approvals.approve("writer", id, 1)).status());
        assertFalse(Files.exists(target.getParent()));
        verify(notifications).task(taskId, "CANCELLED", id, null);
        verify(publisher).publishEvent(new DeliveryFinished("writer", taskId));
    }

    @Test
    void scopeChangeNeedsNewDecisionAndPreservesAuditTrail() throws Exception {
        assertThrows(ApiException.class, () -> approvals.revise("writer", id,
            new Scope(1, "TEXT_FILE", "../代写.txt", null)));
        var changed = approvals.revise("writer", id, new Scope(1, "TEXT_FILE", "章节.txt", "修改后"));
        String updated = changed.item().id();
        assertNotEquals(id, updated);
        assertEquals(2, changed.item().version());
        assertEquals("SUPERSEDED", approvals.detail("writer", id).item().status());
        assertThrows(ApiException.class, () -> approvals.approve("writer", id, 1));
        assertThrows(ApiException.class, () -> approvals.approve("writer", updated, 1));
        assertFalse(Files.exists(target.getParent()));
        var result = approvals.approve("writer", updated, 2);
        assertEquals("COMPLETED", result.item().taskStatus());
        assertEquals("NOT_PENDING_REVIEW", assertThrows(ApiException.class,
            () -> tasks.review("writer", taskId, "COMPLETED")).code());
        assertEquals("修改后", Files.readString(directory.resolve(result.relativePath())));
        assertFalse(Files.exists(target));
        assertEquals(5, result.operations().size());
        assertEquals(2, approvals.statistics(ALL).total());
        assertEquals(1, approvals.statistics(new Filter("writer", taskId, "APPROVED")).approved());
        assertEquals(0, approvals.list(new Filter("designer", null, null), 1, 10).total());
        assertEquals(OUTPUT, approvals.detail("writer", id).content());
        verify(notifications).task(taskId, "WAITING_APPROVAL", updated, null);
        jdbc.update("UPDATE agent SET deleted_at=10 WHERE id='writer'");
        assertTrue(approvals.history("writer", taskId).isEmpty());
        assertEquals(0, approvals.statistics(ALL).total());
        assertEquals(404, assertThrows(ApiException.class, () -> approvals.detail("writer", updated)).status());
    }

    /** 一旦允许加入外层事务，数据库回滚后文件会残留且无法通过审批记录追踪。 */
    @Test
    void nestedApprovalIsRejectedBeforeClaimOrFileWrite() {
        tx.executeWithoutResult(status -> {
            assertThrows(IllegalStateException.class, () -> approvals.approve("writer", id, 1));
            assertEquals("PENDING", approvals.detail("writer", id).item().status());
            status.setRollbackOnly();
        });
        assertFalse(Files.exists(target.getParent()));
        assertEquals("WAITING_APPROVAL", tasks.get("writer", taskId).status());
        assertEquals(1, approvals.history("writer", taskId).size());
        verifyNoInteractions(publisher);
        assertEquals("COMPLETED", approvals.approve("writer", id, 1).item().taskStatus());
    }

    /** 10 份并发请求只能有 1 份取得写入资格，重复调用最多读取到已批准但尚在保存的快照。 */
    @Test
    void concurrentApprovalSavesOnlyOnce() throws Exception {
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var release = new CountDownLatch(1);
            var replies = new ArrayList<Future<ApprovalService.Detail>>();
            for (int i = 0; i < 10; i++) {
                replies.add(executor.submit(() -> {
                    release.await();
                    return approvals.approve("writer", id, 1);
                }));
            }
            release.countDown();
            for (var reply : replies) {
                assertEquals("APPROVED", reply.get(15, TimeUnit.SECONDS).item().status());
            }
        }
        var result = approvals.detail("writer", id);
        assertEquals("COMPLETED", result.item().taskStatus());
        assertNotNull(result.artifactId());
        assertEquals(OUTPUT, Files.readString(target));
        assertEquals(3, result.operations().size());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM task_artifact", Integer.class));
        assertThrows(ApiException.class, () -> approvals.reject("writer", id, 1));
        verify(notifications).task(taskId, "COMPLETED", id, result.artifactId());
        verify(publisher).publishEvent(new DeliveryFinished("writer", taskId));
        verify(events).send(eq("artifact.created"), any());
    }

    @Test
    void rollbackDoesNotPublishAndCancellationRevokesApproval() {
        clearInvocations(events);
        tx.executeWithoutResult(status -> {
            approvals.revise("writer", id, new Scope(1, "TEXT_FILE", "另存.txt", null));
            status.setRollbackOnly();
        });
        verifyNoInteractions(events);
        assertEquals(1, approvals.statistics(ALL).pending());
        approvals.cancel("writer", taskId);
        assertEquals("CANCELLED", approvals.detail("writer", id).item().status());
        assertThrows(ApiException.class, () -> approvals.approve("writer", id, 1));
        assertFalse(Files.exists(target));
    }

    @Test
    void rejectsUnexpectedSnapshotBeforeWritingAndDoesNotReplaceExistingFile() throws Exception {
        jdbc.update("UPDATE approval_request SET content='意外改动' WHERE id=?", id);
        assertEquals("APPROVAL_SCOPE_CHANGED",
            assertThrows(ApiException.class, () -> approvals.approve("writer", id, 1)).code());
        assertFalse(Files.exists(target));
        jdbc.update("UPDATE approval_request SET content=? WHERE id=?", OUTPUT, id);
        Files.createDirectories(target.getParent());
        Files.writeString(target, "已有文件");
        var result = approvals.approve("writer", id, 1);
        assertEquals("FAILED", result.item().taskStatus());
        assertEquals("FILE_EXISTS", result.errorCode());
        assertEquals("已有文件", Files.readString(target));
        assertNull(result.artifactId());
        verify(notifications).task(taskId, "FAILED", id, null);
    }

    @Test
    void restartOnlyVerifiesExistingContent() throws Exception {
        saving();
        Files.createDirectories(target.getParent());
        Files.writeString(target, OUTPUT);
        approvals.recover();
        approvals.recover();
        var result = approvals.detail("writer", id);
        assertEquals("COMPLETED", result.item().taskStatus());
        assertNotNull(result.artifactId());
        verify(notifications).task(taskId, "COMPLETED", id, result.artifactId());
    }

    @Test
    void restartDoesNotReplayWhenFileIsMissing() {
        saving();
        approvals.recover();
        assertFalse(Files.exists(target.getParent()));
        assertEquals("PENDING_REVIEW", tasks.get("writer", taskId).status());
        assertNull(approvals.approve("writer", id, 1).artifactId());
        assertFalse(Files.exists(target));
        verify(notifications).task(taskId, "PENDING_REVIEW", id, null);
    }

    /** 预置提交批准后、结算前的中间状态。 */
    private void saving() {
        jdbc.update("UPDATE approval_request SET status='APPROVED',decided_at=1 WHERE id=?", id);
        jdbc.update("UPDATE task SET status='SAVING' WHERE id=?", taskId);
    }
}
