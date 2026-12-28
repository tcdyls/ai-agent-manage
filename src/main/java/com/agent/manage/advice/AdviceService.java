package com.agent.manage.advice;

import com.agent.manage.common.ApiException;
import com.agent.manage.common.Events;
import com.agent.manage.common.SafeLog;
import com.agent.manage.conversation.ConversationService;
import com.agent.manage.notification.NotificationService;
import com.agent.manage.task.TaskService;
import com.agent.manage.task.TaskStore;
import com.agent.manage.model.ModelService.Selection;
import com.agent.manage.task.TaskStore.Task;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.TaskExecutor;
import org.springframework.jdbc.core.DataClassRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** 监控触发、任务排队和建议有效期互相独立。过期回执只留作任务历史，不能重新生成可用建议。 */
@Service
public class AdviceService implements SmartInitializingSingleton {
    private static final Logger LOG = LoggerFactory.getLogger(AdviceService.class);
    private static final Set<String> STATUSES =
        Set.of("PENDING", "GENERATING", "VALID", "EXPIRED", "FAILED", "SKIPPED");
    private static final String COLUMNS = """
        SELECT d.id,d.rule_id,d.event_id,r.agent_id,e.type AS risk_level,d.attempt,d.task_id,%s AS status,
               d.summary,d.recommendation,d.reason,d.alternative,d.error_code,
               d.created_at,d.started_at,d.finished_at,d.expired_at
        FROM monitor_advice d JOIN monitor_event e ON e.id=d.event_id JOIN monitor_rule r ON r.id=d.rule_id
        """;
    private static final String SELECT = COLUMNS.formatted("d.status");
    // 状态扫描每秒进行一次。即使尚未扫描到刚过期的记录，查询也不能把过时建议呈现为有效。
    private static final String DISPLAY_STATUS = """
        CASE WHEN d.status='VALID' AND (r.stop_at<=:now OR NOT EXISTS (
            SELECT 1 FROM monitor_state s WHERE s.rule_id=d.rule_id AND s.current_event_id=d.event_id
            AND s.state IN ('WARNING','CRITICAL') AND s.valid_until>:now
        )) THEN 'EXPIRED' ELSE d.status END
        """;
    private static final String READ = COLUMNS.formatted(DISPLAY_STATUS);
    private static final String VISIBLE = """
        WHERE r.deleted_at IS NULL AND r.agent_id IN (SELECT id FROM agent WHERE deleted_at IS NULL)
        """;
    private static final DataClassRowMapper<Advice> MAPPER = new DataClassRowMapper<>(Advice.class);
    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate sql;
    private final TransactionTemplate transactions;
    private final ObjectProvider<TaskService> tasks;
    private final ObjectProvider<TaskStore> store;
    private final ConversationService conversations;
    private final AdviceContent content;
    private final NotificationService notifications;
    private final Events events;
    private final TaskExecutor executor;

    public AdviceService(JdbcTemplate jdbc, TransactionTemplate transactions, ObjectProvider<TaskService> tasks,
                         ObjectProvider<TaskStore> store, ConversationService conversations, AdviceContent content,
                         NotificationService notifications, Events events,
                         @Qualifier("applicationTaskExecutor") TaskExecutor executor) {
        this.jdbc = jdbc;
        this.sql = new NamedParameterJdbcTemplate(jdbc);
        this.transactions = transactions;
        this.tasks = tasks;
        this.store = store;
        this.conversations = conversations;
        this.content = content;
        this.notifications = notifications;
        this.events = events;
        this.executor = executor;
    }

    public record Filter(String agentId, String ruleId, String eventId, String status) {
    }

    public record Page(List<Advice> items, int page, int pageSize, long total) {
    }

    public record Advice(String id, String ruleId, String eventId, String agentId, String riskLevel, Integer attempt,
                         String taskId, String status, String summary, String recommendation, String reason,
                         String alternative, String errorCode, Long createdAt, Long startedAt, Long finishedAt,
                         Long expiredAt) {
        /** 只报告实际分析时间，不包含等待授权或排队耗时。 */
        @JsonProperty("durationMs")
        public Long durationMs() {
            return startedAt == null || finishedAt == null ? null : Math.max(0, finishedAt - startedAt);
        }
    }

