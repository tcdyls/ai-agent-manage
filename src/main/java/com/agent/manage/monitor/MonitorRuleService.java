package com.agent.manage.monitor;

import com.agent.manage.advice.AdviceService;
import com.agent.manage.common.ApiException;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** 监控定义和运行状态分开持久化，调整定义或停止时同时撤销旧范围的建议。 */
@Service
public class MonitorRuleService {
    static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Set<String> STATUSES = Set.of("ENABLED", "PAUSED", "DISABLED", "EXPIRED");
    private static final Set<String> STATES = Set.of("WAITING_DATA", "NORMAL", "WARNING", "CRITICAL", "STALE");
    private static final String FROM = """
         FROM monitor_rule r JOIN monitor_state s ON s.rule_id=r.id JOIN agent a ON a.id=r.agent_id
         WHERE a.deleted_at IS NULL AND r.deleted_at IS NULL
        """;
    private static final String FILTER = """
         AND (? IS NULL OR r.agent_id=?) AND (? IS NULL OR r.status=?) AND (? IS NULL OR s.state=?)
        """;
    private static final String COLUMNS = """
        SELECT r.id,r.agent_id,r.name,r.target,r.metric,r.unit,r.direction,r.warning_threshold,r.critical_threshold,
               r.recovery_threshold,r.ttl_seconds,r.auto_analyze,r.desktop_enabled,r.stop_at,r.version,r.status,
               r.created_at,r.updated_at,s.state,s.cycle_id,s.current_event_id,s.sample_id,s.value,
               s.observed_at,s.received_at,s.valid_until
        """;
    private static final RowMapper<Rule> MAPPER = (rs, index) -> new Rule(
        rs.getString("id"), rs.getString("agent_id"), rs.getString("name"), "HTTP", rs.getString("target"),
        rs.getString("metric"), rs.getString("unit"), rs.getString("direction"), rs.getDouble("warning_threshold"),
        rs.getDouble("critical_threshold"), rs.getDouble("recovery_threshold"), rs.getInt("ttl_seconds"),
        rs.getBoolean("auto_analyze"), rs.getBoolean("desktop_enabled"), nullableTime(rs, "stop_at"),
        rs.getInt("version"), rs.getString("status"), rs.getLong("created_at"), rs.getLong("updated_at"),
        rs.getString("state"), rs.getString("cycle_id"), rs.getString("current_event_id"), rs.getString("sample_id"),
        rs.getObject("value") == null ? null : rs.getDouble("value"), nullableTime(rs, "observed_at"),
        nullableTime(rs, "received_at"), nullableTime(rs, "valid_until"));

    private final JdbcTemplate jdbc;
    private final MonitorEventService events;
    private final AdviceService advice;

    public MonitorRuleService(JdbcTemplate jdbc, MonitorEventService events, @Lazy AdviceService advice) {
        this.jdbc = jdbc;
        this.events = events;
        this.advice = advice;
    }

    /** 首版数据源仅支持 HTTP 上报。enabled 仅创建时生效，修改时通过独立动作改变运行状态。 */
    public record Definition(@NotBlank @Size(max = 64) String name, @Pattern(regexp = "HTTP") String source,
                             @NotBlank @Size(max = 128) String target, @NotBlank @Size(max = 64) String metric,
                             @Size(max = 32) String unit, @NotNull @Pattern(regexp = "BELOW|ABOVE") String direction,
                             @NotNull Double warningThreshold, @NotNull Double criticalThreshold,
                             @NotNull Double recoveryThreshold, @Min(1) @Max(86400) Integer ttlSeconds,
                             Boolean autoAnalyze, @Size(max = 2000) String goal, Boolean desktopEnabled,
                             Long stopAt, Boolean enabled) {
        int ttl() {
            return ttlSeconds == null ? 15 : ttlSeconds;
        }

        /** 分离预警和恢复阈值，防止在边界附近反复告警。 */
        void validate(long now) {
            if (!Double.isFinite(warningThreshold) || !Double.isFinite(criticalThreshold)
                || !Double.isFinite(recoveryThreshold)) {
                throw invalid("阈值须为有限数字");
            }
            boolean valid = "BELOW".equals(direction)
                ? criticalThreshold < warningThreshold && warningThreshold < recoveryThreshold
                : criticalThreshold > warningThreshold && warningThreshold > recoveryThreshold;
            if (!valid) {
                throw invalid("请按预警方向分别设置严重、预警和恢复阈值");
            }
            if (stopAt != null && stopAt <= now) {
                throw invalid("停止时间须晚于当前时间");
            }
        }
    }

