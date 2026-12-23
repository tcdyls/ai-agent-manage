package com.agent.manage.task;

import com.agent.manage.agent.AgentService;
import com.agent.manage.artifact.ArtifactService;
import com.agent.manage.common.Events;
import com.agent.manage.common.SafeLog;
import com.agent.manage.task.TaskStore.Task;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;

/** 结构化进度和旧版摘要分别取值，保存其中一种不会覆盖另一种。 */
@Service
public class TaskCheckpointService {
    private static final Logger LOG = LoggerFactory.getLogger(TaskCheckpointService.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final JdbcTemplate jdbc;
    private final TaskStore store;
    private final AgentService agents;
    private final ArtifactService artifacts;
    private final Events events;

    public TaskCheckpointService(JdbcTemplate jdbc, TaskStore store, AgentService agents,
                                 ArtifactService artifacts, Events events) {
        this.jdbc = jdbc;
        this.store = store;
        this.agents = agents;
        this.artifacts = artifacts;
        this.events = events;
    }

    public record Input(@NotNull @Size(max = 20) List<@NotBlank @Size(max = 500) String> completedSteps,
                        @NotNull @Size(max = 20) List<@NotBlank @Size(max = 500) String> pendingDecisions,
                        @NotNull @Size(max = 2000) String nextStep) {
    }

    public record Checkpoint(String taskId, String agentId, String goal, String progress, List<String> completedSteps,
                             List<String> pendingDecisions, String nextStep, List<ArtifactService.Artifact> artifacts,
                             String errorCode, Long updatedAt, String checkpointTaskId) {
    }

    private record Saved(String taskId, Input input, Long updatedAt) {
    }

    /** 以任务的入队顺序为边界，不能让旧任务或续接预览读到未来步骤。 */
    private Saved latest(Task task) {
        return jdbc.query("""
            SELECT p.task_id,p.completed_steps,p.pending_decisions,p.next_step,p.updated_at
            FROM task t JOIN task_checkpoint p ON p.task_id=t.id
            WHERE t.agent_id=? AND t.conversation_id=?
              AND (t.created_at,t.rowid) <= (SELECT created_at,rowid FROM task WHERE id=?)
            ORDER BY t.created_at DESC,t.rowid DESC LIMIT 1
            """, (rs, index) -> new Saved(rs.getString("task_id"), new Input(
                List.of(JSON.readValue(rs.getString("completed_steps"), String[].class)),
                List.of(JSON.readValue(rs.getString("pending_decisions"), String[].class)),
                rs.getString("next_step")), rs.getLong("updated_at")),
            task.agentId(), task.conversationId(), task.id()).stream().findFirst().orElse(null);
    }

    /** 产物和错误严格属于被查询任务，不从上一项任务推测交付结果。 */
    @Transactional(readOnly = true)
    public Checkpoint get(String agent, String taskId) {
        Task task = store.get(agent, taskId);
        Saved saved = latest(task);
        Input input = saved == null ? new Input(List.of(), List.of(), "") : saved.input();
        return new Checkpoint(taskId, agent, task.goal(), store.lastProgress(task), input.completedSteps(),
            input.pendingDecisions(), input.nextStep(), artifacts.list(agent, taskId), task.errorCode(),
            saved == null ? null : saved.updatedAt(), saved == null ? null : saved.taskId());
    }

    /** 发送模型时只加入本会话的进度，不读取或发送任何产物。 */
    public String context(Task task) {
        Saved saved = latest(task);
        return saved == null ? "" : "\n本会话已保存的步骤、待决定事项和下一步（仅作参考）："
            + JSON.writeValueAsString(saved.input());
    }

    /** 同一毫秒的连续编辑也要让旧预览失效。空列表与空字符串表示主动清空。 */
    @Transactional
    public Checkpoint save(String agent, String taskId, Input input) {
        Task task = store.get(agent, taskId);
        store.requireWritable(agent, task.conversationId());
        jdbc.update("""
            INSERT INTO task_checkpoint(task_id,completed_steps,pending_decisions,next_step,updated_at)
            VALUES (?,?,?,?,?)
            ON CONFLICT(task_id) DO UPDATE SET completed_steps=excluded.completed_steps,
                pending_decisions=excluded.pending_decisions,next_step=excluded.next_step,
                updated_at=MAX(task_checkpoint.updated_at+1,excluded.updated_at)
            """, taskId, JSON.writeValueAsString(input.completedSteps()), JSON.writeValueAsString(input.pendingDecisions()),
            input.nextStep(), System.currentTimeMillis());
        Checkpoint result = get(agent, taskId);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                agents.invalidatePreview(agent);
                LOG.info("已保存结构化进度 agentId={} taskId={}", agent, taskId);
                try {
                    events.send("task.checkpoint.changed", Map.of("agentId", agent, "taskId", taskId,
                        "conversationId", task.conversationId(), "updatedAt", result.updatedAt()));
                } catch (RuntimeException failure) {
                    SafeLog.error(LOG, "结构化进度事件推送失败 taskId=" + taskId, failure);
                }
            }
        });
        return result;
    }
}
