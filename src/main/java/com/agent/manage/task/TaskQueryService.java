package com.agent.manage.task;

import com.agent.manage.approval.ApprovalService;
import com.agent.manage.common.ApiException;
import com.agent.manage.task.TaskStore.Task;
import org.springframework.jdbc.core.DataClassRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

/** 从本地持久化数据读取任务摘要、状态计数与结果。停用和归档不影响历史可见性。 */
@Service
public class TaskQueryService {
    private static final Set<String> STATUSES = Set.of("QUEUED", "RUNNING", "INTERRUPTING", "COMPLETED",
        "FAILED", "INTERRUPTED", "CANCELLED", "PENDING_REVIEW", "WAITING_APPROVAL", "SAVING");
    private static final String FROM = """
         FROM task t JOIN agent a ON a.id = t.agent_id
        """;
    private static final String CONVERSATION = """
         JOIN conversation c ON c.id = t.conversation_id AND c.agent_id = t.agent_id
        """;
    // 排位按该角色的完整队列计算，不能因筛选、跨会话或者翻页而改变。
    private static final String PAGE_SQL = """
        WITH queued AS (
            SELECT id, row_number() OVER (PARTITION BY agent_id ORDER BY created_at, rowid) AS position
            FROM task WHERE status = 'QUEUED'
        ), blocked AS (
            SELECT agent_id, MAX(status) AS blocked_by FROM task
            WHERE status IN ('WAITING_APPROVAL','SAVING') GROUP BY agent_id
        )
        SELECT t.id AS task_id, t.agent_id, a.name AS agent_name, t.conversation_id, c.title AS conversation_title,
               substr(t.goal,1,120) AS goal, t.status, t.progress, t.restart_paused, q.position, t.error_code,
               t.created_at, t.started_at, t.finished_at, t.model_finished_at, t.delivery_type, t.file_name, b.blocked_by,
               t.source_type, t.source_id, t.project_id, t.project_name, t.model, t.reasoning_effort,
               t.model_source, t.reasoning_effort_source
        """ + FROM + CONVERSATION + " LEFT JOIN queued q ON q.id = t.id LEFT JOIN blocked b ON b.agent_id = t.agent_id ";
    private static final String STATS_SQL = """
        SELECT count(*) AS total,
               count(*) FILTER (WHERE t.status = 'QUEUED') AS queued,
               count(*) FILTER (WHERE t.status = 'RUNNING') AS running,
               count(*) FILTER (WHERE t.status = 'INTERRUPTING') AS interrupting,
               count(*) FILTER (WHERE t.status = 'COMPLETED') AS completed,
               count(*) FILTER (WHERE t.status = 'FAILED') AS failed,
               count(*) FILTER (WHERE t.status = 'INTERRUPTED') AS interrupted,
               count(*) FILTER (WHERE t.status = 'CANCELLED') AS cancelled,
               count(*) FILTER (WHERE t.status = 'PENDING_REVIEW') AS pending_review,
               count(*) FILTER (WHERE t.status = 'WAITING_APPROVAL') AS waiting_approval,
               count(*) FILTER (WHERE t.status = 'SAVING') AS saving
        """ + FROM;
    private final NamedParameterJdbcTemplate sql;
    private final TaskStore store;
    private final QueueState queue;
    private final TransactionTemplate transactions;
    private final ApprovalService approvals;

    public TaskQueryService(JdbcTemplate jdbc, TaskStore store, QueueState queue, TransactionTemplate transactions,
                            ApprovalService approvals) {
        this.approvals = approvals;
        this.sql = new NamedParameterJdbcTemplate(jdbc);
        this.store = store;
        this.queue = queue;
        this.transactions = transactions;
    }

    /** 时间按任务创建时刻过滤，区间起含末不含，单位毫秒。 */
    public record Filter(String agentId, String conversationId, List<String> status, String keyword,
                         Long startTime, Long endTime) {
    }

    public record Page(List<Item> items, int page, int pageSize, long total) {
    }

