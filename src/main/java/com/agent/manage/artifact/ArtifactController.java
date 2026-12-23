package com.agent.manage.artifact;

import com.agent.manage.artifact.ArtifactService.Artifact;
import com.agent.manage.artifact.ArtifactService.Download;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.util.List;

/** 只接受本地资源 ID，归档或停用不影响历史文件读取。 */
@RestController
@RequestMapping("/api")
public class ArtifactController {
    private final ArtifactService artifacts;

    public ArtifactController(ArtifactService artifacts) {
        this.artifacts = artifacts;
    }

    @GetMapping("/tasks/{id}/artifacts")
    public List<Artifact> list(@RequestHeader("X-Agent-Id") String agentId, @PathVariable String id) {
        return artifacts.list(agentId, id);
    }

    @GetMapping("/artifacts/{id}")
    public Artifact get(@RequestHeader("X-Agent-Id") String agentId, @PathVariable String id) {
        return artifacts.get(agentId, id);
    }

    /** 强制以附件下载，避免浏览器将模型生成的正文当成页面执行。 */
    @GetMapping("/artifacts/{id}/download")
    public ResponseEntity<byte[]> download(@RequestHeader("X-Agent-Id") String agentId, @PathVariable String id) {
        Download file = artifacts.download(agentId, id);
        ContentDisposition attachment = ContentDisposition.attachment()
            .filename(file.fileName(), StandardCharsets.UTF_8).build();
        return ResponseEntity.ok()
            .header(HttpHeaders.CONTENT_DISPOSITION, attachment.toString())
            .contentType(MediaType.APPLICATION_OCTET_STREAM)
            .contentLength(file.content().length)
            .body(file.content());
    }
}
