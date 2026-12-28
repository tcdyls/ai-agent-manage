package com.agent.manage.task;

import com.agent.manage.task.TaskStore.Task;
import com.agent.manage.skill.SkillResolver;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/** 调用方只指定本地资源 ID，底层线程和轮次始终由服务端解析。 */
@RestController
@RequestMapping("/api")
public class TaskController {
    private final TaskService tasks;
    private final TaskStore store;
    private final QueueState queue;
    private final TaskCheckpointService checkpoints;

    public TaskController(TaskService tasks, TaskStore store, QueueState queue, TaskCheckpointService checkpoints) {
        this.checkpoints = checkpoints;
        this.queue = queue;
        this.tasks = tasks;
        this.store = store;
    }

    public record Submission(@NotBlank @Size(max = 32000) String input,
                             @Pattern(regexp = "TEXT|MARKDOWN_FILE|TEXT_FILE") String deliveryType,
                             @Size(max = 120) String fileName, @Size(max = 128) String model,
                             @Size(max = 32) String reasoningEffort, @Valid SkillResolver.Selection skills) {
    }

    public record Input(@NotBlank @Size(max = 32000) String input) {
    }

    public record Progress(@NotNull @Size(max = 4000) String progress) {
    }

    @PostMapping("/auth/verify")
    public Map<String, Object> verify() {
        return tasks.verify();
    }

    public record Verify(@NotBlank @Size(max = 128) String model, @Size(max = 32) String reasoningEffort) {
    }

    @PostMapping("/models/verify")
    public Map<String, Object> verifyModel(@Valid @RequestBody Verify request) {
        return tasks.verify(request.model(), request.reasoningEffort());
    }

    @PostMapping("/conversations/{id}/tasks")
    public Task submit(@RequestHeader("X-Agent-Id") String agent, @PathVariable String id,
                       @Valid @RequestBody Submission input) {
        return tasks.submit(agent, id, input.input(), input.deliveryType(), input.fileName(),
            input.model(), input.reasoningEffort(), input.skills());
    }

    public record Review(@NotNull @Pattern(regexp = "COMPLETED|INTERRUPTED") String result) {
    }

    /** 保留原任务详情的顶层字段，额外返回角色排位和当前耗时。 */
    public record Detail(@JsonUnwrapped Task task, String queueReason, Integer agentQueuePosition, Long queuedAt,
                         Long waitingDurationMs, Long durationMs, String approvalId, String artifactId) {
    }

    @PostMapping("/tasks/{id}/resume")
    public Task resume(@RequestHeader("X-Agent-Id") String agent, @PathVariable String id) {
        return tasks.resume(agent, id);
    }

    @PostMapping("/tasks/{id}/review")
    public Task review(@RequestHeader("X-Agent-Id") String agent, @PathVariable String id,
                       @Valid @RequestBody Review review) {
        return tasks.review(agent, id, review.result());
    }

    @GetMapping("/tasks/{id}")
    public Detail get(@RequestHeader("X-Agent-Id") String agent, @PathVariable String id) {
        TaskStore.Snapshot detail = store.detail(agent, id);
        Task task = detail.task();
        Integer position = detail.position();
        String reason = position == null ? null : queue.reason(agent, task.restartPaused(), position, detail.blockedBy(), task.model());
        long now = System.currentTimeMillis();
        Long waitEnd = task.startedAt() == null ? task.finishedAt() : task.startedAt();
        return new Detail(task, reason, position, task.createdAt(),
            TaskQueryService.duration(task.createdAt(), waitEnd, now),
            TaskQueryService.duration(task.startedAt(), task.modelFinishedAt() == null
                ? task.finishedAt() : task.modelFinishedAt(), now), detail.approvalId(), detail.artifactId());
    }

    @PostMapping("/tasks/{id}/steer")
    public Task steer(@RequestHeader("X-Agent-Id") String agent, @PathVariable String id,
                      @Valid @RequestBody Input input) {
        return tasks.steer(agent, id, input.input());
    }

    @PostMapping("/tasks/{id}/interrupt")
    public Task interrupt(@RequestHeader("X-Agent-Id") String agent, @PathVariable String id) {
        return tasks.interrupt(agent, id);
    }

    /** 任务恢复前可直接读取最后一次保存的步骤及本任务的交付状态。 */
    @GetMapping("/tasks/{id}/checkpoint")
    public TaskCheckpointService.Checkpoint checkpoint(@RequestHeader("X-Agent-Id") String agent,
                                                       @PathVariable String id) {
        return checkpoints.get(agent, id);
    }

    @PutMapping("/tasks/{id}/checkpoint")
    public TaskCheckpointService.Checkpoint saveCheckpoint(@RequestHeader("X-Agent-Id") String agent,
                                                           @PathVariable String id,
                                                           @Valid @RequestBody TaskCheckpointService.Input input) {
        return checkpoints.save(agent, id, input);
    }

    @PutMapping("/tasks/{id}/progress")
    public Task progress(@RequestHeader("X-Agent-Id") String agent, @PathVariable String id,
                         @Valid @RequestBody Progress progress) {
        return store.saveProgress(agent, id, progress.progress());
    }
}