    public record Item(String taskId, String agentId, String agentName, String conversationId, String conversationTitle,
                       String goal, String status, String progress, String queueReason, Integer agentQueuePosition,
                       String errorCode, Long createdAt, Long queuedAt, Long startedAt, Long finishedAt,
                       Long durationMs, Long waitingDurationMs, String deliveryType, String fileName, Long modelFinishedAt,
                       String sourceType, String sourceId, String projectId, String projectName, String model,
                       String reasoningEffort, String modelSource, String reasoningEffortSource) {
    }

    public record Statistics(long total, long queued, long running, long interrupting, long completed, long failed,
                             long interrupted, long cancelled, long pendingReview, long waitingApproval, long saving) {
    }

    public record Result(Task task, String agentName, String conversationTitle, List<String> additionalInputs,
                         String output, Long durationMs, String approvalId, String artifactId,
                         List<ApprovalService.Operation> operations) {
    }

    /** 数据库内取同一快照，释放连接后再读取调度器的内存状态，避免与授权更新交叉持锁。 */
    public Page list(Filter filter, int page, int pageSize) {
        if (page < 1 || pageSize < 1 || pageSize > 100) {
            throw new ApiException(400, "BAD_REQUEST", "页码从 1 开始，每页可查询 1 到 100 条任务");
        }
        MapSqlParameterSource params = new MapSqlParameterSource();
        String where = where(filter, params);
        long offset = (long) (page - 1) * pageSize;
        Snapshot snapshot = transactions.execute(tx -> {
            long total = sql.queryForObject("SELECT count(*)" + FROM + where, params, Long.class);
            if (offset >= total) {
                return new Snapshot(total, List.of());
            }
            params.addValue("pageSize", pageSize).addValue("offset", offset);
            List<Row> rows = sql.query(PAGE_SQL + where
                + " ORDER BY t.created_at DESC, t.rowid DESC LIMIT :pageSize OFFSET :offset",
                params, new DataClassRowMapper<>(Row.class));
            return new Snapshot(total, rows);
        });
        long now = System.currentTimeMillis();
        List<Item> items = snapshot.rows().stream().map(row -> {
            String reason = row.position() == null ? null
                : queue.reason(row.agentId(), row.restartPaused(), row.position(), row.blockedBy(), row.model());
            // 排队期间被取消的任务没有开始时间，等待时长截止到取消时刻。
            Long waitEnd = row.startedAt() == null ? row.finishedAt() : row.startedAt();
            return new Item(row.taskId(), row.agentId(), row.agentName(), row.conversationId(), row.conversationTitle(),
                row.goal(), row.status(), row.progress(), reason, row.position(), row.errorCode(), row.createdAt(),
                row.createdAt(), row.startedAt(), row.finishedAt(), duration(row.startedAt(),
                    row.modelFinishedAt() == null ? row.finishedAt() : row.modelFinishedAt(), now),
                duration(row.createdAt(), waitEnd, now), row.deliveryType(), row.fileName(), row.modelFinishedAt(),
                row.sourceType(), row.sourceId(), row.projectId(), row.projectName(), row.model(),
                row.reasoningEffort(), row.modelSource(), row.reasoningEffortSource());
        }).toList();
        return new Page(items, page, pageSize, snapshot.total());
    }

    private record Snapshot(long total, List<Row> rows) {
    }

    private record Row(String taskId, String agentId, String agentName, String conversationId, String conversationTitle,
                       String goal, String status, String progress, boolean restartPaused, Integer position,
                       String errorCode, Long createdAt, Long startedAt, Long finishedAt, Long modelFinishedAt,
                       String deliveryType, String fileName, String blockedBy, String sourceType, String sourceId, String projectId, String projectName, String model,
                       String reasoningEffort, String modelSource, String reasoningEffortSource) {
    }

    /** 一次聚合得到所有状态数，无匹配时各状态计数均为 0。 */
    public Statistics statistics(Filter filter) {
        MapSqlParameterSource params = new MapSqlParameterSource();
        return sql.queryForObject(STATS_SQL + where(filter, params), params, new DataClassRowMapper<>(Statistics.class));
    }

