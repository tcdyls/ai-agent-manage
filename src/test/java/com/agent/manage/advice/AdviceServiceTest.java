package com.agent.manage.advice;

import com.agent.manage.advice.AdviceService.Advice;
import com.agent.manage.advice.AdviceService.Filter;
import com.agent.manage.agent.AgentService;
import com.agent.manage.approval.ApprovalService;
import com.agent.manage.common.ApiException;
import com.agent.manage.common.Events;
import com.agent.manage.conversation.ConversationService;
import com.agent.manage.memory.MemoryService;
import com.agent.manage.monitor.MonitorRuleService;
import com.agent.manage.notification.NotificationService;
import com.agent.manage.task.TaskService;
import com.agent.manage.task.TaskStore;
import com.agent.manage.task.TaskStore.Task;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Queue;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 真实 SQLite 和任务存储，异步工作由测试手动出队；不依赖账号、网络或实际系统时钟的等待。 */
class AdviceServiceTest {
    private static final Filter ALL = new Filter(null, null, null, null);
    private static final String ANSWER = """
        {"riskLevel":"WARNING","summary":"资源预警","recommendation":"回补","reason":"资源不足","alternative":"撤退"}
        """;
    private final Queue<Runnable> jobs = new ArrayDeque<>();
    private final TaskService tasks = mock(TaskService.class);
    private final Events events = mock(Events.class);
    private final NotificationService notifications = mock(NotificationService.class);
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private TaskStore store;
    private AdviceService service;

