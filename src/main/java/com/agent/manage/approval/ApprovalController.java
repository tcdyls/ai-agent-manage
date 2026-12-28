package com.agent.manage.approval;

import com.agent.manage.approval.ApprovalService.Detail;
import com.agent.manage.approval.ApprovalService.Filter;
import com.agent.manage.approval.ApprovalService.Page;
import com.agent.manage.approval.ApprovalService.Scope;
import com.agent.manage.approval.ApprovalService.Statistics;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.annotation.JsonDeserialize;

/** 审批中心跨角色显示摘要，正文和所有决策必须声明审批所属角色。 */
@RestController
@RequestMapping("/api/approvals")
public class ApprovalController {
    private final ApprovalService approvals;

    public ApprovalController(ApprovalService approvals) {
        this.approvals = approvals;
    }

    /** 只接收用户实际查看的版本，正文和文件目标从服务端已保存的快照取得。 */
    public record Decision(@NotNull @Positive @JsonDeserialize(using = ApprovalVersionDeserializer.class) Integer version) {
        /** 不得静默忽略本次决策夹带的新正文或目标。调整范围应创建新版本后再确认。 */
        @JsonAnySetter
        public void rejectExtraField(String field, Object value) {
            throw new IllegalArgumentException("审批决定仅允许提交版本号");
        }
    }

    public record Approval(@NotNull @Positive @JsonDeserialize(using = ApprovalVersionDeserializer.class) Integer version,
                           Object autoContinue) {
        @JsonAnySetter
        public void rejectExtraField(String field, Object value) {
            throw new IllegalArgumentException("只允许提交版本和是否继续");
        }
    }

    @GetMapping
    public Page list(@ModelAttribute Filter filter, @RequestParam(defaultValue = "1") int page,
                     @RequestParam(defaultValue = "20") int pageSize) {
        return approvals.list(filter, page, pageSize);
    }

    @GetMapping("/statistics")
    public Statistics statistics(@ModelAttribute Filter filter) {
        return approvals.statistics(filter);
    }

    @GetMapping("/{id}")
    public Detail detail(@RequestHeader("X-Agent-Id") String agent, @PathVariable String id) {
        return approvals.detail(agent, id);
    }

    @PostMapping("/{id}/approve")
    public Detail approve(@RequestHeader("X-Agent-Id") String agent, @PathVariable String id,
                          @RequestHeader(value = "X-Skill-Review", required = false) String review,
                          @Valid @RequestBody Approval input) {
        if (input.autoContinue() != null && !(input.autoContinue() instanceof Boolean)) {
            throw new com.agent.manage.common.ApiException(400, "BAD_REQUEST", "autoContinue 仅接受布尔值");
        }
        return approvals.approve(agent, id, input.version(), (Boolean) input.autoContinue(), "1".equals(review));
    }

    @PostMapping("/{id}/reject")
    public Detail reject(@RequestHeader("X-Agent-Id") String agent, @PathVariable String id,
                         @RequestHeader(value = "X-Skill-Review", required = false) String review,
                         @Valid @RequestBody Decision input) {
        return approvals.reject(agent, id, input.version(), "1".equals(review));
    }

    @PutMapping("/{id}/scope")
    public Detail revise(@RequestHeader("X-Agent-Id") String agent, @PathVariable String id,
                         @Valid @RequestBody Scope scope) {
        return approvals.revise(agent, id, scope);
    }
}
