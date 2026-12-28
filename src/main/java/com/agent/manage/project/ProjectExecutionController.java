package com.agent.manage.project;

import com.agent.manage.approval.ApprovalService;
import com.agent.manage.auth.AuthService;
import com.agent.manage.common.ApiException;
import com.agent.manage.common.DeliveryFinished;
import com.agent.manage.task.TaskSteps;
import com.agent.manage.task.TaskStore;
import com.agent.manage.skill.TaskSkills;
import com.agent.manage.skill.SkillService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/** 预览创建独立的待审批任务，命令与执行记录的访问权限沿用任务所属角色。 */
@RestController
@RequestMapping("/api")
public class ProjectExecutionController {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ProjectCommands commands;
    private final CommandExecutions executions;
    private final ApprovalService approvals;
    private final TaskStore tasks;
    private final TaskSteps steps;
    private final ProjectChanges changes;
    private final AuthService auth;
    private final ApplicationEventPublisher publisher;
    private final TaskSkills snapshots;
    private final SkillService catalog;
    private final ProjectService projects;

    public ProjectExecutionController(JdbcTemplate jdbc, TransactionTemplate transactions, ProjectCommands commands,
                                      CommandExecutions executions, ApprovalService approvals, TaskStore tasks,
                                      TaskSteps steps, ProjectChanges changes, AuthService auth,
                                      ApplicationEventPublisher publisher, TaskSkills snapshots, SkillService catalog,
                                      ProjectService projects) {
        this.projects = projects;
        this.snapshots = snapshots;
        this.catalog = catalog;
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.commands = commands;
        this.executions = executions;
        this.approvals = approvals;
        this.tasks = tasks;
        this.steps = steps;
        this.changes = changes;
        this.auth = auth;
        this.publisher = publisher;
    }

    public record Preview(@NotBlank String conversationId, @NotEmpty @Size(min = 2, max = 32)
                          List<@NotBlank @Size(max = 1024) String> command, @NotBlank @Size(max = 2000) String reason,
                          @NotBlank @Size(max = 2000) String impact, @NotBlank @Size(max = 2000) String verification) {
    }

    public record Continue(@NotBlank String approvalId) {
    }

    @GetMapping("/projects/{id}/capabilities")
    public Map<String, Object> capabilities(@PathVariable String id) {
        return commands.capabilities(id);
    }

    @PostMapping("/projects/{id}/commands/preview")
    public ApprovalService.Detail preview(@RequestHeader("X-Agent-Id") String agent, @PathVariable String id,
                                          @RequestBody @Valid Preview input) {
        tasks.requireWritable(agent, input.conversationId());
        if (!id.equals(jdbc.queryForObject("SELECT project_id FROM conversation WHERE id=? AND agent_id=?",
            String.class, input.conversationId(), agent))) {
            throw new ApiException(409, "PROJECT_MISMATCH", "会话没有绑定指定项目");
        }
        var spec = commands.preview(id, input.command(), agent);
        var operation = new ProjectOperation(id, "PROJECT_COMMAND", input.reason(), input.impact(),
            input.verification(), null, spec);
        String approvalId = transactions.execute(tx -> {
            var task = tasks.enqueue(agent, input.conversationId(), "申请执行 " + spec.command().getFirst()
                + " " + spec.command().get(1), "TEXT", null);
            // 手工预览在同一事务转成等待审批，调度器不会领取它。
            if (jdbc.update("""
                UPDATE task SET status='WAITING_APPROVAL' WHERE id=? AND status='QUEUED'
                AND NOT EXISTS(SELECT 1 FROM task WHERE agent_id=? AND id<>?
                    AND status IN ('RUNNING','INTERRUPTING','WAITING_APPROVAL','SAVING','QUEUED'))
                """, task.id(), agent, task.id()) != 1) {
                throw new ApiException(409, "AGENT_BUSY", "当前角色有未完成任务");
            }
            return approvals.requestProject(tasks.get(agent, task.id()), operation);
        });
        return approvals.detail(agent, approvalId);
    }

    @GetMapping("/projects/{id}/git/status")
    public CommandExecutions.Execution status(@RequestHeader("X-Agent-Id") String agent, @PathVariable String id) {
        return executions.gitStatus(agent, id);
    }

    @GetMapping("/command-executions")
    public CommandExecutions.Page list(@RequestHeader("X-Agent-Id") String agent,
                                       @RequestParam(required = false) String projectId,
                                       @RequestParam(required = false) String taskId,
                                       @RequestParam(defaultValue = "1") int page,
                                       @RequestParam(defaultValue = "20") int pageSize) {
        return executions.list(agent, projectId, taskId, page, pageSize);
    }

    @GetMapping("/command-executions/{id}")
    public CommandExecutions.Execution get(@RequestHeader("X-Agent-Id") String agent, @PathVariable String id) {
        return executions.get(agent, id);
    }

    @GetMapping("/command-executions/{id}/logs")
    public CommandExecutions.Logs logs(@RequestHeader("X-Agent-Id") String agent, @PathVariable String id,
                                       @RequestParam(defaultValue = "0") long cursor,
                                       @RequestParam(defaultValue = "16384") int limit) {
        return executions.logs(agent, id, cursor, limit);
    }

    @PostMapping("/command-executions/{id}/cancel")
    public CommandExecutions.Execution cancel(@RequestHeader("X-Agent-Id") String agent, @PathVariable String id) {
        return executions.cancel(agent, id);
    }

    @GetMapping("/tasks/{id}/operations")
    public List<TaskSteps.Step> operations(@RequestHeader("X-Agent-Id") String agent, @PathVariable String id) {
        return steps.list(tasks.get(agent, id).id());
    }

    @GetMapping("/tasks/{id}/changes")
    public List<ProjectChanges.Item> changes(@RequestHeader("X-Agent-Id") String agent, @PathVariable String id) {
        return changes.list(tasks.get(agent, id).id());
    }

    @PostMapping("/tasks/{id}/continue")
    public TaskStore.Task resume(@RequestHeader("X-Agent-Id") String agent, @PathVariable String id,
                                 @RequestBody @Valid Continue input) {
        var original = tasks.get(agent, id);
        if (steps.list(id).stream().noneMatch(s -> s.approvalId().equals(input.approvalId()) && !s.continued()
            && !"SKILL_CHANGE".equals(s.kind()) && ("COMPLETED".equals(s.status())
            || ("PROJECT_COMMAND".equals(s.kind()) && "COMMAND_FAILED".equals(s.errorCode()))))) {
            throw new ApiException(409, "STEP_NOT_CONTINUABLE", "只允许继续最新且尚未消费的可继续步骤");
        }
        if (original.model() != null) {
            auth.lease(false, original.model());
        }
        TaskStore.Task task;
        synchronized (catalog) {
            if (original.projectId() != null) {
                projects.require(original.projectId());
            }
            snapshots.requireContinuable(agent, id);
            task = transactions.execute(tx -> {
                tasks.requireWritable(agent, original.conversationId());
                steps.resume(id, input.approvalId(), false);
                return tasks.get(agent, id);
            });
        }
        publisher.publishEvent(new DeliveryFinished(agent, id));
        return task;
    }
}
