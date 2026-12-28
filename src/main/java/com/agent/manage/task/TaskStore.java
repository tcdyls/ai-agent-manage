package com.agent.manage.task;

import com.agent.manage.approval.ApprovalService;
import com.agent.manage.advice.AdviceService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import com.agent.manage.common.ApiException;
import com.agent.manage.notification.NotificationService;
import org.springframework.jdbc.core.DataClassRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import com.agent.manage.model.ModelService.Selection;
import com.agent.manage.project.ProjectOperation;
import com.agent.manage.skill.SkillResolver;
import com.agent.manage.skill.TaskSkills;
import java.util.Map;
import java.util.Set;
import java.util.List;
import java.util.UUID;

/** SQLite 是任务及消息的权威状态。每次状态变更均核对角色和上一个状态，避免迟到事件覆盖终态。 */
@Repository
public class TaskStore {
    public record Task(String id, String agentId, String conversationId, String status, String turnId,
                       String goal, String progress, String errorCode, Long createdAt, Long startedAt, Long finishedAt,
                       Boolean restartPaused, Long reviewedAt, String reviewResult,
                       String deliveryType, String fileName, Long modelFinishedAt, String sourceType, String sourceId,
                       String projectId, String projectName, String model, String reasoningEffort, String modelSource,
                       String reasoningEffortSource) {
    }

    private static final DataClassRowMapper<Task> MAPPER = new DataClassRowMapper<>(Task.class);
    private static final String SELECT = """
        SELECT id, agent_id, conversation_id, status, turn_id, goal, progress, error_code,
               created_at, started_at, finished_at, restart_paused, reviewed_at, review_result,
               delivery_type, file_name, model_finished_at, source_type, source_id, project_id, project_name,
               model, reasoning_effort, model_source, reasoning_effort_source
        FROM task WHERE agent_id IN (SELECT id FROM agent WHERE deleted_at IS NULL)
        """;
    private final JdbcTemplate jdbc;
    private final ApprovalService approvals;
    private final NotificationService notifications;
    private AdviceService advice;
    private TaskSkills skills;

    @Autowired
    void bindSkills(TaskSkills skills) {
        this.skills = skills;
    }

    /** 建议调度也要写入任务，延迟到实际处理监控任务才解析依赖。 */
    @Autowired
    void bindAdvice(@Lazy AdviceService advice) {
        this.advice = advice;
    }

    public TaskStore(JdbcTemplate jdbc, ApprovalService approvals, NotificationService notifications) {
        this.approvals = approvals;
        this.notifications = notifications;
        this.jdbc = jdbc;
    }

    /** 已领取的轮次需人工核对，未领取的任务保留队列顺序，逐条确认后才能调度。 */
    @Transactional
    public int recover() {
        if (skills != null) {
            skills.recover();
        }
        jdbc.update("UPDATE task SET restart_paused=1 WHERE status='QUEUED' AND restart_paused=0");
        List<String> affected = jdbc.queryForList("""
            UPDATE task SET status='PENDING_REVIEW', error_code='SERVICE_RESTART', finished_at=?
            WHERE status IN ('RUNNING','INTERRUPTING') RETURNING id
            """, String.class, System.currentTimeMillis());
        affected.forEach(id -> finishLinked(id, "PENDING_REVIEW", "SERVICE_RESTART"));
        return affected.size();
    }

    /** 主动退出会取消排队项，包括重启暂停的队列，保留未执行的本地审批。 */
    @Transactional
    public void cancelQueued() {
        List<String> affected = jdbc.queryForList("""
            UPDATE task SET status='CANCELLED',restart_paused=0,error_code='AUTH_CHANGED',finished_at=?
            WHERE status='QUEUED' RETURNING id
            """, String.class, System.currentTimeMillis());
        affected.forEach(id -> finishLinked(id, "CANCELLED", "AUTH_CHANGED"));
    }

    /** 任务与用户消息一起提交，不向模型发送未记录的输入。 */
    @Transactional
    public Task enqueue(String agent, String conversation, String input, String deliveryType, String fileName) {
        return enqueueDerived(agent, conversation, input, deliveryType, fileName, "USER", null);
    }

