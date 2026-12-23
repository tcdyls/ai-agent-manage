package com.agent.manage.monitor;

import com.agent.manage.advice.AdviceService;
import com.agent.manage.common.ApiErrors;
import com.agent.manage.common.ApiException;
import com.agent.manage.common.Events;
import com.agent.manage.monitor.MonitorEventService.Filter;
import com.agent.manage.monitor.MonitorEventService.Statistics;
import com.agent.manage.monitor.MonitorRuleService.Definition;
import com.agent.manage.monitor.MonitorSampleService.Receipt;
import com.agent.manage.monitor.MonitorSampleService.Sample;
import com.agent.manage.monitor.MonitorSampleService.Submission;
import com.agent.manage.notification.NotificationService;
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

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 隔离 SQLite 验证状态转换，使用可控时间戳和截止时间，不依赖等待或模型。 */
class MonitorRuleServiceTest {
    private static final Filter ALL = new Filter(null, null, null);
    private final Events sse = mock(Events.class);
    private final NotificationService notifications = mock(NotificationService.class);
    private final AdviceService advice = mock(AdviceService.class);
    private TransactionTemplate tx;
    private JdbcTemplate jdbc;
    private MonitorRuleService rules;
    private MonitorEventService events;
    private MonitorSampleService samples;
    private MonitorScheduler scheduler;
    private String ruleId;
    private long time;