    private record Trigger(String ruleId, String agentId, boolean autoAnalyze, boolean active) {
    }

    /** 启动时旧数据不能证明现在仍需建议。取消待发请求，不自动补发历史事件。 */
    @Override
    public void afterSingletonsInstantiated() {
        transactions.executeWithoutResult(tx -> jdbc.query(SELECT
            + " WHERE d.status IN ('PENDING','GENERATING','VALID')", MAPPER).forEach(this::expire));
    }

    /** 核对事件身份及当前有效期。新周期即使回到相同等级也不是原来的触发事件。 */
    private Trigger trigger(String eventId) {
        long now = System.currentTimeMillis();
        return jdbc.query("""
            SELECT r.id,r.agent_id,r.auto_analyze,
                r.status='ENABLED' AND (r.stop_at IS NULL OR r.stop_at>?) AND r.version=e.rule_version
                AND r.agent_id IN (SELECT id FROM agent WHERE enabled=1)
                AND e.type IN ('WARNING','CRITICAL') AND s.state=e.type AND s.risk_level=e.type
                AND s.current_event_id=e.id AND s.cycle_id=e.cycle_id AND s.valid_until>? AS active
            FROM monitor_event e JOIN monitor_rule r ON r.id=e.rule_id
            JOIN monitor_state s ON s.rule_id=r.id
            WHERE e.id=? AND r.deleted_at IS NULL AND r.agent_id IN (SELECT id FROM agent WHERE deleted_at IS NULL)
            """, (rs, i) -> new Trigger(rs.getString(1), rs.getString(2), rs.getBoolean(3), rs.getBoolean(4)),
            now, now, eventId).stream().findFirst().orElse(null);
    }

    /** 第一次自动分析与监控事件在同一事务登记，关闭自动分析时也保留跳过的原因。 */
    @Transactional
    public void create(String eventId) {
        Trigger trigger = trigger(eventId);
        if (trigger != null && trigger.active()) {
            request(eventId, trigger, 1, trigger.autoAnalyze());
        }
    }

    /** 同一事件有在途或有效结果时复用。只有用户主动请求才允许为失败或跳过的分析创建新尝试。 */
    @Transactional
    public Advice analyze(String agent, String eventId) {
        Trigger trigger = trigger(eventId);
        if (trigger == null || !trigger.agentId().equals(agent)) {
            throw new ApiException(404, "MONITOR_EVENT_NOT_FOUND", "监控事件不存在或不属于当前角色");
        }
        if (!trigger.active()) {
            throw new ApiException(409, "MONITOR_EVENT_INACTIVE", "事件已失效或当前数据不支持分析");
        }
        var previous = jdbc.query(SELECT + " WHERE d.event_id=? ORDER BY d.attempt DESC LIMIT 1", MAPPER, eventId);
        int attempt = 1;
        if (!previous.isEmpty()) {
            Advice last = previous.getFirst();
            if ("PENDING".equals(last.status()) || "GENERATING".equals(last.status())
                || "VALID".equals(last.status())) {
                return last;
            }
            attempt = last.attempt() + 1;
        }
        return request(eventId, trigger, attempt, true);
    }

    /** 事务提交后才异步检查授权，避免授权续期或网络故障拖慢基础告警。 */
    private Advice request(String eventId, Trigger trigger, int attempt, boolean analyze) {
        String id = UUID.randomUUID().toString();
        long now = System.currentTimeMillis();
        int inserted = jdbc.update("""
            INSERT INTO monitor_advice(id,rule_id,event_id,attempt,status,error_code,created_at,finished_at)
            VALUES (?,?,?,?,?,?,?,?) ON CONFLICT(event_id,attempt) DO NOTHING
            """, id, trigger.ruleId(), eventId, attempt, analyze ? "PENDING" : "SKIPPED",
            analyze ? null : "AUTO_DISABLED", now, analyze ? null : now);
        Advice advice = jdbc.queryForObject(SELECT + " WHERE d.event_id=? AND d.attempt=?", MAPPER, eventId, attempt);
        if (inserted == 1) {
            changed(advice, advice.status());
            if (analyze) {
                afterCommit(() -> executor.execute(() -> dispatch(advice)));
            }
        }
        return advice;
    }