    /** 调用方与业务关联同事务提交，派生任务的授权材料不写入公开的目标或用户消息。 */
    @Transactional
    public Task enqueueDerived(String agent, String conversation, String input, String deliveryType, String fileName,
                               String sourceType, String sourceId) {
        return enqueueDerived(agent, conversation, input, deliveryType, fileName, sourceType, sourceId, null);
    }

    /** 与会话归属检查同一事务固化目录及模型，项目移除后不回退至无项目任务。 */
    @Transactional
    public Task enqueueDerived(String agent, String conversation, String input, String deliveryType, String fileName,
                               String sourceType, String sourceId, Selection selection) {
        return enqueueDerived(agent, conversation, input, deliveryType, fileName, sourceType, sourceId, selection, null);
    }

    @Transactional
    public Task enqueueDerived(String agent, String conversation, String input, String deliveryType, String fileName,
                               String sourceType, String sourceId, Selection selection, SkillResolver.Selection requested) {
        requireWritable(agent, conversation);
        String id = UUID.randomUUID().toString();
        long now = System.currentTimeMillis();
        int rows = jdbc.update("""
            INSERT INTO task(id,agent_id,conversation_id,status,goal,created_at,delivery_type,file_name,source_type,
                             source_id,project_id,project_name,model,reasoning_effort,model_source,reasoning_effort_source)
            SELECT ?,c.agent_id,c.id,'QUEUED',?,?,?,?,?,?,c.project_id,p.name,?,?,?,?
            FROM conversation c LEFT JOIN project p ON p.id=c.project_id
            WHERE c.id=? AND c.agent_id=? AND p.deleted_at IS NULL
            """, id, input, now, deliveryType, fileName, sourceType, sourceId, selection == null ? null : selection.model(),
            selection == null ? null : selection.reasoningEffort(), selection == null ? null : selection.modelSource(),
            selection == null ? null : selection.reasoningEffortSource(), conversation, agent);
        if (rows != 1) {
            throw new ApiException(409, "PROJECT_UNAVAILABLE", "项目已移除，请选择其他项目新建会话");
        }
        Task task = get(agent, id);
        if (skills != null) {
            skills.recordSubmission(task, requested);
        }
        message(task, "USER", input);
        return task;
    }

    public Task get(String agent, String id) {
        List<Task> rows = jdbc.query(SELECT + " AND agent_id=? AND id=?", MAPPER, agent, id);
        if (rows.isEmpty()) {
            throw new ApiException(404, "TASK_NOT_FOUND", "任务不存在或不属于当前角色");
        }
        return rows.getFirst();
    }

    /** 单连接事务内复核角色和归档状态，防止先查后写期间发生停用、归档或删除。 */
    public void requireWritable(String agent, String conversation) {
        List<String> states = jdbc.queryForList("""
            SELECT CASE WHEN a.enabled=0 THEN 'AGENT_DISABLED'
                        WHEN c.archived_at IS NOT NULL THEN 'CONVERSATION_ARCHIVED' ELSE 'OPEN' END
            FROM conversation c JOIN agent a ON c.agent_id=a.id
            WHERE c.id=? AND c.agent_id=? AND a.deleted_at IS NULL
            """, String.class, conversation, agent);
        if (states.isEmpty()) {
            throw new ApiException(404, "CONVERSATION_NOT_FOUND", "会话不存在");
        }
        if (!"OPEN".equals(states.getFirst())) {
            throw new ApiException(409, states.getFirst(), "请先启用角色或取消归档");
        }
    }

    /** 先按角色选队首，再排除重启暂停、忙碌或关闭的角色。不能跳过暂停的队首。 */
    public Task next() {
        return next(Set.of());
    }