    /** 列表公开最新数值，不返回上下文和分析目标。 */
    public record Rule(String id, String agentId, String name, String source, String target, String metric, String unit,
                       String direction, double warningThreshold, double criticalThreshold, double recoveryThreshold,
                       int ttlSeconds, boolean autoAnalyze, boolean desktopEnabled, Long stopAt, int version,
                       String status, long createdAt, long updatedAt, String state, String cycleId,
                       String currentEventId, String sampleId, Double value, Long observedAt, Long receivedAt,
                       Long validUntil) {
        boolean due(long now) {
            return stopAt != null && stopAt <= now;
        }
    }

    public record Detail(@JsonUnwrapped Rule rule, String goal, JsonNode context,
                         @JsonIgnore String riskLevel, @JsonIgnore String recentIds) {
    }

    public record Page<T>(List<T> items, int page, int pageSize, long total) {
    }

    /** 角色头和规则 ID 必须同时匹配。 */
    public Detail get(String agent, String id) {
        return jdbc.query(COLUMNS + ",r.goal,s.context,s.risk_level,s.recent_ids" + FROM
                + " AND r.agent_id=? AND r.id=?", (rs, index) -> new Detail(MAPPER.mapRow(rs, index),
                rs.getString("goal"), JSON.readTree(rs.getString("context")), rs.getString("risk_level"),
                rs.getString("recent_ids")), agent, id).stream().findFirst()
            .orElseThrow(() -> new ApiException(404, "MONITOR_RULE_NOT_FOUND", "监控规则不存在或不属于当前角色"));
    }

    /** 规则和总数来自同一数据库快照，筛选状态时区分运行状态和检测状态。 */
    @Transactional(readOnly = true)
    public Page<Rule> list(String agent, String status, String state, int page, int size) {
        long offset = offset(page, size);
        if ((status != null && !STATUSES.contains(status)) || (state != null && !STATES.contains(state))) {
            throw invalid("监控状态无效");
        }
        long count = jdbc.queryForObject("SELECT count(*)" + FROM + FILTER, Long.class, agent, agent,
            status, status, state, state);
        List<Rule> items = offset >= count ? List.of() : jdbc.query(COLUMNS + FROM + FILTER
                + " ORDER BY r.created_at DESC,r.rowid DESC LIMIT ? OFFSET ?", MAPPER, agent, agent,
            status, status, state, state, size, offset);
        return new Page<>(items, page, size, count);
    }

    /** 与现有任务中心一致，页码从 1 起，越界页保留 total。 */
    static long offset(int page, int size) {
        if (page < 1 || size < 1 || size > 100) {
            throw invalid("页码从 1 开始，每页可查询 1 到 100 条记录");
        }
        return (page - 1L) * size;
    }

    /** SQLite 的数值 getter 在空列上也可能返回 0，未采集时须保留 null。 */
    static Long nullableTime(ResultSet row, String column) throws SQLException {
        return row.getObject(column) == null ? null : row.getLong(column);
    }

    static ApiException invalid(String message) {
        return new ApiException(400, "BAD_REQUEST", message);
    }

    /** 新建规则和等待首个样本的状态行，默认启用检测但关闭自动分析。 */
    @Transactional
    public Detail create(String agent, Definition input) {
        long now = System.currentTimeMillis();
        requireEnabled(agent);
        input.validate(now);
        String id = UUID.randomUUID().toString();
        String status = Boolean.FALSE.equals(input.enabled()) ? "DISABLED" : "ENABLED";
        jdbc.update("""
            INSERT INTO monitor_rule(id,agent_id,name,target,metric,unit,direction,warning_threshold,critical_threshold,
                recovery_threshold,ttl_seconds,auto_analyze,goal,desktop_enabled,stop_at,version,status,created_at,updated_at)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,1,?,?,?)
            """, id, agent, input.name(), input.target(), input.metric(), text(input.unit()), input.direction(),
            input.warningThreshold(), input.criticalThreshold(), input.recoveryThreshold(), input.ttl(),
            Boolean.TRUE.equals(input.autoAnalyze()), text(input.goal()), Boolean.TRUE.equals(input.desktopEnabled()),
            input.stopAt(), status, now, now);
        jdbc.update("INSERT INTO monitor_state(rule_id,state,valid_until) VALUES (?,'WAITING_DATA',?)",
            id, "ENABLED".equals(status) ? now + input.ttl() * 1000L : null);
        return changed(agent, id, false);
    }

