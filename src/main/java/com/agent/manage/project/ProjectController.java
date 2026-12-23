package com.agent.manage.project;

import com.agent.manage.common.Events;
import com.agent.manage.project.ProjectService.Project;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** 仅在本机管理项目。SSE 不含绝对路径，项目内容只能通过限定范围的工具读取。 */
@RestController
@RequestMapping("/api/projects")
public class ProjectController {
    private final ProjectService projects;
    private final Events events;

    public ProjectController(ProjectService projects, Events events) {
        this.projects = projects;
        this.events = events;
    }

    public record Create(@NotBlank @Size(max = 120) String name, @NotBlank @Size(max = 2048) String rootPath) {
    }

    public record Rename(@NotBlank @Size(max = 120) String name) {
    }

    @GetMapping
    public List<Project> list() {
        return projects.list();
    }

    @GetMapping("/{id}")
    public Project get(@PathVariable String id) {
        return projects.get(id);
    }

    @PostMapping
    public Project create(@Valid @RequestBody Create input) {
        Project project = projects.create(input.name(), input.rootPath());
        events.send("project.created", Map.of("projectId", project.id()));
        return project;
    }

    /** 已有会话始终绑定原目录，更换目录需要添加一个新项目。 */
    @PutMapping("/{id}")
    public Project rename(@PathVariable String id, @Valid @RequestBody Rename input) {
        Project project = projects.rename(id, input.name());
        events.send("project.updated", Map.of("projectId", id));
        return project;
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void remove(@PathVariable String id) {
        projects.remove(id);
        events.send("project.deleted", Map.of("projectId", id));
    }

    @GetMapping("/{id}/files")
    public Object files(@PathVariable String id, @RequestParam(defaultValue = ".") @Size(max = 1024) String path) {
        return projects.listFiles(id, path);
    }
}