    /** 仅在已选出每个角色的第一条任务之后过滤模型，既不插队也不阻塞其他角色。 */
    public Task next(Set<String> verified) {
        String available = verified.isEmpty() ? " AND model IS NULL " :
            " AND (model IS NULL OR model IN (" + String.join(",", java.util.Collections.nCopies(verified.size(), "?")) + ")) ";
        List<Task> rows = jdbc.query(SELECT + """
            AND rowid IN (
                SELECT rid FROM (
                    SELECT rowid AS rid, restart_paused,
                           ROW_NUMBER() OVER (PARTITION BY agent_id ORDER BY created_at, rowid) AS pos
                    FROM task WHERE status='QUEUED'
                ) WHERE pos=1 AND restart_paused=0
            )
            AND agent_id NOT IN (SELECT agent_id FROM task WHERE status IN ('RUNNING','INTERRUPTING','WAITING_APPROVAL','SAVING'))
            AND agent_id IN (SELECT id FROM agent WHERE enabled=1)
            AND conversation_id IN (SELECT id FROM conversation WHERE archived_at IS NULL)
            """ + available + " ORDER BY created_at,rowid LIMIT 1", MAPPER, verified.toArray());
        return rows.isEmpty() ? null : rows.getFirst();
    }

    /** 任务取消与调度并发时，仅仍在队列中的请求可被领取。 */
    public boolean claim(Task task) {
        return jdbc.update("UPDATE task SET status='RUNNING',started_at=? WHERE id=? AND agent_id=? AND status='QUEUED' AND restart_paused=0",
            System.currentTimeMillis(), task.id(), task.agentId()) == 1;
    }

    /** 仅在取得授权前失败时归还队列，不重试已提交到模型的轮次。 */
    public void releaseUnsent(Task task) {
        jdbc.update("""
            UPDATE task SET status='QUEUED',started_at=NULL
            WHERE id=? AND agent_id=? AND status='RUNNING' AND turn_id IS NULL
            """, task.id(), task.agentId());
    }

    public record Snapshot(Task task, Integer position, String blockedBy, String approvalId, String artifactId) {
    }

    /** 与任务状态在同一快照中读取排位，避免读到已出队的第 0 位。 */
    @Transactional(readOnly = true)
    public Snapshot detail(String agent, String id) {
        Task task = get(agent, id);
        Integer position = null;
        String blockedBy = null;
        if ("QUEUED".equals(task.status())) {
            position = position(task);
            blockedBy = jdbc.queryForObject("""
                SELECT MAX(status) FROM task
                WHERE agent_id=? AND status IN ('WAITING_APPROVAL','SAVING')
                """, String.class, agent);
        }
        // 无项目的文本任务也可申请技能操作，继续排队时仍保留最后一次审批的跳转。
        var link = jdbc.query("""
            SELECT a.id,f.id FROM approval_request a LEFT JOIN task_artifact f ON f.approval_id=a.id
            WHERE a.task_id=? ORDER BY a.version DESC LIMIT 1
            """, (rs, row) -> new Snapshot(task, null, null, rs.getString(1), rs.getString(2)), id)
            .stream().findFirst().orElse(null);
        return new Snapshot(task, position, blockedBy, link == null ? null : link.approvalId(),
            link == null ? null : link.artifactId());
    }

    private int position(Task task) {
        return jdbc.queryForObject("""
            SELECT COUNT(*) FROM task WHERE agent_id=? AND status='QUEUED'
              AND (created_at,rowid) <= (SELECT created_at,rowid FROM task WHERE id=?)
            """, Integer.class, task.agentId(), task.id());
    }

    /** 仅兼容升级前暂停的旧队列。条件更新避免并发恢复时覆盖已经选定的模型。 */
    public void bindLegacyModel(Task task, Selection selection) {
        jdbc.update("""
            UPDATE task SET model=?,reasoning_effort=?,model_source=?,reasoning_effort_source=?
            WHERE id=? AND agent_id=? AND status='QUEUED' AND restart_paused=1 AND model IS NULL
            """, selection.model(), selection.reasoningEffort(), selection.modelSource(),
            selection.reasoningEffortSource(), task.id(), task.agentId());
    }

    /** 恢复只清除暂停标记，不重复插入任务、用户消息或改写入队时间。 */
    @Transactional
    public Task resume(String agent, String id) {
        Task task = get(agent, id);
        requireWritable(agent, task.conversationId());
        if (jdbc.update("""
            UPDATE task SET restart_paused=0 WHERE id=? AND agent_id=? AND status='QUEUED' AND restart_paused=1
            """, id, agent) != 1) {
            throw new ApiException(409, "NOT_PAUSED", "仅重启时暂停的排队任务允许恢复");
        }
        return get(agent, id);
    }

