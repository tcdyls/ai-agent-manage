package com.agent.manage.skill;

import com.agent.manage.auth.AuthService;
import com.agent.manage.common.ApiException;
import com.agent.manage.common.SafeLog;
import com.agent.manage.project.ProjectService;
import com.agent.manage.task.TaskStore.Task;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** 模型工具只能提出建议。保存前重新生成差异，执行前重新验证本轮实际加载的版本。 */
@Service
public class SkillApprovals {
    private static final Logger LOG = LoggerFactory.getLogger(SkillApprovals.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private final SkillService catalog;
    private final SkillExecutions scripts;
    private final JdbcTemplate jdbc;
    private final ObjectProvider<TaskSkills> snapshots;
    private final AuthService auth;
    private final ProjectService projects;

    public SkillApprovals(SkillService catalog, SkillExecutions scripts, JdbcTemplate jdbc,
                          ObjectProvider<TaskSkills> snapshots, AuthService auth, ProjectService projects) {
        this.projects = projects;
        this.catalog = catalog;
        this.scripts = scripts;
        this.jdbc = jdbc;
        this.snapshots = snapshots;
        this.auth = auth;
    }

    public record Proposal(String kind, Map<String,Object> payload, Map<String,Object> action) {
        public String skillId() {
            return (String) payload.get("skillId");
        }

        public Integer version() {
            return (Integer) payload.get("SKILL_SCRIPT".equals(kind) ? "skillVersion" : "baseVersion");
        }
    }

    public record Result(String status, String skillId, Integer version, String executionId, String errorCode) {
    }

    public Object lock() {
        return catalog;
    }

    /** 角色、会话和项目都由平台绑定，模型不能在参数里替换。 */
    public Map<String,Object> propose(Task task, String kind, JsonNode args) {
        if (!"TEXT".equals(task.deliveryType()) || "MONITOR".equals(task.sourceType()) || !args.isObject()
            || !List.of("SKILL_SCRIPT", "SKILL_CHANGE").contains(kind)) {
            throw denied();
        }
        Map<String,Object> action = JSON.convertValue(args, new com.fasterxml.jackson.core.type.TypeReference<>() {});
        Map<String,Object> payload;
        if ("SKILL_SCRIPT".equals(kind)) {
            String id = args.path("skillId").asText("");
            payload = scripts.prepare(task, id, loaded(task, id), args);
        } else {
            payload = catalog.suggest(task.agentId(), action);
        }
        return Map.of("kind", kind, "action", action, "payload", payload);
    }

    private int loaded(Task task, String id) {
        return jdbc.queryForList("""
            SELECT s.version FROM task_skill_context c JOIN task_skill_snapshot s ON s.task_id=c.task_id
            JOIN task_skill_usage u ON u.task_id=s.task_id AND u.skill_id=s.skill_id AND u.round=c.round
            WHERE c.task_id=? AND c.agent_id=? AND s.skill_id=? AND u.status='LOADED'
            """, Integer.class, task.id(), task.agentId(), id).stream().findFirst().orElseThrow(SkillApprovals::denied);
    }

    public void index(Task task, String approval, Proposal op) {
        if (jdbc.update("""
            INSERT INTO skill_approval(approval_id,skill_id,skill_version,round)
            SELECT ?,?,?,round FROM task_skill_context WHERE task_id=? AND agent_id=? AND round>0
            """, approval, op.skillId(), op.version(), task.id(), task.agentId()) != 1) {
            throw denied();
        }
    }

    /** 只允许批准仍与展示内容等价的操作。哈希、角色或来源改变均关闭旧决定。 */
    public void verify(Task task, String approval, Proposal op) {
        if (task.projectId() != null) {
            projects.require(task.projectId());
        }
        if (!"TEXT".equals(task.deliveryType()) || "MONITOR".equals(task.sourceType())
            || jdbc.queryForObject("""
            SELECT count(*) FROM task t JOIN agent a ON a.id=t.agent_id
            JOIN conversation c ON c.id=t.conversation_id AND c.agent_id=t.agent_id
            JOIN task_skill_context x ON x.task_id=t.id
            JOIN skill_approval s ON s.approval_id=? AND s.round=x.round
            WHERE t.id=? AND t.status='WAITING_APPROVAL' AND a.deleted_at IS NULL AND a.enabled=1
            AND c.archived_at IS NULL AND c.project_id IS t.project_id AND s.skill_id IS ? AND s.skill_version IS ?
            AND (t.project_id IS NULL OR EXISTS(SELECT 1 FROM project WHERE id=t.project_id AND deleted_at IS NULL))
            """, Integer.class, approval, task.id(), op.skillId(), op.version()) != 1) {
            throw denied();
        }
        if ("SKILL_SCRIPT".equals(op.kind())) {
            if (loaded(task, op.skillId()) != op.version()) {
                throw denied();
            }
            scripts.verify(task, op.payload());
        } else if (!SkillVersions.json(catalog.suggest(task.agentId(), op.action())).equals(SkillVersions.json(op.payload()))) {
            throw denied();
        }
    }

    public String register(Task task, String id, Proposal op) {
        return scripts.register(task, id, op.payload());
    }

    public Result save(Task task, Proposal op) {
        var saved = catalog.saveSuggestion(task.agentId(), task.id(), op.action(), op.payload());
        return new Result("COMPLETED", (String) saved.get("skillId"), (Integer) saved.get("version"), null, null);
    }

    public void dispatch(Task task, String id, Proposal op, Consumer<SkillExecutions.Outcome> settled) {
        scripts.dispatch(task, id, op.payload(), settled);
    }

    public void finish(String id, SkillExecutions.Outcome outcome) {
        scripts.finish(id, outcome);
    }

    public void recover() {
        scripts.recover();
    }

    /** 授权刷新可能访问外部服务。放在结算事务外，失败不得回滚已核验的产出。 */
    public boolean canContinue(Task task) {
        try {
            if (task.model() == null) {
                return false;
            }
            auth.lease(false, task.model());
            if (task.projectId() != null) {
                projects.require(task.projectId());
            }
            snapshots.getObject().requireContinuable(task.agentId(), task.id());
            return true;
        } catch (RuntimeException ex) {
            SafeLog.error(LOG, "脚本结果已保留，暂不能自动继续 taskId=" + task.id(), ex);
            return false;
        }
    }

    private static ApiException denied() {
        return new ApiException(403, "SKILL_ACTION_DENIED", "当前任务没有本次技能操作权限或申请范围已变化");
    }
}
