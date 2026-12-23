package com.agent.manage.monitor;

import com.agent.manage.advice.AdviceService;
import com.agent.manage.common.ApiException;
import com.agent.manage.monitor.MonitorRuleService.Detail;
import com.agent.manage.monitor.MonitorRuleService.Rule;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static com.agent.manage.monitor.MonitorRuleService.JSON;
import static com.agent.manage.monitor.MonitorRuleService.invalid;

/** 本地数值判断独立于模型授权。一次采样只更新最新读数，发生关键变化时才保留事件。 */
@Service
public class MonitorSampleService {
    private static final int DEDUP_WINDOW = 128;
    private static final int MAX_CONTEXT_LENGTH = 4096;
    private final JdbcTemplate jdbc;
    private final MonitorRuleService rules;
    private final MonitorEventService events;
    private final AdviceService advice;

    public MonitorSampleService(JdbcTemplate jdbc, MonitorRuleService rules,
                                MonitorEventService events, @Lazy AdviceService advice) {
        this.jdbc = jdbc;
        this.rules = rules;
        this.events = events;
        this.advice = advice;
    }

    /** 使用原始 JSON 类型校验采集值，避免空串或字符串数字被自动转换。 */
    public record Sample(@NotBlank @Size(max = 128) String eventId, @NotNull Object value,
                         @NotNull Object observedAt, @Size(max = 32) Map<String, Object> context) {
        double reading() {
            if (value instanceof Number number && Double.isFinite(number.doubleValue())) {
                return number.doubleValue();
            }
            throw invalid("采样值必须是有限数字");
        }

        long timestamp() {
            if ((observedAt instanceof Long || observedAt instanceof Integer)
                && ((Number) observedAt).longValue() > 0) {
                return ((Number) observedAt).longValue();
            }
            throw invalid("采集时间须为正整数毫秒时间戳");
        }

        /** 仅传递平铺的采集指标，禁止嵌套对象或无限制正文进入模型。 */
        String contextJson() {
            if (context == null) {
                return "{}";
            }
            for (var entry : context.entrySet()) {
                String key = entry.getKey();
                Object field = entry.getValue();
                boolean scalar = field instanceof Boolean
                    || (field instanceof Number number && Double.isFinite(number.doubleValue()))
                    || (field instanceof String text && text.length() <= 256);
                if (key.isBlank() || key.length() > 64 || !scalar) {
                    throw invalid("采集上下文仅允许短文本、有限数字或布尔值");
                }
            }
            String result = JSON.writeValueAsString(context);
            if (result.length() > MAX_CONTEXT_LENGTH) {
                throw invalid("采集上下文过长");
            }
            return result;
        }
    }

    /** eventId 代表本次新生成的平台事件，currentEventId 是当前异常对应的事件。 */
    public record Receipt(boolean accepted, boolean duplicate, String ruleId, String state, Double value,
                          String cycleId, String currentEventId, String eventId, Long observedAt,
                          Long receivedAt, Long validUntil) {
    }

    public record Submission(String agent, String ruleId, Sample sample) {
    }

    /** 同时到达的上报共用一次 SQLite 持久化。任一校验异常回滚整批，提交前不发送事件。 */
    @Transactional
    public List<Receipt> acceptTogether(List<Submission> batch) {
        return batch.stream().map(item -> accept(item.agent(), item.ruleId(), item.sample())).toList();
    }

    /** 单机连接池串行化状态比较与更新，事务提交后才启动模型分析。 */
    @Transactional
    public Receipt accept(String agent, String id, Sample sample) {
        long now = System.currentTimeMillis();
        Detail detail = rules.get(agent, id);
        Rule rule = detail.rule();
        if (rule.due(now)) {
            throw new ApiException(409, "MONITOR_EXPIRED", "监控规则已到期");
        }
        if (!"ENABLED".equals(rule.status())) {
            throw new ApiException(409, "MONITOR_INACTIVE", "该监控规则未启用");
        }
        double value = sample.reading();
        long observed = sample.timestamp();
        String context = sample.contextJson();
        List<String> recent = new ArrayList<>(Arrays.asList(JSON.readValue(detail.recentIds(), String[].class)));
        if (recent.contains(sample.eventId())) {
            return new Receipt(false, true, id, rule.state(), rule.value(), rule.cycleId(), rule.currentEventId(),
                null, rule.observedAt(), rule.receivedAt(), rule.validUntil());
        }
        long deadline = observed + rule.ttlSeconds() * 1000L;
        if (observed > now) {
            throw invalid("采集时间不能晚于当前时间");
        }
        if (deadline <= now) {
            throw new ApiException(409, "SAMPLE_EXPIRED", "上报数据已经过期");
        }
        if ((rule.observedAt() != null && observed <= rule.observedAt()) || observed < rule.updatedAt()) {
            throw new ApiException(409, "SAMPLE_OUT_OF_ORDER", "采集时间须晚于上一条数据且不能早于当前规则");
        }
        // 即使定时检查还未轮到该规则，刚恢复的采样也不能让已经过期的建议重新生效。
        if (staleDue(rule, now)) {
            stale(detail);
            detail = rules.get(agent, id);
        }
        if (recent.size() >= DEDUP_WINDOW) {
            recent.removeFirst();
        }
        recent.add(sample.eventId());
        return save(detail, sample.eventId(), context, JSON.writeValueAsString(recent), value, observed, now, deadline);
    }

