package com.agent.manage.notification;

import com.agent.manage.common.ApiErrors;
import com.agent.manage.common.ApiException;
import com.agent.manage.common.Events;
import com.agent.manage.notification.NotificationService.Notice;
import com.agent.manage.notification.NotificationService.Settings;
import com.agent.manage.notification.NotificationService.Statistics;
import com.agent.manage.notification.NotificationService.Type;
import com.sun.jna.Native;
import com.sun.jna.Platform;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 使用隔离数据库及可控的 Windows 回执，测试不会向当前桌面发出提醒。 */
class NotificationServiceTest {
    private final Events events = mock(Events.class);
    private final WindowsNotificationService desktop = mock(WindowsNotificationService.class);
    private final Settings enabled = new Settings(true, true, true, false, true, true, true);
    private JdbcTemplate jdbc;
    private TransactionTemplate transactions;
    private NotificationService service;

    @BeforeEach
    void prepare(@TempDir Path directory) {
        var source = new DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("notices.db")
            + "?foreign_keys=on&busy_timeout=5000");
        new ResourceDatabasePopulator(new ClassPathResource("db/schema.sql")).execute(source);
        jdbc = new JdbcTemplate(source);
        transactions = new TransactionTemplate(new DataSourceTransactionManager(source));
        service = new NotificationService(jdbc, events, desktop);
        jdbc.update("""
            INSERT INTO conversation(id,agent_id,title,created_at) VALUES
            ('a','writer','private-title',1),('b','designer','private-title',1)
            """);
        jdbc.update("""
            INSERT INTO task(id,agent_id,conversation_id,status,goal,created_at) VALUES
            ('t1','writer','a','RUNNING','private-goal',1),('t2','designer','b','RUNNING','private-goal',1)
            """);
    }

    /** 监控和策略消息独立去重，规则开关仅改变桌面投递，不改变站内持久化。 */
    @Test
    void deduplicatesMonitorMessagesAndHidesDeletedRules() {
        service.update(enabled);
        jdbc.update("""
            INSERT INTO monitor_rule(id,agent_id,name,target,metric,unit,direction,warning_threshold,critical_threshold,
                recovery_threshold,ttl_seconds,goal,version,status,created_at,updated_at)
            VALUES ('r','writer','测试','对象','资源','%','BELOW',30,15,40,15,'目标',1,'ENABLED',1,1)
            """);
        jdbc.update("""
            INSERT INTO monitor_event(id,rule_id,rule_version,type,context,created_at)
            VALUES ('e','r',1,'WARNING','{}',1)
            """);
        jdbc.update("""
            INSERT INTO monitor_advice(id,rule_id,event_id,attempt,task_id,status,created_at)
            VALUES ('d','r','e',1,'t1','VALID',1)
            """);
        transactions.executeWithoutResult(tx -> {
            service.monitor("r", "e", null, "MONITOR_WARNING");
            service.monitor("r", "e", null, "MONITOR_WARNING");
        });
        verifyNoInteractions(desktop);
        jdbc.update("UPDATE monitor_rule SET desktop_enabled=1 WHERE id='r'");
        transactions.executeWithoutResult(tx -> {
            service.monitor("r", "e", "d", "ADVICE_READY");
            service.monitor("r", "e", "d", "ADVICE_READY");
        });
        assertEquals(2, service.statistics("writer", null).total());
        Notice latest = service.list("writer", Type.ADVICE_READY, false, 1, 20).items().getFirst();
        assertEquals("d", latest.adviceId());
        assertEquals("t1", latest.taskId());
        verify(desktop, times(1)).submit(latest.id());
        jdbc.update("UPDATE monitor_rule SET deleted_at=2 WHERE id='r'");
        assertEquals(0, service.statistics(null, null).total());
    }

    /** 和 TaskStore 一样，将任务更新与通知插入放入同一事务。 */
    private void transition(String id, String status) {
        jdbc.update("UPDATE task SET status=? WHERE id=?", status, id);
        service.task(id, status, null, null);
    }

    @Test
    void emitsOnlyOnceAfterCommitAndRejectsStaleReceipts() {
        service.update(enabled);
        transactions.executeWithoutResult(tx -> {
            transition("t1", "COMPLETED");
            tx.setRollbackOnly();
        });
        assertEquals(0, service.statistics(null, null).total());
        verifyNoInteractions(events, desktop);
        transactions.executeWithoutResult(tx -> {
            transition("t1", "COMPLETED");
            service.task("t1", "COMPLETED", null, null);
            service.task("t1", "FAILED", null, null);
            verifyNoInteractions(events, desktop);
        });
        var page = service.list(null, null, null, 1, 20);
        assertEquals(1, page.total());
        Notice notice = page.items().getFirst();
        assertEquals("PENDING", notice.desktopStatus());
        assertEquals("TASK_COMPLETED", notice.type());
        assertEquals("writer", notice.agentId());
        assertEquals("a", notice.conversationId());
        assertEquals("t1", notice.taskId());
        assertFalse(notice.toString().contains("private-"));
        verify(desktop).submit(notice.id());
        verify(events).send("notification.created", notice);
        verify(events).send("notification.count.changed", Map.of("refresh", true));
        // 模拟重启后再次接收同一回执，不能重新发送上次结果未明的提醒。
        service = new NotificationService(jdbc, events, desktop);
        transactions.executeWithoutResult(tx -> service.task("t1", "COMPLETED", null, null));
        verifyNoMoreInteractions(desktop, events);
    }

    @Test
    void keepsSeparateApprovalVersionsReviewAndOutcome() {
        transactions.executeWithoutResult(tx -> {
            jdbc.update("UPDATE task SET status='WAITING_APPROVAL' WHERE id='t1'");
            for (int version : List.of(1, 2)) {
                String id = "p" + version;
                jdbc.update("""
                    INSERT INTO approval_request(id,task_id,version,status,delivery_type,file_name,content,size_bytes,
                                                 sha256,created_at)
                    VALUES (?,'t1',?,'PENDING','TEXT_FILE','test.txt','private-content',15,'digest',1)
                    """, id, version);
                service.task("t1", "WAITING_APPROVAL", id, null);
                service.task("t1", "WAITING_APPROVAL", id, null);
                jdbc.update("UPDATE approval_request SET status=? WHERE id=?",
                    version == 1 ? "SUPERSEDED" : "APPROVED", id);
            }
            transition("t1", "PENDING_REVIEW");
            service.task("t1", "PENDING_REVIEW", "p2", null);
            jdbc.update("UPDATE task SET status='COMPLETED' WHERE id='t1'");
            jdbc.update("""
                INSERT INTO task_artifact(id,task_id,approval_id,file_name,size_bytes,sha256,created_at)
                VALUES ('file','t1','p2','test.txt',15,'digest',2)
                """);
            service.task("t1", "COMPLETED", "p2", "file");
        });
        assertEquals(4, service.statistics(null, null).total());
        assertEquals(1, service.statistics(null, Type.REVIEW_REQUIRED).total());
        var approvals = service.list("writer", Type.APPROVAL_REQUIRED, false, 1, 10);
        assertEquals(List.of("p2", "p1"), approvals.items().stream().map(Notice::approvalId).toList());
        Notice completed = service.list(null, Type.TASK_COMPLETED, null, 1, 1).items().getFirst();
        assertEquals("file", completed.artifactId());
        assertEquals("p2", completed.approvalId());
        assertEquals("DISABLED", completed.desktopStatus());
        verifyNoInteractions(desktop);
    }

    @Test
    void respectsVisibilityFiltersAndFirstReadTime() {
        transactions.executeWithoutResult(tx -> {
            transition("t1", "FAILED");
            transition("t2", "INTERRUPTED");
            service.auth("USAGE_LIMIT");
        });
        assertEquals(new Statistics(3, 3, 0), service.statistics(null, null));
        assertEquals(1, service.list(null, null, null, 2, 1).items().size());
        assertTrue(service.list(null, null, null, 4, 1).items().isEmpty());
        String id = service.list("writer", Type.TASK_FAILED, false, 1, 1).items().getFirst().id();
        Notice read = transactions.execute(tx -> service.read(id));
        assertTrue(read.read());
        assertNotNull(read.readAt());
        assertEquals(read, transactions.execute(tx -> service.read(id)));
        verify(events).send("notification.read", Map.of("id", id));
        assertEquals(1, service.list(null, null, true, 1, 20).total());
        jdbc.update("UPDATE agent SET deleted_at=2 WHERE id='writer'");
        assertEquals(new Statistics(2, 2, 0), service.statistics(null, null));
        assertEquals(0, service.list("writer", null, null, 1, 1).total());
        assertEquals(404, assertThrows(ApiException.class, () -> service.read(id)).status());
        transactions.executeWithoutResult(tx -> {
            assertEquals(2, service.readAll());
            assertEquals(0, service.readAll());
        });
        verify(events).send("notification.read", Map.of("all", true));
        assertEquals(new Statistics(2, 0, 2), service.statistics(null, null));
    }

    @Test
    void recordsOnlyAuthStateTransitionsIncludingAfterRestart() {
        transactions.executeWithoutResult(tx -> {
            service.auth("NOT_LOGGED_IN");
            service.auth("PLAN_DENIED");
            service.auth("PLAN_DENIED");
            service.auth("UNVERIFIED");
            service.auth("READY");
            service.auth("AUTH_EXPIRED");
            service.auth("USAGE_LIMIT");
        });
        service = new NotificationService(jdbc, events, desktop);
        transactions.executeWithoutResult(tx -> {
            service.auth("USAGE_LIMIT");
            service.auth("READY");
            service.auth("USAGE_LIMIT");
        });
        assertEquals(2, service.statistics(null, Type.AUTH_REQUIRED).total());
        assertEquals(2, service.statistics(null, Type.USAGE_LIMIT).total());
        assertEquals(0, service.statistics("writer", null).total());
        verifyNoInteractions(desktop);
    }

    @Test
    void recordsDesktopResultsWithoutChangingInboxOrRetryingFailures() {
        AtomicInteger attempts = new AtomicInteger();
        var fake = new WindowsNotificationService(jdbc) {
            @Override
            String show(String title, String content) {
                return switch (attempts.incrementAndGet()) {
                    case 1 -> "SUBMITTED";
                    case 2 -> "UNAVAILABLE";
                    default -> throw new IllegalStateException("synthetic failure");
                };
            }
        };
        try {
            service = new NotificationService(jdbc, events, fake);
            assertEquals(new Settings(false, true, true, false, true, true, true), service.settings());
            service.update(enabled);
            transactions.executeWithoutResult(tx -> {
                transition("t1", "COMPLETED");
                transition("t2", "CANCELLED");
                service.auth("AUTH_EXPIRED");
                service.auth("USAGE_LIMIT");
            });
            await().untilAsserted(() -> assertEquals(List.of("FAILED", "UNAVAILABLE", "DISABLED", "SUBMITTED"),
                service.list(null, null, null, 1, 20).items().stream().map(Notice::desktopStatus).toList()));
            assertEquals(new Statistics(4, 4, 0), service.statistics(null, null));
            assertEquals(3, attempts.get());
        } finally {
            fake.stop();
        }
    }

    @Test
    void validatesFiltersAndRequiresEverySettingsField() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(new NotificationController(service))
            .setControllerAdvice(new ApiErrors()).build();
        mvc.perform(get("/api/notifications")).andExpect(status().isOk())
            .andExpect(jsonPath("$.pageSize").value(20)).andExpect(jsonPath("$.total").value(0));
        mvc.perform(get("/api/notifications").param("pageSize", "101")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/notifications").param("type", "INVALID")).andExpect(status().isBadRequest());
        mvc.perform(put("/api/notification-settings").contentType(MediaType.APPLICATION_JSON)
            .content("{\"desktopEnabled\":true}")).andExpect(status().isBadRequest());
        assertFalse(service.settings().desktopEnabled());
    }

    @Test
    void mapsWindowsUnicodeNotificationLayoutWithoutCallingShell() {
        if (Platform.isWindows()) {
            assertEquals(Native.POINTER_SIZE == 8 ? 976 : 956, new WindowsNotificationService.Icon().size());
        }
    }
}
