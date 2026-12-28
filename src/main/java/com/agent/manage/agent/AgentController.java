package com.agent.manage.agent;

import com.agent.manage.codex.CodexEngine;
import com.agent.manage.common.Events;
import com.agent.manage.skill.SkillCleanup;
import com.agent.manage.skill.SkillService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** 先提交角色事务，再发送更新事件、回收进程，避免持有数据库连接等待进程退出。 */
@RestController
@RequestMapping("/api/agents")
public class AgentController {
    private final AgentService agents;
    private final Events events;
    private final CodexEngine engine;
    private final SkillCleanup cleanup;
    private final SkillService catalog;

    public AgentController(AgentService agents, Events events, CodexEngine engine, SkillCleanup cleanup,
                           SkillService catalog) {
        this.cleanup = cleanup;
        this.catalog = catalog;
        this.agents = agents;
        this.events = events;
        this.engine = engine;
    }

    /** 按名称或描述关键词、当前状态、是否启用筛选，默认返回全部未删除角色。 */
    @GetMapping
    public List<AgentService.Agent> list(@RequestParam(required = false) @Size(max = 512) String keyword,
            @RequestParam(required = false) @Pattern(regexp = "IDLE|QUEUED|RUNNING|INTERRUPTING|WAITING_APPROVAL|SAVING|DISABLED") String status,
            @RequestParam(required = false) Boolean enabled) {
        return agents.list(keyword, status, enabled);
    }

    /** 创建独立角色，通知只传资源标识，不广播提示词。 */
    @PostMapping
    public AgentService.Agent create(@Valid @RequestBody AgentService.Create input) {
        AgentService.Agent agent = agents.create(input);
        events.send("agent.created", Map.of("agentId", agent.id()));
        return agent;
    }

    /** 查询单个角色的设定。 */
    @GetMapping("/{agentId}")
    public AgentService.Agent get(@PathVariable String agentId) {
        return agents.get(agentId);
    }

    /** 全量更新可编辑的角色资料。 */
    @PutMapping("/{agentId}")
    public AgentService.Agent update(@PathVariable String agentId, @Valid @RequestBody AgentService.Profile profile) {
        AgentService.Agent agent = agents.update(agentId, profile);
        events.send("agent.updated", Map.of("agentId", agent.id()));
        return agent;
    }

    /** 恢复角色接收新任务的能力，保留原会话及资料。 */
    @PostMapping("/{agentId}/enable")
    public AgentService.Agent enable(@PathVariable String agentId) {
        AgentService.Agent agent = agents.setEnabled(agentId, true);
        events.send("agent.enabled", Map.of("agentId", agentId));
        return agent;
    }

    /** 停用空闲角色，不影响其他角色。 */
    @PostMapping("/{agentId}/disable")
    public AgentService.Agent disable(@PathVariable String agentId) {
        AgentService.Agent agent = agents.setEnabled(agentId, false);
        events.send("agent.disabled", Map.of("agentId", agentId));
        engine.closeIdle(agentId);
        return agent;
    }

    /** 返回用户确认所需的影响范围与单次确认标识。 */
    @PostMapping("/{agentId}/deletion-preview")
    public AgentService.DeletionPreview preview(@PathVariable String agentId) {
        return agents.preview(agentId);
    }

    /** 角色逻辑删除后清理专属托管目录。即使清理失败，也必须让客户端刷新并关闭角色进程。 */
    @DeleteMapping("/{agentId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable String agentId, @RequestHeader("X-Deletion-Token") String token,
                       @RequestHeader(value="X-Skill-Review", required=false) String review) {
        String cleanupId;
        synchronized (catalog) {
            cleanupId = agents.delete(agentId, token, "1".equals(review), cleanup);
        }
        events.send("agent.deleted", Map.of("agentId", agentId));
        events.send("notification.count.changed", Map.of("refresh", true));
        engine.closeIdle(agentId);
        cleanup.complete(cleanupId, agentId);
    }
}
