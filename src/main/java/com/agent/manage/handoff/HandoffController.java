package com.agent.manage.handoff;

import com.agent.manage.handoff.HandoffService.Detail;
import com.agent.manage.handoff.HandoffService.Page;
import com.agent.manage.handoff.HandoffService.Preview;
import com.agent.manage.handoff.HandoffService.Request;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.web.bind.annotation.*;

/** 预览和确认必须使用源任务所属角色，关联记录可从交接双方各自的任务查看。 */
@RestController
@RequestMapping("/api")
public class HandoffController {
    private final HandoffService service;

    public HandoffController(HandoffService service) {
        this.service = service;
    }

    public record Confirmation(@NotBlank String handoffId) {
        @JsonAnySetter
        public void rejectExtraField(String field, Object value) {
            throw new IllegalArgumentException("确认只能提交预览标识，变更范围须重新预览");
        }
    }

    @PostMapping("/tasks/{id}/handoff-preview")
    public Preview preview(@RequestHeader("X-Agent-Id") String agent, @PathVariable String id,
                           @Valid @RequestBody Request input) {
        return service.preview(agent, id, input);
    }

    @PostMapping("/tasks/{id}/handoffs")
    public Detail confirm(@RequestHeader("X-Agent-Id") String agent, @PathVariable String id,
                          @Valid @RequestBody Confirmation input) {
        return service.confirm(agent, id, input.handoffId());
    }

    @GetMapping("/handoffs")
    public Page list(@RequestParam(required = false) String sourceAgentId,
                     @RequestParam(required = false) String targetAgentId,
                     @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int pageSize) {
        return service.list(sourceAgentId, targetAgentId, page, pageSize);
    }

    @GetMapping("/handoffs/{id}")
    public Detail detail(@RequestHeader("X-Agent-Id") String agent, @PathVariable String id) {
        return service.detail(agent, id);
    }

    @GetMapping("/tasks/{id}/handoffs")
    public Page related(@RequestHeader("X-Agent-Id") String agent, @PathVariable String id,
                        @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int pageSize) {
        return service.related(agent, id, page, pageSize);
    }
}
