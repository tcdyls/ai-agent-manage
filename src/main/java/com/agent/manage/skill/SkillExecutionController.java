package com.agent.manage.skill;

import com.agent.manage.artifact.ArtifactService.Download;
import com.agent.manage.project.CommandExecutions;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/** 脚本由用户单次审批后调度。这里仅开放能力、核对、查询和取消，绝无直接启动入口。 */
@RestController
@RequestMapping("/api")
public class SkillExecutionController {
    private final SkillExecutions executions;
    private final SkillScriptRunner runner;

    public SkillExecutionController(SkillExecutions executions, SkillScriptRunner runner) {
        this.executions = executions;
        this.runner = runner;
    }

    @GetMapping("/skills/capabilities")
    public Map<String, Object> capabilities() {
        return runner.capabilities();
    }

    @GetMapping("/approvals/{id}/script-files")
    public Object files(@RequestHeader("X-Agent-Id") String agent, @PathVariable String id,
                        @RequestParam(required = false) String path) {
        var bundle = executions.files(agent, id);
        if (path == null) {
            return Map.of("files", bundle.files());
        }
        SkillValidator.path(path);
        byte[] bytes = bundle.bytes().get(path);
        if (bytes == null) {
            throw SkillExecutions.missingPackage();
        }
        return download(new Download(path.substring(path.lastIndexOf('/') + 1), bytes));
    }

    @GetMapping("/skill-executions")
    public SkillExecutions.Page list(@RequestHeader("X-Agent-Id") String agent,
                                     @RequestParam(required = false) String taskId,
                                     @RequestParam(required = false) String skillId,
                                     @RequestParam(required = false) String status,
                                     @RequestParam(defaultValue = "1") int page,
                                     @RequestParam(defaultValue = "20") int pageSize) {
        return executions.list(agent, taskId, skillId, status, page, pageSize);
    }

    @GetMapping("/skill-executions/{id}")
    public SkillExecutions.Execution get(@RequestHeader("X-Agent-Id") String agent, @PathVariable String id) {
        return executions.get(agent, id);
    }

    @GetMapping("/skill-executions/{id}/logs")
    public CommandExecutions.Logs logs(@RequestHeader("X-Agent-Id") String agent, @PathVariable String id,
                                       @RequestParam(defaultValue = "0") long cursor,
                                       @RequestParam(defaultValue = "16384") int limit) {
        return executions.logs(agent, id, cursor, limit);
    }

    @PostMapping("/skill-executions/{id}/cancel")
    public SkillExecutions.Execution cancel(@RequestHeader("X-Agent-Id") String agent, @PathVariable String id) {
        return executions.cancel(agent, id);
    }

    @GetMapping("/skill-executions/{id}/outputs/{outputId}")
    public ResponseEntity<byte[]> output(@RequestHeader("X-Agent-Id") String agent, @PathVariable String id,
                                         @PathVariable String outputId) {
        return download(executions.download(agent, id, outputId));
    }

    private static ResponseEntity<byte[]> download(Download file) {
        var name = ContentDisposition.attachment().filename(file.fileName(), StandardCharsets.UTF_8).build();
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM)
            .header(HttpHeaders.CONTENT_DISPOSITION, name.toString())
            .contentLength(file.content().length).body(file.content());
    }
}