    /** 授权与调度在事务外，角色会话、排队任务和绑定关系则要么全部保存，要么全部撤销。 */
    private void dispatch(Advice advice) {
        try {
            TaskService service = tasks.getObject();
            long epoch = service.prepareDerived();
            Selection selected = service.derivedModel(advice.agentId());
            Task task = transactions.execute(tx -> enqueue(advice, selected));
            if (task != null) {
                service.dispatchDerived(task, epoch);
            }
        } catch (ApiException blocked) {
            SafeLog.error(LOG, "策略分析无法入队 adviceId=" + advice.id(), blocked);
            unavailable(advice, "SKIPPED", blocked.code());
        } catch (RuntimeException failure) {
            SafeLog.error(LOG, "策略分析调度异常 adviceId=" + advice.id(), failure);
            unavailable(advice, "FAILED", "INTERNAL_ERROR");
        }
    }

    /** 本次申请已被取消或过期时不生成会话，授权失败也不留下空任务。 */
    private Task enqueue(Advice advice, Selection selected) {
        if (!pending(advice)) {
            return null;
        }
        if (!active(advice)) {
            expire(advice);
            return null;
        }
        String agent = advice.agentId();
        String conversation = conversations.create(agent, "监控策略建议").id();
        Task task = store.getObject().enqueueDerived(agent, conversation, "请根据监控材料返回 JSON 策略建议，不执行操作。",
            "TEXT", null, "MONITOR", advice.id(), selected);
        if (jdbc.update("""
            UPDATE monitor_advice SET task_id=? WHERE id=? AND status='PENDING' AND task_id IS NULL
            """, task.id(), advice.id()) != 1) {
            throw new IllegalStateException("建议已失效，撤销排队");
        }
        changed(advice, "PENDING");
        return task;
    }

    /** 只处理任务创建前的失败，已入队的任务以实际任务回执为准。 */
    private void unavailable(Advice advice, String status, String code) {
        transactions.executeWithoutResult(tx -> {
            if (pending(advice)) {
                if (active(advice)) {
                    complete(advice, status, code, null);
                } else {
                    expire(advice);
                }
            }
        });
    }

