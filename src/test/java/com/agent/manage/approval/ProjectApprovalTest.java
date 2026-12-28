package com.agent.manage.approval;

import com.agent.manage.artifact.ArtifactService;
import com.agent.manage.common.ApiException;
import com.agent.manage.common.DeliveryFinished;
import com.agent.manage.common.Events;
import com.agent.manage.config.PlatformProperties;
import com.agent.manage.notification.NotificationService;
import com.agent.manage.project.ProjectCommands;
import com.agent.manage.project.ProjectOperation;
import com.agent.manage.project.ProjectService;
import com.agent.manage.task.TaskStore;
import com.agent.manage.task.TaskSteps;
import com.agent.manage.project.ProjectChanges;
import com.agent.manage.project.CommandExecutions;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 项目操作共用审批中心，数据库使用单连接内存库，所有文件都在独立测试目录。 */
class ProjectApprovalTest {
    private static final String AGENT = "writer";
    private static final String TARGET = "Example.java";
    private static final String BEFORE = "class Example {}\n";
    private static final String AFTER = "class Example { int count; }\n";
    private final NotificationService notifications = mock(NotificationService.class);
    private final ApplicationEventPublisher publisher = mock(ApplicationEventPublisher.class);
    private HikariDataSource source;
    private JdbcTemplate jdbc;
    private TransactionTemplate transactions;
    private ProjectService projects;
    private ProjectCommands commands;
    private CommandExecutions executions;
    private ApprovalService approvals;
    private TaskStore tasks;
    private String projectId;
    private String taskId;
    private Path file;

    @BeforeEach
    void setup(@TempDir Path temp) throws IOException {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:sqlite::memory:");
        config.setMaximumPoolSize(1);
        config.addDataSourceProperty("foreign_keys", "on");
        source = new HikariDataSource(config);
        new ResourceDatabasePopulator(new ClassPathResource("db/schema.sql")).execute(source);
        jdbc = new JdbcTemplate(source);
        transactions = new TransactionTemplate(new DataSourceTransactionManager(source));
        Path root = Files.createDirectory(temp.resolve("project")).toRealPath();
        var properties = new PlatformProperties(Files.createDirectory(temp.resolve("platform")), null, "");
        projects = new ProjectService(jdbc, properties);
        commands = spy(new ProjectCommands(projects, properties));
        approvals = new ApprovalService(jdbc, transactions, new ArtifactService(jdbc, properties),
            notifications, new Events(), publisher);
        executions = new CommandExecutions(jdbc, transactions, commands, new Events(), properties);
        approvals.bindProjects(new ProjectChanges(jdbc, projects, transactions), executions, new TaskSteps(jdbc));
        tasks = new TaskStore(jdbc, approvals, notifications);
        projectId = projects.create("示例", root.toString()).id();
        jdbc.update("""
            INSERT INTO conversation(id,agent_id,title,created_at,project_id) VALUES ('chat',?,'项目',1,?)
            """, AGENT, projectId);
        file = root.resolve(TARGET);
    }

    @AfterEach
    void close() {
        executions.shutdown();
        source.close();
    }

    /** 走真实的入队与轮次结束逻辑，不直接插入审批请求。 */
    private String request(ProjectOperation operation) {
        var task = tasks.enqueue(AGENT, "chat", "处理示例", "TEXT", null);
        taskId = task.id();
        assertEquals(projectId, task.projectId());
        assertTrue(tasks.claim(task));
        transactions.executeWithoutResult(tx ->
            assertTrue(tasks.finish(task, "COMPLETED", null, "请审批本次操作", operation)));
        assertEquals("WAITING_APPROVAL", tasks.get(AGENT, taskId).status());
        var pending = approvals.list(new ApprovalService.Filter(AGENT, taskId, "PENDING"), 1, 10);
        assertEquals(1, pending.total());
        String id = pending.items().getFirst().id();
        assertEquals(operation, approvals.detail(AGENT, id).projectOperation());
        verify(notifications).task(taskId, "WAITING_APPROVAL", id, null);
        return id;
    }

    private String requestFile() {
        return request(new ProjectOperation(projectId, "PROJECT_FILE", "补充计数", "仅修改示例文件", "核对文件正文",
            projects.preview(projectId, TARGET, AFTER), null));
    }

    private String requestCommand() {
        return request(new ProjectOperation(projectId, "PROJECT_COMMAND", "检查环境", "只显示 Java 版本", "核对退出码",
            null, commands.preview(projectId, List.of("java", "--version"))));
    }

