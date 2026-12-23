package com.agent.manage.monitor;

import com.agent.manage.common.ApiException;
import com.agent.manage.common.Events;
import com.agent.manage.monitor.MonitorRuleService.Page;
import com.agent.manage.monitor.MonitorRuleService.Rule;
import com.agent.manage.notification.NotificationService;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.agent.manage.monitor.MonitorRuleService.JSON;
import static com.agent.manage.monitor.MonitorRuleService.nullableTime;

/** 一次风险变化仅写一条事件和一条站内提醒，事件快照不随之后的正常采样变化。 */
@Service
public class MonitorEventService {
    private static final Logger LOG = LoggerFactory.getLogger(MonitorEventService.class);
    private static final Set<String> TYPES = Set.of("WARNING", "CRITICAL", "RECOVERED", "STALE");
    private static final String COLUMNS = """
        SELECT e.id,e.rule_id,e.rule_version,r.agent_id,e.cycle_id,e.type,e.sample_id,e.value,
               e.observed_at,e.received_at,e.created_at
        """;
    private static final String FROM = """
         FROM monitor_event e JOIN monitor_rule r ON r.id=e.rule_id JOIN agent a ON a.id=r.agent_id
         WHERE a.deleted_at IS NULL AND r.deleted_at IS NULL
        """;
    private static final String FILTER = """
         AND (? IS NULL OR r.agent_id=?) AND (? IS NULL OR e.rule_id=?) AND (? IS NULL OR e.type=?)
        """;
    private static final RowMapper<Event> MAPPER = (rs, index) -> {
        String type = rs.getString("type");
        Long received = nullableTime(rs, "received_at");
        long created = rs.getLong("created_at");
        // 断流由定时检测触发，没有新采样的接收时间，不能把整个 TTL 记作处理耗时。
        Long latency = received == null || "STALE".equals(type) ? null : Math.max(0L, created - received);
        return new Event(rs.getString("id"), rs.getString("rule_id"), rs.getInt("rule_version"),
            rs.getString("agent_id"), rs.getString("cycle_id"), type, rs.getString("sample_id"),
            rs.getObject("value") == null ? null : rs.getDouble("value"), nullableTime(rs, "observed_at"),
            received, created, latency);
    };

    private final JdbcTemplate jdbc;
    private final NotificationService notifications;
    private final Events events;

    public MonitorEventService(JdbcTemplate jdbc, NotificationService notifications, Events events) {
        this.jdbc = jdbc;
        this.notifications = notifications;
        this.events = events;
    }

    public record Filter(String agentId, String ruleId, String type) {
        void validate() {
            if (type != null && !TYPES.contains(type)) {
                throw MonitorRuleService.invalid("监控事件类型无效");
            }
        }
    }

    public record Event(String id, String ruleId, int ruleVersion, String agentId, String cycleId, String type,
                        String sampleId, Double value, Long observedAt, Long receivedAt, long createdAt,
                        Long detectionMs) {
    }

    public record Detail(@JsonUnwrapped Event event, JsonNode context) {
    }

    public record Statistics(long total, long warning, long critical, long recovered, long stale) {
    }

    /** 返回最近的关键事件，不在列表中附带采集上下文。 */
    @Transactional(readOnly = true)
    public Page<Event> list(Filter filter, int page, int size) {
        filter.validate();
        long offset = MonitorRuleService.offset(page, size);
        long count = jdbc.queryForObject("SELECT count(*)" + FROM + FILTER, Long.class, filter.agentId(),
            filter.agentId(), filter.ruleId(), filter.ruleId(), filter.type(), filter.type());
        List<Event> items = offset >= count ? List.of() : jdbc.query(COLUMNS + FROM + FILTER
                + " ORDER BY e.created_at DESC,e.rowid DESC LIMIT ? OFFSET ?", MAPPER,
            filter.agentId(), filter.agentId(), filter.ruleId(), filter.ruleId(), filter.type(), filter.type(),
            size, offset);
        return new Page<>(items, page, size, count);
    }

    /** 使用与列表相同的筛选条件统计事件数。 */
    public Statistics statistics(Filter filter) {
        filter.validate();
        return jdbc.queryForObject("""
            SELECT count(*),count(*) FILTER (WHERE e.type='WARNING'),count(*) FILTER (WHERE e.type='CRITICAL'),
                   count(*) FILTER (WHERE e.type='RECOVERED'),count(*) FILTER (WHERE e.type='STALE')
            """ + FROM + FILTER, (row, index) -> new Statistics(row.getLong(1), row.getLong(2),
                row.getLong(3), row.getLong(4), row.getLong(5)), filter.agentId(), filter.agentId(),
            filter.ruleId(), filter.ruleId(), filter.type(), filter.type());
    }

    /** 事件正文需要当前角色拥有对应规则。 */
    public Detail get(String agent, String id) {
        return jdbc.query(COLUMNS + ",e.context" + FROM + " AND r.agent_id=? AND e.id=?",
                (row, index) -> new Detail(MAPPER.mapRow(row, index), JSON.readTree(row.getString("context"))),
                agent, id).stream().findFirst()
            .orElseThrow(() -> new ApiException(404, "MONITOR_EVENT_NOT_FOUND", "事件不存在或不属于当前角色"));
    }

    /** 接收时间和事件生成时间用于计算本地检测耗时，模型分析另行计时。 */
    String record(Rule rule, String cycle, String type, String sampleId, Double value,
                  String context, Long observed, Long received) {
        String id = UUID.randomUUID().toString();
        jdbc.update("""
            INSERT INTO monitor_event(id,rule_id,rule_version,cycle_id,type,sample_id,value,context,
                observed_at,received_at,created_at) VALUES (?,?,?,?,?,?,?,?,?,?,?)
            """, id, rule.id(), rule.version(), cycle, type, sampleId, value, context,
            observed, received, System.currentTimeMillis());
        notifications.monitor(rule.id(), id, null, "MONITOR_" + type);
        emit("monitor.event.created", Map.of("ruleId", rule.id(), "agentId", rule.agentId(), "eventId", id,
            "type", type));
        return id;
    }

    /** 只广播状态转换，正常高频样本通过规则详情按需读取。 */
    void state(Rule rule, String next) {
        emit("monitor.state.changed", Map.of("agentId", rule.agentId(), "ruleId", rule.id(), "state", next));
    }

    /** 事务回滚时不投递，日志和全局事件流均排除原始任务目标和采集内容。 */
    void emit(String name, Map<String, Object> payload) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                LOG.info("监控状态已变更 event={} metadata={}", name, payload);
                events.send(name, payload);
            }
        });
    }
}