    @BeforeEach
    void prepare(@TempDir Path directory) {
        var source = new DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("monitor.db")
            + "?foreign_keys=on&busy_timeout=5000");
        new ResourceDatabasePopulator(new ClassPathResource("db/schema.sql")).execute(source);
        jdbc = new JdbcTemplate(source);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        events = new MonitorEventService(jdbc, notifications, sse);
        rules = new MonitorRuleService(jdbc, events, advice);
        samples = new MonitorSampleService(jdbc, rules, events, advice);
        scheduler = new MonitorScheduler(jdbc, samples);
        var low = new Definition("检查", "HTTP", "角色", "资源", "%", "BELOW",
            30.0, 15.0, 40.0, 120, true, "模拟目标", false, null, true);
        ruleId = tx.execute(t -> rules.create("writer", low).rule().id());
        time = System.currentTimeMillis() - 10000L;
        jdbc.update("UPDATE monitor_rule SET updated_at=?,created_at=? WHERE id=?", time, time, ruleId);
    }

    /** 同一测试内所有样本按毫秒递增，模拟本机已采集但尚未上报的事件序列。 */
    private Receipt submit(int value) {
        return send(new Sample("id-" + ++time, value, time, Map.of("count", value)));
    }

    private Receipt send(Sample sample) {
        return tx.execute(t -> samples.accept("writer", ruleId, sample));
    }

    @Test
    void deduplicatesRisksAndPreservesSnapshotsAcrossRecovery() {
        assertEquals("WAITING_DATA", rules.get("writer", ruleId).rule().state());
        assertNull(rules.get("writer", ruleId).rule().value());
        assertEquals("NORMAL", submit(30).state());
        assertNull(submit(31).eventId());
        verifyNoInteractions(advice, notifications);
        Receipt warning = submit(29);
        assertEquals("WARNING", warning.state());
        assertNotNull(warning.eventId());
        verify(advice).create(warning.eventId());
        verify(notifications).monitor(ruleId, warning.eventId(), null, "MONITOR_WARNING");
        assertNull(submit(15).eventId());
        assertEquals("WARNING", submit(35).state());
        Receipt critical = submit(14);
        assertEquals(warning.cycleId(), critical.cycleId());
        assertEquals("CRITICAL", critical.state());
        assertNull(submit(10).eventId());
        assertEquals("CRITICAL", submit(35).state());
        assertEquals("NORMAL", submit(40).state());
        assertNull(rules.get("writer", ruleId).rule().currentEventId());
        Receipt again = submit(25);
        assertNotEquals(warning.cycleId(), again.cycleId());
        assertEquals(new Statistics(4, 2, 1, 1, 0), events.statistics(ALL));
        assertEquals(2, events.statistics(new Filter("writer", ruleId, "WARNING")).total());
        verify(advice, times(3)).create(anyString());
        verify(advice, times(2)).expire(ruleId);
        assertEquals(29, events.get("writer", warning.eventId()).context().get("count").intValue());
        assertEquals(25, rules.get("writer", ruleId).context().get("count").intValue());
        assertEquals(again.eventId(), events.list(ALL, 1, 1).items().getFirst().id());
        assertEquals(4, events.list(ALL, 5, 1).total());
        assertTrue(events.list(ALL, 5, 1).items().isEmpty());
        assertEquals(404, assertThrows(ApiException.class, () -> events.get("designer", warning.eventId())).status());
    }

    @Test
    void rejectsDuplicatesLateOrMalformedDataWithoutExtendingDeadline() {
        var first = new Sample("event-1", 60, ++time, null);
        send(first);
        Receipt latest = submit(57);
        Receipt duplicate = send(new Sample("event-1", 10, ++time, null));
        assertFalse(duplicate.accepted());
        assertTrue(duplicate.duplicate());
        assertEquals(latest.validUntil(), duplicate.validUntil());
        assertEquals(latest.receivedAt(), duplicate.receivedAt());
        assertEquals(latest.value(), duplicate.value());
        assertEquals("SAMPLE_OUT_OF_ORDER", assertThrows(ApiException.class,
            () -> send(new Sample("old", 10, time - 2, null))).code());
        assertEquals("SAMPLE_EXPIRED", assertThrows(ApiException.class,
            () -> send(new Sample("bad", 10, 1, null))).code());
        assertThrows(ApiException.class, () -> send(new Sample("future", 10, Long.MAX_VALUE, null)));
        assertThrows(ApiException.class, () -> send(new Sample("string", "10", time, null)));
        assertThrows(ApiException.class, () -> send(new Sample("inf", Double.POSITIVE_INFINITY, time, null)));
        assertThrows(ApiException.class, () -> send(new Sample("nested", 10, time, Map.of("bad", Map.of()))));
        assertEquals(0, events.statistics(ALL).total());
        verifyNoInteractions(advice, notifications);
    }

    @Test
    void interruptionAndRestartNeverReplayAnExistingCycle() {
        Receipt warning = submit(29);
        jdbc.update("UPDATE monitor_state SET valid_until=1 WHERE rule_id=?", ruleId);
        tx.executeWithoutResult(t -> scheduler.check());
        tx.executeWithoutResult(t -> scheduler.check());
        assertEquals("STALE", rules.get("writer", ruleId).rule().state());
        assertEquals(1, events.statistics(ALL).stale());
        verify(advice).expire(ruleId);
        Receipt resumed = submit(24);
        assertNull(resumed.eventId());
        assertEquals(warning.cycleId(), resumed.cycleId());
        scheduler.recover();
        assertEquals("WAITING_DATA", rules.get("writer", ruleId).rule().state());
        assertEquals(warning.eventId(), submit(20).currentEventId());
        verify(advice, times(1)).create(anyString());
        assertEquals("CRITICAL", submit(12).state());
        assertEquals(new Statistics(3, 1, 1, 0, 1), events.statistics(ALL));
    }

    @Test
    void updateInvalidatesPriorScopeAndAboveThresholdUsesInverseRules() {
        submit(25);
        var above = new Definition("温度", null, "机箱", "温度", null, "ABOVE", 70.0, 80.0,
            65.0, 120, null, null, null, null, null);
        var changed = tx.execute(t -> rules.update("writer", ruleId, above));
        assertEquals(2, changed.rule().version());
        assertEquals("WAITING_DATA", changed.rule().state());
        assertNull(changed.rule().value());
        assertFalse(changed.rule().autoAnalyze());
        verify(advice).expire(ruleId);
        jdbc.update("UPDATE monitor_rule SET updated_at=? WHERE id=?", time, ruleId);
        assertEquals("NORMAL", submit(70).state());
        assertEquals("WARNING", submit(71).state());
        assertEquals("CRITICAL", submit(81).state());
        assertEquals("NORMAL", submit(65).state());
        assertEquals(1, rules.list("writer", "ENABLED", "NORMAL", 1, 20).total());
        assertThrows(ApiException.class, () -> rules.list(null, "INVALID", null, 1, 20));
        assertThrows(ApiException.class, () -> events.list(new Filter(null, null, "INVALID"), 1, 20));
    }

    @Test
    void respectsLifecycleRoleIsolationAndDeadlineWithoutAnyData() {
        assertEquals(404, assertThrows(ApiException.class, () -> rules.get("designer", ruleId)).status());
        tx.executeWithoutResult(t -> rules.pauseAgent("writer"));
        assertEquals("MONITOR_INACTIVE", assertThrows(ApiException.class, () -> submit(10)).code());
        tx.executeWithoutResult(t -> rules.changeStatus("writer", ruleId, "ENABLED"));
        jdbc.update("UPDATE monitor_state SET valid_until=1 WHERE rule_id=?", ruleId);
        tx.executeWithoutResult(t -> scheduler.check());
        assertEquals("STALE", rules.get("writer", ruleId).rule().state());
        var lost = events.list(ALL, 1, 20).items().getFirst();
        assertNull(lost.observedAt());
        assertNull(lost.value());
        assertNull(lost.detectionMs());
        jdbc.update("UPDATE monitor_rule SET stop_at=1 WHERE id=?", ruleId);
        tx.executeWithoutResult(t -> scheduler.check());
        assertEquals("EXPIRED", rules.get("writer", ruleId).rule().status());
        assertEquals("MONITOR_EXPIRED", assertThrows(ApiException.class, () -> submit(10)).code());
        tx.executeWithoutResult(t -> rules.deleteAgent("writer"));
        assertThrows(ApiException.class, () -> rules.get("writer", ruleId));
        assertEquals(0, events.statistics(ALL).total());
        assertTrue(rules.list(null, null, null, 1, 20).items().isEmpty());
    }

    @Test
    void transactionRollbackDoesNotPublishEvents() {
        clearInvocations(sse);
        tx.executeWithoutResult(t -> {
            submit(25);
            t.setRollbackOnly();
        });
        verifyNoInteractions(sse);
        assertEquals(0, events.statistics(ALL).total());
        assertEquals("WAITING_DATA", rules.get("writer", ruleId).rule().state());
    }

    @Test
    void mixedBatchRollsBackBeforeRetryAndRetainsDeduplication() {
        clearInvocations(sse);
        var good = new Submission("writer", ruleId, new Sample("first", 25, ++time, null));
        var invalid = new Submission("designer", ruleId, new Sample("other", 10, ++time, null));
        assertThrows(ApiException.class, () ->
            tx.execute(t -> samples.acceptTogether(List.of(good, invalid))));
        verifyNoInteractions(sse);
        assertEquals(0, events.statistics(ALL).total());
        assertEquals("WAITING_DATA", rules.get("writer", ruleId).rule().state());

        var retry = tx.execute(t -> samples.acceptTogether(List.of(good, good)));
        assertTrue(retry.getFirst().accepted());
        assertTrue(retry.getLast().duplicate());
        assertEquals(retry.getFirst().validUntil(), retry.getLast().validUntil());
        assertEquals(1, events.statistics(ALL).total());
    }

    @Test
    void checksHttpOwnershipValidationAndPublicResponseShape() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(new MonitorRuleController(rules, samples, events))
            .setControllerAdvice(new ApiErrors()).build();
        submit(25);
        String url = "/api/monitor-rules/" + ruleId;
        mvc.perform(get(url)).andExpect(status().isBadRequest());
        mvc.perform(get(url).header("X-Agent-Id", "designer")).andExpect(status().isNotFound());
        mvc.perform(get(url).header("X-Agent-Id", "writer")).andExpect(status().isOk())
            .andExpect(jsonPath("$.state").value("WARNING")).andExpect(jsonPath("$.id").value(ruleId))
            .andExpect(jsonPath("$.context.count").value(25)).andExpect(jsonPath("$.recentIds").doesNotExist());
        mvc.perform(get("/api/monitor-rules")).andExpect(status().isOk())
            .andExpect(jsonPath("$.items[0].context").doesNotExist());
        mvc.perform(get("/api/monitor-events").param("pageSize", "0")).andExpect(status().isBadRequest());
        mvc.perform(get(url + "/events").header("X-Agent-Id", "writer"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1));
        mvc.perform(post(url + "/samples").header("X-Agent-Id", "writer").contentType(MediaType.APPLICATION_JSON)
            .content("{\"eventId\":\"\",\"value\":3,\"observedAt\":100}")).andExpect(status().isBadRequest());
    }
}
