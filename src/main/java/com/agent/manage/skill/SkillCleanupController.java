package com.agent.manage.skill;

import com.agent.manage.common.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/skills")
public class SkillCleanupController {
    private final SkillCleanup cleanup;

    public SkillCleanupController(SkillCleanup cleanup) {
        this.cleanup = cleanup;
    }

    private String owner(String space, String agent) {
        if ("public".equals(space) && agent == null) {
            return null;
        }
        if ("private".equals(space) && agent != null && !agent.isBlank()) {
            return agent;
        }
        throw new ApiException(400, "INVALID_SKILL", "请核对空间与角色头");
    }

    @PostMapping("/{space:private|public}/items/{id}/deletion-preview")
    public Object preview(@PathVariable String space, @PathVariable String id,
                          @RequestHeader(value="X-Agent-Id", required=false) String agent) {
        return cleanup.preview(owner(space, agent), id);
    }

    @DeleteMapping("/{space:private|public}/items/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable String space, @PathVariable String id, @RequestHeader("X-Deletion-Token") String token,
                       @RequestHeader(value="X-Agent-Id", required=false) String agent) {
        cleanup.delete(owner(space, agent), id, token);
    }

    @GetMapping("/cleanups")
    public Object list(@RequestParam(defaultValue="PENDING") String status) {
        return cleanup.list(status);
    }

    @GetMapping("/cleanups/{id}")
    public Object get(@PathVariable String id, @RequestHeader(value="X-Agent-Id", required=false) String agent) {
        return cleanup.get(id, agent);
    }

    @PostMapping("/cleanups/{id}/retry")
    public Object retry(@PathVariable String id, @RequestHeader(value="X-Agent-Id", required=false) String agent) {
        return cleanup.complete(id, agent);
    }
}