    /** 修改后等待新样本，禁止用之前对象的数值触发新定义。 */
    @Transactional
    public Detail update(String agent, String id, Definition input) {
        Rule old = get(agent, id).rule();
        long now = System.currentTimeMillis();
        input.validate(now);
        if (input.enabled() != null) {
            throw invalid("修改定义时不能更改启用状态，请调用启用或停用接口");
        }
        String status = old.due(now) || "EXPIRED".equals(old.status()) ? "DISABLED" : old.status();
        jdbc.update("""
            UPDATE monitor_rule SET name=?,target=?,metric=?,unit=?,direction=?,warning_threshold=?,
                critical_threshold=?,recovery_threshold=?,ttl_seconds=?,auto_analyze=?,goal=?,desktop_enabled=?,
                stop_at=?,status=?,version=version+1,updated_at=? WHERE id=?
            """, input.name(), input.target(), input.metric(), text(input.unit()), input.direction(),
            input.warningThreshold(), input.criticalThreshold(), input.recoveryThreshold(), input.ttl(),
            Boolean.TRUE.equals(input.autoAnalyze()), text(input.goal()), Boolean.TRUE.equals(input.desktopEnabled()),
            input.stopAt(), status, now, id);
        jdbc.update("""
            UPDATE monitor_state SET state='WAITING_DATA',risk_level=NULL,cycle_id=NULL,current_event_id=NULL,
                sample_id=NULL,value=NULL,context='{}',observed_at=NULL,received_at=NULL,valid_until=? WHERE rule_id=?
            """, "ENABLED".equals(status) ? now + input.ttl() * 1000L : null, id);
        advice.expire(id);
        return changed(agent, id, !"WAITING_DATA".equals(old.state()));
    }

    private static String text(String value) {
        return value == null ? "" : value;
    }

    /** 暂停的规则不能由修改资料或启用角色隐式恢复。 */
    @Transactional
    public Detail changeStatus(String agent, String id, String status) {
        Detail detail = get(agent, id);
        Rule rule = detail.rule();
        long now = System.currentTimeMillis();
        if (rule.due(now) && !"EXPIRED".equals(status)) {
            throw new ApiException(409, "MONITOR_EXPIRED", "监控规则已经到期，请先更新停止时间");
        }
        if (status.equals(rule.status())) {
            return detail;
        }
        if ("ENABLED".equals(status)) {
            requireEnabled(agent);
        } else if ("PAUSED".equals(status) && !"ENABLED".equals(rule.status())) {
            throw new ApiException(409, "MONITOR_INACTIVE", "只有运行中的规则可以暂停");
        }
        jdbc.update("UPDATE monitor_rule SET status=?,updated_at=? WHERE id=?", status, now, id);
        jdbc.update("""
            UPDATE monitor_state SET state='WAITING_DATA',risk_level=NULL,cycle_id=NULL,current_event_id=NULL,
                valid_until=? WHERE rule_id=?
            """, "ENABLED".equals(status) ? now + rule.ttlSeconds() * 1000L : null, id);
        advice.expire(id);
        return changed(agent, id, !"WAITING_DATA".equals(rule.state()));
    }

    /** 删除规则后，采集和历史查询都不再接受这个 ID。 */
    @Transactional
    public void delete(String agent, String id) {
        get(agent, id);
        remove(agent, id);
    }

    /** 角色停用与关联规则暂停在同一事务内执行。 */
    @Transactional
    public void pauseAgent(String agentId) {
        var ids = jdbc.queryForList("""
            SELECT id FROM monitor_rule WHERE agent_id=? AND status='ENABLED' AND deleted_at IS NULL
            """, String.class, agentId);
        for (String id : ids) {
            Rule rule = get(agentId, id).rule();
            changeStatus(agentId, id, rule.due(System.currentTimeMillis()) ? "EXPIRED" : "PAUSED");
        }
    }

    /** 角色删除可能已先写入 deleted_at，不能再走可见性过滤。 */
    @Transactional
    public void deleteAgent(String agentId) {
        var ids = jdbc.queryForList("SELECT id FROM monitor_rule WHERE agent_id=? AND deleted_at IS NULL",
            String.class, agentId);
        for (String id : ids) {
            remove(agentId, id);
        }
    }

    private void remove(String agent, String id) {
        long now = System.currentTimeMillis();
        jdbc.update("UPDATE monitor_rule SET deleted_at=?,updated_at=?,status='DISABLED' WHERE id=?", now, now, id);
        advice.expire(id);
        events.emit("monitor.rule.changed", Map.of("agentId", agent, "ruleId", id, "deleted", true));
    }

    /** 延迟到事务提交后提醒页面回查，避免广播采集正文和分析目标。 */
    private Detail changed(String agent, String id, boolean stateChanged) {
        Detail detail = get(agent, id);
        events.emit("monitor.rule.changed", Map.of("agentId", agent, "ruleId", id,
            "version", detail.rule().version(), "status", detail.rule().status()));
        if (stateChanged) {
            events.state(detail.rule(), "WAITING_DATA");
        }
        return detail;
    }

    private void requireEnabled(String agent) {
        boolean enabled = jdbc.query("SELECT enabled FROM agent WHERE id=? AND deleted_at IS NULL",
                (row, index) -> row.getBoolean(1), agent).stream().findFirst()
            .orElseThrow(() -> new ApiException(404, "AGENT_NOT_FOUND", "角色不存在"));
        if (!enabled) {
            throw new ApiException(409, "AGENT_DISABLED", "角色已停用");
        }
    }
}