    /** 同级别不提醒，只有风险升级、首次异常、达到恢复阈值时才变更周期或通知。 */
    private Receipt save(Detail detail, String sampleId, String context, String recent, double value,
                         long observed, long received, long deadline) {
        Rule rule = detail.rule();
        String risk = risk(rule, detail.riskLevel(), value);
        String next = risk == null ? "NORMAL" : risk;
        String cycle = rule.cycleId();
        String current = rule.currentEventId();
        String eventId = null;
        if (!Objects.equals(risk, detail.riskLevel())) {
            if (cycle == null) {
                cycle = UUID.randomUUID().toString();
            } else {
                advice.expire(rule.id());
            }
            String type = risk == null ? "RECOVERED" : risk;
            eventId = events.record(rule, cycle, type, sampleId, value, context, observed, received);
            current = risk == null ? null : eventId;
            if (risk == null) {
                cycle = null;
            }
        }
        jdbc.update("""
            UPDATE monitor_state SET state=?,risk_level=?,cycle_id=?,current_event_id=?,sample_id=?,value=?,
                context=?,observed_at=?,received_at=?,valid_until=?,recent_ids=? WHERE rule_id=?
            """, next, risk, cycle, current, sampleId, value, context, observed, received, deadline, recent, rule.id());
        if (!next.equals(rule.state())) {
            events.state(rule, next);
        }
        if (eventId != null && risk != null) {
            advice.create(eventId);
        }
        return new Receipt(true, false, rule.id(), next, value, cycle, current, eventId,
            observed, received, deadline);
    }

    /** 普通/严重阈值采用严格越界，恢复达到边界即可。同周期保留已触发的最高等级。 */
    private static String risk(Rule rule, String previous, double value) {
        boolean below = "BELOW".equals(rule.direction());
        if (below ? value >= rule.recoveryThreshold() : value <= rule.recoveryThreshold()) {
            return null;
        }
        if (below ? value < rule.criticalThreshold() : value > rule.criticalThreshold()) {
            return "CRITICAL";
        }
        if (previous != null) {
            return previous;
        }
        if (below ? value < rule.warningThreshold() : value > rule.warningThreshold()) {
            return "WARNING";
        }
        return null;
    }

    /** 每条到期规则独立事务，拿到连接后再核对最新定义及读数。 */
    @Transactional
    public void checkDeadline(String agent, String id) {
        Detail detail = rules.get(agent, id);
        Rule rule = detail.rule();
        long now = System.currentTimeMillis();
        if (rule.due(now) && !"EXPIRED".equals(rule.status())) {
            rules.changeStatus(agent, id, "EXPIRED");
        } else if (staleDue(rule, now)) {
            stale(detail);
        }
    }

    private static boolean staleDue(Rule rule, long now) {
        return "ENABLED".equals(rule.status()) && !"STALE".equals(rule.state())
            && rule.validUntil() != null && rule.validUntil() <= now;
    }

    /** 中断时仅改变数据状态。保留原异常周期，恢复时同级读数不会再次产生相同预警。 */
    private void stale(Detail detail) {
        Rule rule = detail.rule();
        jdbc.update("UPDATE monitor_state SET state='STALE' WHERE rule_id=?", rule.id());
        advice.expire(rule.id());
        events.record(rule, rule.cycleId(), "STALE", rule.sampleId(), rule.value(),
            detail.context().toString(), rule.observedAt(), rule.receivedAt());
        events.state(rule, "STALE");
    }
}
