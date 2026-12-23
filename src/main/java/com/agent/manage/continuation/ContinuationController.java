package com.agent.manage.continuation;

import com.agent.manage.continuation.ContinuationService.Item;
import com.agent.manage.continuation.ContinuationService.Page;
import com.agent.manage.continuation.ContinuationService.Preview;
import com.agent.manage.continuation.ContinuationService.Request;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 续接始终留在源角色，目标会话、任务及可继承的材料均由服务端确定。 */
@RestController
@RequestMapping("/api/tasks/{id}")
public class ContinuationController {
    private final ContinuationService service;

    public ContinuationController(ContinuationService service) {
        this.service = service;
    }

    public record Confirmation(@NotBlank String continuationId) {
        @JsonAnySetter
        public void rejectExtraField(String field, Object value) {
            throw new IllegalArgumentException("确认只接受续接预览标识，变更材料或指令须重新预览");
        }
    }

    @PostMapping("/continuation-preview")
    public Preview preview(@RequestHeader("X-Agent-Id") String agent, @PathVariable String id,
                           @Valid @RequestBody Request input) {
        return service.preview(agent, id, input);
    }

    @PostMapping("/continuations")
    public Item confirm(@RequestHeader("X-Agent-Id") String agent, @PathVariable String id,
                        @Valid @RequestBody Confirmation confirmation) {
        return service.confirm(agent, id, confirmation.continuationId());
    }

    @GetMapping("/continuations")
    public Page related(@RequestHeader("X-Agent-Id") String agent, @PathVariable String id,
                        @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int pageSize) {
        return service.related(agent, id, page, pageSize);
    }
}