    @Test
    void modificationOnlyUsesTheApprovedVersionAndDoesNotCreateADownloadableArtifact() throws IOException {
        Files.writeString(file, BEFORE);
        String id = requestFile();
        var change = approvals.detail(AGENT, id).projectOperation().change();
        assertEquals(BEFORE, change.before());
        assertEquals(AFTER, change.after());
        assertTrue(change.diff().contains("-class Example"));
        assertEquals(404, assertThrows(ApiException.class, () -> approvals.approve("designer", id, 1)).status());
        assertEquals(409, assertThrows(ApiException.class, () -> approvals.approve(AGENT, id, 2)).status());
        assertThrows(ApiException.class, () -> approvals.revise(AGENT, id,
            new ApprovalService.Scope(1, "TEXT_FILE", "other.txt", "替换内容")));
        assertThrows(ApiException.class, () -> projects.remove(projectId));
        assertEquals(BEFORE, Files.readString(file));
        var completed = approvals.approve(AGENT, id, 1);
        assertEquals("APPROVED", completed.item().status());
        assertEquals("COMPLETED", completed.item().taskStatus());
        assertEquals(AFTER, Files.readString(file));
        assertNull(completed.artifactId());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM task_artifact", Integer.class));
        // 结算后用户的新修改不能因重复审批被覆盖。
        Files.writeString(file, "用户新内容");
        assertEquals("COMPLETED", approvals.approve(AGENT, id, 1).item().taskStatus());
        assertEquals("用户新内容", Files.readString(file));
        verify(publisher).publishEvent(new DeliveryFinished(AGENT, taskId));
    }

    @Test
    void newFileNeedsExplicitApprovalEvenAfterRestart() throws IOException {
        String id = requestFile();
        approvals.recover();
        assertFalse(Files.exists(file));
        assertEquals("PENDING", approvals.detail(AGENT, id).item().status());
        var result = approvals.approve(AGENT, id, 1);
        assertEquals("COMPLETED", result.item().taskStatus());
        assertEquals(AFTER, Files.readString(file));
    }

    @Test
    void rejectionRevokesWritePermission() {
        String id = requestFile();
        assertEquals("CANCELLED", approvals.reject(AGENT, id, 1).item().taskStatus());
        assertThrows(ApiException.class, () -> approvals.approve(AGENT, id, 1));
        assertFalse(Files.exists(file));
    }

    @Test
    void outsideEditBetweenPreviewAndApprovalIsNeverOverwritten() throws IOException {
        Files.writeString(file, BEFORE);
        String id = requestFile();
        Files.writeString(file, "其他工具已更新");
        var result = approvals.approve(AGENT, id, 1);
        assertEquals("FAILED", result.item().taskStatus());
        assertEquals("PROJECT_FILE_CHANGED", result.errorCode());
        assertEquals("其他工具已更新", Files.readString(file));
        assertNull(result.artifactId());
        verify(notifications).task(taskId, "FAILED", id, null);
    }

    @Test
    void approvedCommandRunsOnceAndRetainsItsResult() throws Exception {
        String id = requestCommand();
        var request = approvals.detail(AGENT, id);
        assertNull(request.executionResult());
        verify(commands, never()).run(anyString(), any());
        approvals.approve(AGENT, id, 1);
        // 等待异步命令正常结算。shutdown 会主动取消仍在排队的操作。
        verify(publisher, timeout(20000)).publishEvent(new DeliveryFinished(AGENT, taskId));
        var completed = approvals.detail(AGENT, id);
        assertEquals("COMPLETED", completed.item().taskStatus());
        assertNotNull(completed.executionResult());
        assertNull(completed.artifactId());
        assertEquals(completed.executionResult(), approvals.approve(AGENT, id, 1).executionResult());
        verify(commands).run(projectId, request.projectOperation().command());
        verify(publisher).publishEvent(new DeliveryFinished(AGENT, taskId));
    }

    @Test
    void rejectedCommandIsNeverStarted() {
        String id = requestCommand();
        assertEquals("REJECTED", approvals.reject(AGENT, id, 1).item().status());
        approvals.recover();
        assertThrows(ApiException.class, () -> approvals.approve(AGENT, id, 1));
        verify(commands, never()).run(anyString(), any());
    }