    /** 人工核对保留原错误码和结束时间，仅补充核对结论，不触发任何推理。 */
    @Transactional
    public Task review(String agent, String id, String result) {
        Task task = get(agent, id);
        requireWritable(agent, task.conversationId());
        if ("PENDING_REVIEW".equals(task.status()) && !"TEXT".equals(task.deliveryType())
            && "COMPLETED".equals(result)) {
            throw new ApiException(409, "ARTIFACT_UNVERIFIED", "文件交付未经核验，不能手动标记为已完成");
        }
        if ("PENDING_REVIEW".equals(task.status()) && "COMPLETED".equals(result)
            && jdbc.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM task_step WHERE task_id=? AND kind IN ('SKILL_CHANGE','SKILL_SCRIPT')
                AND status<>'COMPLETED' AND continued=0)
            """, Boolean.class, id)) {
            throw new ApiException(409, "SKILL_ACTION_DENIED", "技能操作结果未经核验，不能手动标记为已完成");
        }
        if (jdbc.update("""
            UPDATE task SET status=?,review_result=?,reviewed_at=?
            WHERE id=? AND agent_id=? AND status='PENDING_REVIEW'
            """, result, result, System.currentTimeMillis(), id, agent) != 1) {
            throw new ApiException(409, "NOT_PENDING_REVIEW", "仅待核对任务可提交结论");
        }
        notifyOutcome(task, result, task.errorCode(), "");
        return get(agent, id);
    }

    /** 先绑定 thread，再启动推理；即使进程退出也能根据原始标识核对。 */
    @Transactional
    public void bind(Task task, String threadId, boolean created) {
        bind(task, threadId);
        if (created && skills != null) {
            jdbc.update("INSERT INTO skill_thread(conversation_id,thread_id) VALUES(?,?)", task.conversationId(), threadId);
        }
    }

    public void bind(Task task, String threadId) {
        int count = jdbc.update("""
            UPDATE conversation SET thread_id=? WHERE id=? AND agent_id=? AND (thread_id IS NULL OR thread_id=?)
            """, threadId, task.conversationId(), task.agentId(), threadId);
        if (count != 1) {
            throw new ApiException(409, "THREAD_MISMATCH", "无法绑定原会话");
        }
    }

    public void started(Task task, String turnId) {
        jdbc.update("UPDATE task SET turn_id=? WHERE id=? AND agent_id=? AND status='RUNNING'",
            turnId, task.id(), task.agentId());
    }

    /** 只带入同一会话中最近一次明确保存的非空进度，防止将其他任务的进度注入新会话。 */
    public String lastProgress(Task task) {
        List<String> values = jdbc.queryForList("""
            SELECT progress FROM task WHERE agent_id=? AND conversation_id=? AND progress<>''
                AND (created_at,rowid) <= (SELECT created_at,rowid FROM task WHERE id=?)
            ORDER BY created_at DESC,rowid DESC LIMIT 1
            """, String.class, task.agentId(), task.conversationId(), task.id());
        return values.isEmpty() ? "" : values.getFirst();
    }

    @Transactional
    public Task saveProgress(String agent, String id, String progress) {
        requireWritable(agent, get(agent, id).conversationId());
        jdbc.update("UPDATE task SET progress=? WHERE id=? AND agent_id=?", progress, id, agent);
        return get(agent, id);
    }

    @Transactional
    public void message(Task task, String role, String text) {
        jdbc.update("""
            INSERT INTO message(conversation_id,task_id,role,content,created_at) VALUES(?,?,?,?,?)
            """, task.conversationId(), task.id(), role, text, System.currentTimeMillis());
        touch(task);
    }

    private void touch(Task task) {
        jdbc.update("UPDATE conversation SET updated_at=? WHERE id=? AND agent_id=?",
            System.currentTimeMillis(), task.conversationId(), task.agentId());
    }

    /** 一个任务只生成一条助手消息，流式分批更新，终态事务做最后一次刷新。 */
    public void snapshot(Task task, String text) {
        // 每轮只更新自己的助手消息，轮内用户追加消息也不会导致重复写入回复。
        if (!text.isEmpty() && jdbc.update("""
            UPDATE message SET content=? WHERE conversation_id=? AND task_id=? AND role='ASSISTANT'
              AND id>COALESCE((SELECT MAX(previous_message) FROM task_step WHERE task_id=?),0)
            """, text, task.conversationId(), task.id(), task.id()) == 0) {
            message(task, "ASSISTANT", text);
        }
    }

    /** 中断中仍可能收到先一步到达的成功事件，以执行引擎最终状态为准。 */
    @Transactional
    public boolean finish(Task task, String status, String code, String output) {
        return finish(task, status, code, output, null);
    }

    /** 只有已完成的轮次才可生成审批，审批和输出与状态一起提交。 */
    @Transactional
    public boolean finish(Task task, String status, String code, String output, ProjectOperation operation) {
        return finish(task, status, code, output, operation, null);
    }

    @Transactional
    public boolean finish(Task task, String status, String code, String output, ProjectOperation operation,
                          Map<String, Object> proposal) {
        if (proposal != null && (operation != null || !"TEXT".equals(task.deliveryType())
            || "MONITOR".equals(task.sourceType()))) {
            throw new ApiException(403, "SKILL_ACTION_DENIED", "当前轮次不允许发起这项技能操作");
        }
        if (proposal != null && "INTERRUPTING".equals(get(task.agentId(), task.id()).status())) {
            status = "INTERRUPTED";
        }
        boolean waiting = "COMPLETED".equals(status)
            && (operation != null || proposal != null || !"TEXT".equals(task.deliveryType()));
        String next = waiting ? "WAITING_APPROVAL" : status;
        long now = System.currentTimeMillis();
        int changed = jdbc.update("""
            UPDATE task SET status=?, error_code=?, model_finished_at=?, finished_at=?
            WHERE id=? AND agent_id=? AND status IN ('RUNNING','INTERRUPTING')
            """, next, code, now, waiting ? null : now, task.id(), task.agentId());
        if (changed == 0) {
            return false;
        }
        if (skills != null && !"COMPLETED".equals(status)) {
            skills.failed(task, code == null ? status : code);
        }
        snapshot(task, output);
        touch(task);
        if (waiting && proposal != null) {
            approvals.requestSkill(get(task.agentId(), task.id()), proposal);
        } else if (waiting && operation != null) {
            approvals.requestProject(get(task.agentId(), task.id()), operation);
        } else if (waiting) {
            approvals.request(get(task.agentId(), task.id()), output);
        } else {
            notifyOutcome(task, next, code, output);
        }
        return true;
    }

    @Transactional
    public boolean cancel(Task task) {
        boolean cancelled = jdbc.update("UPDATE task SET status='CANCELLED',restart_paused=0,finished_at=? WHERE id=? AND agent_id=? AND status='QUEUED'",
            System.currentTimeMillis(), task.id(), task.agentId()) == 1;
        if (cancelled) {
            notifyOutcome(task, "CANCELLED", null, "");
        }
        return cancelled;
    }

    /** 批量恢复和退出登录时，同样须按来源分流，不能重复提醒。 */
    private void finishLinked(String id, String status, String error) {
        jdbc.query(SELECT + " AND id=?", MAPPER, id).forEach(task -> notifyOutcome(task, status, error, ""));
    }

    /** 模型成功不代表建议仍然有效，策略服务在终态事务内独立判断。 */
    private void notifyOutcome(Task task, String status, String error, String output) {
        if ("MONITOR".equals(task.sourceType())) {
            advice.finish(task.id(), status, error, output);
        } else {
            notifications.task(task.id(), status, null, null);
        }
    }

    public boolean interrupting(Task task) {
        return jdbc.update("UPDATE task SET status='INTERRUPTING' WHERE id=? AND agent_id=? AND status='RUNNING'",
            task.id(), task.agentId()) == 1;
    }
}
