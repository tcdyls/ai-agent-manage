package com.agent.manage.skill;

import com.agent.manage.agent.AgentService;
import com.agent.manage.task.TaskStore;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** 解析只读取当前角色的生效清单；历史必须先按角色确认任务归属。 */
@RestController
public class TaskSkillController {
    private final TaskSkills skills;
    private final AgentService agents;
    private final TaskStore tasks;

    public TaskSkillController(TaskSkills skills, AgentService agents, TaskStore tasks) {
        this.skills = skills;
        this.agents = agents;
        this.tasks = tasks;
    }

    public record Resolve(@NotNull @Size(max = 32000) String input, List<String> selectedIds, String mode) {
        @JsonAnySetter
        public void rejectExtraField(String field, Object value) {
            throw SkillResolver.invalid();
        }
    }

    @PostMapping("/api/skills/resolve")
    public SkillResolver.Result resolve(@RequestHeader("X-Agent-Id") String agent, @Valid @RequestBody Resolve request) {
        agents.requireEnabled(agent);
        return skills.resolve(agent, request.input(), request.selectedIds(), request.mode());
    }

    @GetMapping("/api/tasks/{id}/skills")
    public Map<String, Object> history(@RequestHeader("X-Agent-Id") String agent, @PathVariable String id) {
        return skills.history(tasks.get(agent, id));
    }
}