    @Test
    void cancellationKeepsScopedLogsAndCannotStartAnotherProcess() throws Exception {
        var started = new CountDownLatch(1);
        doAnswer(call -> {
            Consumer<String> output = call.getArgument(2);
            BooleanSupplier stop = call.getArgument(3);
            output.accept("中文测试\npassword=test-value\n");
            started.countDown();
            for (int i = 0; i < 300 && !stop.getAsBoolean(); i++) {
                Thread.sleep(10);
            }
            return new ProjectCommands.Result(-1, false, "停止", 0, false);
        }).when(commands).run(anyString(), any(), any(), any());
        String approval = requestCommand();
        approvals.approve(AGENT, approval, 1);
        assertTrue(started.await(15, TimeUnit.SECONDS));
        var execution = executions.list(AGENT, projectId, taskId, 1, 10).items().getFirst();
        assertEquals("RUNNING", execution.status());
        String id = execution.id();
        assertEquals(404, assertThrows(ApiException.class, () -> executions.logs("designer", id, 0, 20)).status());
        var first = executions.logs(AGENT, id, 0, 5);
        assertEquals(3, first.nextCursor());
        assertEquals("中", first.text());
        assertTrue(first.hasMore());
        var rest = executions.logs(AGENT, id, first.nextCursor(), 4096);
        assertTrue(rest.text().startsWith("文测试"));
        assertFalse(rest.text().contains("test-value"));
        executions.cancel(AGENT, id);
        executions.shutdown();
        assertEquals("CANCELLED", executions.get(AGENT, id).status());
        assertEquals("CANCELLED", approvals.approve(AGENT, approval, 1).item().taskStatus());
        verify(commands, times(1)).run(anyString(), any(), any(), any());
    }

    /** 手工继续只消费最新结果，自动继续每次仍需要一张全新的审批。 */
    @Test
    void limitsAutomaticRoundsAndKeepsEachAssistantMessage() throws IOException {
        Files.writeString(file, BEFORE);
        String first = requestFile();
        jdbc.update("UPDATE task SET model='example', reasoning_effort='low' WHERE id=?", taskId);
        String current = first;
        for (int step = 1; step <= 6; step++) {
            if (step > 1) {
                var task = tasks.get(AGENT, taskId);
                assertEquals("QUEUED", task.status());
                assertTrue(tasks.claim(task));
                var op = new ProjectOperation(projectId, "PROJECT_FILE", "逐轮验证", "单文件", "核对文本",
                    projects.preview(projectId, TARGET, AFTER + "// " + step), null);
                transactions.executeWithoutResult(tx -> tasks.finish(task, "COMPLETED", null, "发起变更", op));
                current = approvals.list(new ApprovalService.Filter(AGENT, taskId, "PENDING"), 1, 1).items().getFirst().id();
                assertNotEquals(first, current);
            }
            assertEquals("WAITING_APPROVAL", tasks.get(AGENT, taskId).status());
            approvals.approve(AGENT, current, step, true);
        }
        assertEquals("COMPLETED", tasks.get(AGENT, taskId).status());
        assertEquals(6, jdbc.queryForObject("SELECT COUNT(*) FROM message WHERE role='ASSISTANT'", Integer.class));
        var steps = new TaskSteps(jdbc);
        assertEquals(6, steps.list(taskId).size());
        String last = current;
        assertThrows(ApiException.class, () -> transactions.executeWithoutResult(tx -> steps.resume(taskId, first, false)));
        transactions.executeWithoutResult(tx -> steps.resume(taskId, last, false));
        assertThrows(ApiException.class, () -> transactions.executeWithoutResult(tx -> steps.resume(taskId, last, false)));
        assertEquals("QUEUED", tasks.get(AGENT, taskId).status());
        assertEquals("low", tasks.get(AGENT, taskId).reasoningEffort());
    }

    /** 模拟领取成功后、执行结果持久化前宕机，无法判断命令是否已执行时必须转为人工核对。 */
    @Test
    void recoveringAnUnsettledCommandNeverStartsASecondProcess() {
        String id = requestCommand();
        jdbc.update("UPDATE approval_request SET status='APPROVED',decided_at=2 WHERE id=?", id);
        jdbc.update("UPDATE task SET status='SAVING' WHERE id=?", taskId);
        approvals.recover();
        approvals.recover();
        assertEquals("PENDING_REVIEW", tasks.get(AGENT, taskId).status());
        assertEquals("PENDING_REVIEW", approvals.approve(AGENT, id, 1).item().taskStatus());
        verify(commands, never()).run(anyString(), any());
    }
}