    /** 建立处于预警中的一条规则和一份独立的分析上下文。 */
    @BeforeEach
    void prepare(@TempDir Path directory) {
        var ds = new DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("advice.db") + "?foreign_keys=on");
        new ResourceDatabasePopulator(new ClassPathResource("db/schema.sql")).execute(ds);
        jdbc = new JdbcTemplate(ds);
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        var agents = new AgentService(jdbc, mock(MonitorRuleService.class));
        var chats = new ConversationService(jdbc, agents, mock(MemoryService.class));
        store = new TaskStore(jdbc, mock(ApprovalService.class), notifications);
        var beans = new DefaultListableBeanFactory();
        beans.registerSingleton("taskService", tasks);
        beans.registerSingleton("taskStore", store);
        service = new AdviceService(jdbc, tx, beans.getBeanProvider(TaskService.class),
            beans.getBeanProvider(TaskStore.class), chats, new AdviceContent(jdbc), notifications, events, jobs::add);
        ReflectionTestUtils.invokeMethod(store, "bindAdvice", service);
        jdbc.update("""
            INSERT INTO monitor_rule(id,agent_id,name,target,metric,unit,direction,warning_threshold,critical_threshold,
                recovery_threshold,ttl_seconds,auto_analyze,goal,version,status,created_at,updated_at)
            VALUES ('r','writer','资源','目标','余量','%','BELOW',30,15,40,15,1,'保证安全',1,'ENABLED',1,1)
            """);
        jdbc.update("""
            INSERT INTO monitor_event(id,rule_id,rule_version,cycle_id,type,value,context,
                observed_at,received_at,created_at)
            VALUES ('e','r',1,'cycle','WARNING',28,'{}',100,105,107)
            """);
        jdbc.update("""
            INSERT INTO monitor_state(rule_id,state,risk_level,cycle_id,current_event_id,value,context,observed_at,
                received_at,valid_until) VALUES ('r','WARNING','WARNING','cycle','e',25,'{"food":3}',130,135,?)
            """, System.currentTimeMillis() + 600000L);
    }

    /** 模拟监控事务在写入事件后触发新建议，只有提交完成才会执行入队任务。 */
    private Advice queue() {
        tx.executeWithoutResult(t -> service.create("e"));
        jobs.remove().run();
        return latest();
    }

    /** 多次人工分析时最新尝试在最前。 */
    private Advice latest() {
        return service.list(ALL, 1, 20).items().getFirst();
    }

    /** 使用真实领取路径，使后续回调安全地更新任务终态。 */
    private Task start(Advice advice) {
        Task task = store.get("writer", advice.taskId());
        assertTrue(store.claim(task));
        assertTrue(tx.execute(t -> service.begin(task)).booleanValue());
        assertEquals("GENERATING", latest().status());
        return task;
    }

    @Test
    void rollbackAndDuplicateEventDoNotScheduleExtraRequests() {
        tx.executeWithoutResult(t -> {
            service.create("e");
            assertTrue(jobs.isEmpty());
            t.setRollbackOnly();
        });
        verifyNoInteractions(events);
        assertEquals(0, service.list(ALL, 1, 20).total());
        Advice first = queue();
        tx.executeWithoutResult(t -> service.create("e"));
        assertTrue(jobs.isEmpty());
        assertEquals(first.id(), service.analyze("writer", "e").id());
        assertEquals(1, service.list(ALL, 1, 20).total());
        verify(tasks, times(1)).prepareDerived();
    }

    @Test
    void disabledAndUnavailableRequestsStayLocalUntilManualAnalysis() {
        jdbc.update("UPDATE monitor_rule SET auto_analyze=0 WHERE id='r'");
        tx.executeWithoutResult(t -> service.create("e"));
        assertEquals("AUTO_DISABLED", latest().errorCode());
        assertTrue(jobs.isEmpty());
        verifyNoInteractions(tasks);
        when(tasks.prepareDerived()).thenThrow(new ApiException(429, "USAGE_LIMIT", "用量受限")).thenReturn(0L);
        tx.executeWithoutResult(t -> service.analyze("writer", "e"));
        jobs.remove().run();
        assertEquals("SKIPPED", latest().status());
        assertEquals("USAGE_LIMIT", latest().errorCode());
        assertTrue(jobs.isEmpty());
        assertNull(latest().taskId());
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM conversation", Integer.class));
        tx.executeWithoutResult(t -> service.analyze("writer", "e"));
        jobs.remove().run();
        assertEquals("PENDING", latest().status());
        assertEquals(3, latest().attempt());
        assertNotNull(latest().taskId());
        verifyNoInteractions(notifications);
    }

    @Test
    void isolatedMaterialUsesCurrentValuesAndValidResponseNotifiesOnlyOnce() {
        Advice advice = queue();
        Task queued = store.get("writer", advice.taskId());
        assertEquals("MONITOR", queued.sourceType());
        assertEquals("TEXT", queued.deliveryType());
        assertEquals(advice.id(), queued.sourceId());
        assertFalse(queued.goal().contains("food"));
        String input = service.material(queued);
        assertTrue(input.contains("保证安全"));
        assertTrue(input.contains("WARNING"));
        assertTrue(input.contains("28"));
        assertTrue(input.contains("25"));
        assertTrue(input.contains("\"food\":3"));
        Task task = start(advice);
        tx.executeWithoutResult(t -> store.finish(task, "COMPLETED", null, ANSWER));
        tx.executeWithoutResult(t -> service.finish(task.id(), "COMPLETED", null, ANSWER));
        Advice valid = service.detail("writer", advice.id());
        assertEquals("VALID", valid.status());
        assertEquals("回补", valid.recommendation());
        assertNotNull(valid.durationMs());
        assertEquals(valid.id(), service.analyze("writer", "e").id());
        verify(notifications).monitor("r", "e", advice.id(), "ADVICE_READY");
        verifyNoMoreInteractions(notifications);
        jdbc.update("UPDATE monitor_state SET valid_until=0");
        assertEquals("EXPIRED", service.detail("writer", advice.id()).status());
        assertEquals(0, service.list(new Filter(null, null, null, "VALID"), 1, 1).total());
        assertEquals(1, service.list(new Filter(null, null, null, "EXPIRED"), 1, 1).total());
        tx.executeWithoutResult(t -> service.expire("r"));
        assertEquals("EXPIRED", latest().status());
        assertEquals("回补", latest().recommendation());
    }

    @Test
    void queuedAndInFlightRecoveryNeverAdvertiseOldAdvice() {
        Advice waiting = queue();
        tx.executeWithoutResult(t -> service.expire("r"));
        assertEquals("CANCELLED", store.get("writer", waiting.taskId()).status());
        assertEquals("EXPIRED", latest().status());
        jobs.remove().run();
        verify(tasks).wakeQueue();
        tx.executeWithoutResult(t -> service.analyze("writer", "e"));
        jobs.remove().run();
        Task running = start(latest());
        jdbc.update("UPDATE monitor_state SET state='NORMAL',current_event_id=NULL,cycle_id=NULL");
        tx.executeWithoutResult(t -> service.expire("r"));
        tx.executeWithoutResult(t -> store.finish(running, "COMPLETED", null, ANSWER));
        assertEquals("EXPIRED", latest().status());
        assertNotNull(latest().expiredAt());
        assertNull(latest().summary());
        assertEquals(409, assertThrows(ApiException.class, () -> service.analyze("writer", "e")).status());
        verifyNoInteractions(notifications);
    }

    @Test
    void rechecksDataBeforeStartAndOnResponseEvenBeforeTheDeadlineSweep() {
        Advice waiting = queue();
        jdbc.update("UPDATE monitor_state SET valid_until=0");
        assertFalse(tx.execute(t -> service.begin(store.get("writer", waiting.taskId()))).booleanValue());
        assertEquals("EXPIRED", latest().status());
        jobs.clear();
        jdbc.update("UPDATE monitor_state SET valid_until=?", System.currentTimeMillis() + 600000L);
        tx.executeWithoutResult(t -> service.analyze("writer", "e"));
        jobs.remove().run();
        Task running = start(latest());
        jdbc.update("UPDATE monitor_rule SET version=version+1");
        tx.executeWithoutResult(t -> store.finish(running, "COMPLETED", null, ANSWER));
        assertEquals("EXPIRED", latest().status());
        verifyNoInteractions(notifications);
    }

    @Test
    void malformedAdviceDoesNotBecomeAValidRecommendation() {
        Advice advice = queue();
        Task task = start(advice);
        tx.executeWithoutResult(t -> store.finish(task, "COMPLETED", null, "模型响应不是 JSON"));
        assertEquals("FAILED", latest().status());
        assertEquals("INVALID_ADVICE", latest().errorCode());
        assertNull(latest().summary());
        verify(notifications).monitor("r", "e", advice.id(), "ADVICE_FAILED");
        verifyNoMoreInteractions(notifications);
        assertNull(AdviceContent.parse("t", "CRITICAL", ANSWER));
        assertNull(AdviceContent.parse("t", "WARNING", ANSWER.replace("\"回补\"", "123")));
        assertNull(AdviceContent.parse("t", "WARNING", ANSWER + ANSWER));
    }

    @Test
    void restartAndRoleIsolationDoNotLeakOrReplay() {
        Advice advice = queue();
        service.afterSingletonsInstantiated();
        assertEquals("EXPIRED", latest().status());
        assertEquals("CANCELLED", store.get("writer", advice.taskId()).status());
        assertEquals(404, assertThrows(ApiException.class, () -> service.detail("designer", advice.id())).status());
        assertEquals(404, assertThrows(ApiException.class, () -> service.analyze("designer", "e")).status());
        var filter = new Filter("writer", "r", "e", "EXPIRED");
        assertEquals(1, service.list(filter, 1, 1).total());
        assertTrue(service.list(filter, 2, 1).items().isEmpty());
        assertThrows(ApiException.class, () -> service.list(ALL, 0, 1));
        assertThrows(ApiException.class, () -> service.list(new Filter(null, null, null, "UNKNOWN"), 1, 1));
        jdbc.update("UPDATE monitor_rule SET deleted_at=2");
        assertEquals(0, service.list(ALL, 1, 20).total());
        assertEquals(404, assertThrows(ApiException.class, () -> service.detail("writer", advice.id())).status());
        verifyNoInteractions(notifications);
    }
}