    /** 固定列与运算符，所有用户输入均按值绑定。instr 按原文匹配目标，百分号和下划线没有通配含义。 */
    private String where(Filter filter, MapSqlParameterSource params) {
        StringBuilder clauses = new StringBuilder(" WHERE a.deleted_at IS NULL");
        if (StringUtils.hasText(filter.agentId())) {
            clauses.append(" AND t.agent_id = :agent");
            params.addValue("agent", filter.agentId());
        }
        if (StringUtils.hasText(filter.conversationId())) {
            clauses.append(" AND t.conversation_id = :conversation");
            params.addValue("conversation", filter.conversationId());
        }
        if (filter.status() != null) {
            List<String> states = filter.status().stream().flatMap(value -> Arrays.stream(value.split(",", -1)))
                .map(String::strip).distinct().toList();
            if (states.isEmpty() || !STATUSES.containsAll(states)) {
                throw new ApiException(400, "BAD_REQUEST", "任务状态无效");
            }
            clauses.append(" AND t.status IN (:states)");
            params.addValue("states", states);
        }
        if (StringUtils.hasText(filter.keyword())) {
            clauses.append(" AND instr(t.goal, :keyword) > 0");
            params.addValue("keyword", filter.keyword());
        }
        if (filter.startTime() != null && filter.endTime() != null && filter.startTime() >= filter.endTime()) {
            throw new ApiException(400, "BAD_REQUEST", "开始时间必须早于结束时间");
        }
        if (filter.startTime() != null) {
            clauses.append(" AND t.created_at >= :start");
            params.addValue("start", filter.startTime());
        }
        if (filter.endTime() != null) {
            clauses.append(" AND t.created_at < :end");
            params.addValue("end", filter.endTime());
        }
        return clauses.toString();
    }

    /** 结果只读本任务的已保存消息，首条用户输入已包含在 task.goal 中，不计入追加列表。 */
    @Transactional(readOnly = true)
    public Result result(String agentId, String id) {
        MapSqlParameterSource params = new MapSqlParameterSource("agent", agentId).addValue("id", id);
        List<Names> owners = sql.query("SELECT a.name, c.title" + FROM + CONVERSATION
            + " WHERE t.id = :id AND a.id = :agent AND a.deleted_at IS NULL", params,
            (rs, index) -> new Names(rs.getString("name"), rs.getString("title")));
        if (owners.isEmpty()) {
            throw new ApiException(404, "TASK_NOT_FOUND", "任务不存在或不属于当前角色");
        }
        TaskStore.Snapshot snapshot = store.detail(agentId, id);
        Task task = snapshot.task();
        List<String> inputs = new ArrayList<>();
        StringBuilder output = new StringBuilder();
        params.addValue("conversation", task.conversationId());
        sql.query("""
            SELECT role, content FROM message WHERE task_id = :id AND conversation_id = :conversation ORDER BY id
            """, params, rs -> {
                if ("USER".equals(rs.getString("role"))) {
                    inputs.add(rs.getString("content"));
                } else {
                    output.append(rs.getString("content"));
                }
            });
        if (!inputs.isEmpty() && task.goal().equals(inputs.getFirst())) {
            inputs.removeFirst();
        }
        Names owner = owners.getFirst();
        return new Result(task, owner.name(), owner.title(), inputs, output.toString(),
            duration(task.startedAt(), task.modelFinishedAt() == null ? task.finishedAt() : task.modelFinishedAt(),
                System.currentTimeMillis()), snapshot.approvalId(), snapshot.artifactId(),
            snapshot.approvalId() == null ? List.of() : approvals.history(agentId, id));
    }

    private record Names(String name, String title) {
    }

    /** 未开始时没有执行耗时，已开始任务不计算排队时间。 */
    static Long duration(Long start, Long finish, long now) {
        return start == null ? null : Math.max(0L, (finish == null ? now : finish) - start);
    }
}