    /** 校验尚未绑定任务，防止异步回调覆盖已入队的请求。 */
    private boolean pending(Advice advice) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT EXISTS (SELECT 1 FROM monitor_advice WHERE id=? AND status='PENDING' AND task_id IS NULL)
            """, Boolean.class, advice.id()));
    }

    /** 不以调用方缓存的状态代替最新的采集时间与规则版本。 */
    private boolean active(Advice advice) {
        Trigger current = trigger(advice.eventId());
        return current != null && current.active() && advice.agentId().equals(current.agentId());
    }

    /** 只把用户批准的监控目标交给匹配器。读数、事件和上下文均不能触发点名。 */
    @Transactional(readOnly = true)
    public String matchingGoal(Task task) {
        Advice advice = byTask(task.id());
        if (advice == null || !advice.agentId().equals(task.agentId())
            || !"PENDING".equals(advice.status()) || !active(advice)) {
            return null;
        }
        return jdbc.queryForList("""
            SELECT r.name||' '||r.target||' '||r.metric||' '||r.goal
            FROM monitor_event e JOIN monitor_rule r ON e.rule_id=r.id AND e.rule_version=r.version
            WHERE e.id=? AND r.agent_id=? AND r.deleted_at IS NULL
            """, String.class, advice.eventId(), task.agentId()).stream().findFirst().orElse(null);
    }

    /** 隔离分析会话，仅将本次分析所需的规则、最新读数和关键事件送入模型。 */
    @Transactional(readOnly = true)
    public String material(Task task) {
        Advice advice = byTask(task.id());
        if (advice == null || !advice.agentId().equals(task.agentId()) || !"PENDING".equals(advice.status())) {
            return "";
        }
        return content.material(task.agentId(), advice.eventId());
    }

    /** 在真正发给模型前再核对一次，用户暂停或排队期间恢复的任务均不可继续。 */
    @Transactional
    public boolean begin(Task task) {
        Advice advice = byTask(task.id());
        if (advice == null || !advice.agentId().equals(task.agentId()) || !"PENDING".equals(advice.status())) {
            return false;
        }
        if (!active(advice)) {
            expire(advice);
            return false;
        }
        if (jdbc.update("UPDATE monitor_advice SET status='GENERATING',started_at=? WHERE id=? AND status='PENDING'",
            System.currentTimeMillis(), advice.id()) != 1) {
            return false;
        }
        changed(advice, "GENERATING");
        return true;
    }

    /** 与任务终态同事务处理。迟到回复和重复回执均不得让已过期建议重新有效。 */
    @Transactional
    public void finish(String taskId, String status, String errorCode, String output) {
        Advice advice = byTask(taskId);
        if (advice == null) {
            return;
        }
        boolean expired = "EXPIRED".equals(advice.status());
        if (!expired && !"GENERATING".equals(advice.status()) && !"PENDING".equals(advice.status())) {
            return;
        }
        if (expired || "SERVICE_RESTART".equals(errorCode) || !active(advice)) {
            if (!expired) {
                expire(advice);
            }
            // 失效时间可能早于任务回执，分析耗时以实际回执为准，重复回执不得改写。
            jdbc.update("UPDATE monitor_advice SET finished_at=? WHERE id=? AND finished_at IS NULL",
                System.currentTimeMillis(), advice.id());
        } else if ("CANCELLED".equals(status) || "INTERRUPTED".equals(status)) {
            complete(advice, "SKIPPED", errorCode == null ? status : errorCode, null);
        } else if ("COMPLETED".equals(status) && "GENERATING".equals(advice.status())) {
            AdviceContent.Result result = AdviceContent.parse(taskId, advice.riskLevel(), output);
            if (result == null) {
                complete(advice, "FAILED", "INVALID_ADVICE", null);
            } else {
                complete(advice, "VALID", null, result);
            }
        } else {
            complete(advice, "FAILED", errorCode == null ? status : errorCode, null);
        }
    }

    /** 建议内容与业务通知一同落库。原始模型输出由任务结果保留，不放入通知。 */
    private void complete(Advice advice, String status, String code, AdviceContent.Result result) {
        if (jdbc.update("""
            UPDATE monitor_advice SET status=?,error_code=?,finished_at=?,summary=?,recommendation=?,
                reason=?,alternative=? WHERE id=? AND status IN ('PENDING','GENERATING')
            """, status, code, System.currentTimeMillis(), result == null ? null : result.summary(),
            result == null ? null : result.recommendation(), result == null ? null : result.reason(),
            result == null ? null : result.alternative(), advice.id()) != 1) {
            return;
        }
        if ("VALID".equals(status) || "FAILED".equals(status)) {
            notifications.monitor(advice.ruleId(), advice.eventId(), advice.id(),
                "VALID".equals(status) ? "ADVICE_READY" : "ADVICE_FAILED");
        }
        changed(advice, status);
    }

    /** 查询当前任务唯一关联的分析请求，包含不可见历史以便停止已失效任务。 */
    private Advice byTask(String taskId) {
        return jdbc.query(SELECT + " WHERE d.task_id=?", MAPPER, taskId).stream().findFirst().orElse(null);
    }

    /** 规则更新、级别变化、恢复和中断都关闭旧建议。保留历史与已生成正文。 */
    @Transactional
    public void expire(String ruleId) {
        jdbc.query(SELECT + " WHERE r.id=? AND d.status IN ('PENDING','GENERATING','VALID')", MAPPER, ruleId)
            .forEach(this::expire);
    }

    /** 先令分析失效再取消排队，避免取消任务的同步回调误发失败通知。 */
    private void expire(Advice advice) {
        if (jdbc.update("""
            UPDATE monitor_advice SET status='EXPIRED',expired_at=?
            WHERE id=? AND status IN ('PENDING','GENERATING','VALID')
            """, System.currentTimeMillis(), advice.id()) != 1) {
            return;
        }
        if ("PENDING".equals(advice.status()) && advice.taskId() != null) {
            TaskStore taskStore = store.getObject();
            Task task = taskStore.get(advice.agentId(), advice.taskId());
            if (taskStore.cancel(task)) {
                afterCommit(() -> executor.execute(() -> tasks.getObject().wakeQueue()));
            }
        }
        changed(advice, "EXPIRED");
    }

    /** 详细正文只按角色及建议 ID 从接口拉取，事件用于提示跨页刷新。 */
    private void changed(Advice advice, String status) {
        afterCommit(() -> {
            LOG.info("策略建议状态变更 adviceId={} ruleId={} status={}", advice.id(), advice.ruleId(), status);
            events.send("monitor.advice.updated", Map.of("adviceId", advice.id(), "ruleId", advice.ruleId(),
                "eventId", advice.eventId(), "agentId", advice.agentId(), "status", status));
        });
    }

    /** 事务回滚不发送事件，也不调度模型任务。 */
    private void afterCommit(Runnable action) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    action.run();
                } catch (RuntimeException failure) {
                    SafeLog.error(LOG, "策略建议提交后处理异常", failure);
                }
            }
        });
    }

    /** 仅返回未删除角色及未删除规则的建议，按创建时间倒序。 */
    @Transactional(readOnly = true)
    public Page list(Filter filter, int page, int pageSize) {
        if (page < 1 || pageSize < 1 || pageSize > 100
            || filter.status() != null && !STATUSES.contains(filter.status())) {
            throw new ApiException(400, "BAD_REQUEST", "请检查建议状态、页码和每页数量");
        }
        String where = VISIBLE;
        MapSqlParameterSource params = new MapSqlParameterSource("now", System.currentTimeMillis());
        if (StringUtils.hasText(filter.agentId())) {
            where += " AND r.agent_id=:agent";
            params.addValue("agent", filter.agentId());
        }
        if (StringUtils.hasText(filter.ruleId())) {
            where += " AND d.rule_id=:rule";
            params.addValue("rule", filter.ruleId());
        }
        if (StringUtils.hasText(filter.eventId())) {
            where += " AND d.event_id=:event";
            params.addValue("event", filter.eventId());
        }
        if (filter.status() != null) {
            where += " AND " + DISPLAY_STATUS + "=:status";
            params.addValue("status", filter.status());
        }
        long total = sql.queryForObject("SELECT COUNT(*) FROM monitor_advice d JOIN monitor_rule r ON r.id=d.rule_id "
            + where, params, Long.class);
        if (total == 0 || (long) (page - 1) * pageSize >= total) {
            return new Page(List.of(), page, pageSize, total);
        }
        params.addValue("limit", pageSize).addValue("offset", (long) (page - 1) * pageSize);
        List<Advice> rows = sql.query(READ + where
            + " ORDER BY d.created_at DESC,d.rowid DESC LIMIT :limit OFFSET :offset", params, MAPPER);
        return new Page(rows, page, pageSize, total);
    }

    /** 详情单独声明所属角色，已删除规则、跨角色和不存在返回同一错误。 */
    @Transactional(readOnly = true)
    public Advice detail(String agent, String id) {
        var params = new MapSqlParameterSource("now", System.currentTimeMillis())
            .addValue("agent", agent).addValue("id", id);
        return sql.query(READ + VISIBLE + " AND r.agent_id=:agent AND d.id=:id", params, MAPPER)
            .stream().findFirst()
            .orElseThrow(() -> new ApiException(404, "MONITOR_ADVICE_NOT_FOUND", "策略建议不存在或角色不匹配"));
    }
}
