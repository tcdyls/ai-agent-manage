package com.agent.manage.conversation;

import com.agent.manage.common.Events;
import com.agent.manage.model.ModelService;
import com.agent.manage.project.ProjectService;
import org.springframework.transaction.support.TransactionTemplate;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** 会话列表和历史消息按角色隔离。 */
@RestController
@RequestMapping("/api")
public class ConversationController {
    private final ConversationService conversations;
    private final Events events;

    private final ModelService models;
    private final ProjectService projects;
    private final TransactionTemplate transactions;

    public ConversationController(ConversationService conversations, Events events, ModelService models,
                                  ProjectService projects, TransactionTemplate transactions) {
        this.models = models;
        this.projects = projects;
        this.transactions = transactions;
        this.conversations = conversations;
        this.events = events;
    }

    /** 仅接收显示用的标题，模型会话标识由后端管理。 */
    public record Title(@NotBlank @Size(max = 120) String title) {
    }

    public record Create(@NotBlank @Size(max = 120) String title, @Size(max = 64) String projectId,
                         @Size(max = 128) String model, @Size(max = 32) String reasoningEffort) {
    }

    /** 从最新会话开始翻页。 */
    @GetMapping("/agents/{agentId}/conversations")
    public List<ConversationService.Conversation> list(@PathVariable String agentId,
            @RequestParam(defaultValue = "false") boolean archived, @RequestParam(required = false) String projectId,
            @RequestParam(defaultValue = "50") @Min(1) @Max(100) int limit,
            @RequestParam(defaultValue = "0") @Min(0) int offset) {
        return conversations.list(agentId, archived, limit, offset, projectId);
    }

    /** 新建本地会话，无需先消耗套餐用量。 */
    @PostMapping("/agents/{agentId}/conversations")
    public ConversationService.Conversation create(@PathVariable String agentId,
            @Valid @RequestBody Create request) {
        boolean configured = request.model() != null || request.reasoningEffort() != null;
        if (configured) {
            models.preload();
        }
        return updated(transactions.execute(tx -> {
            if (request.projectId() != null) {
                projects.require(request.projectId());
                projects.touch(request.projectId());
            }
            var created = conversations.create(agentId, request.title(), request.projectId());
            if (configured) {
                models.setConversation(agentId, created.id(), request.model(), request.reasoningEffort());
            }
            return created;
        }));
    }

    /** 更新本地会话标题，不切换底层模型线程。 */
    @PutMapping("/conversations/{id}/title")
    public ConversationService.Conversation rename(@PathVariable String id,
            @RequestHeader("X-Agent-Id") String agentId, @Valid @RequestBody Title request) {
        return updated(conversations.rename(agentId, id, request.title()));
    }

    /** 归档后从默认列表隐藏，仍可回看原消息。 */
    @PostMapping("/conversations/{id}/archive")
    public ConversationService.Conversation archive(@PathVariable String id,
            @RequestHeader("X-Agent-Id") String agentId) {
        return updated(conversations.archive(agentId, id, true));
    }

    /** 恢复归档记录，不自动启动任务。 */
    @PostMapping("/conversations/{id}/unarchive")
    public ConversationService.Conversation unarchive(@PathVariable String id,
            @RequestHeader("X-Agent-Id") String agentId) {
        return updated(conversations.archive(agentId, id, false));
    }

    /** 仅在本次事务成功返回后通知页面刷新标题、归档状态或新会话。 */
    private ConversationService.Conversation updated(ConversationService.Conversation saved) {
        events.send("conversation.updated", Map.of("agentId", saved.agentId(), "conversationId", saved.id()));
        return saved;
    }

    /** 不含角色路径的接口由请求头声明当前角色，后端再核验会话归属。 */
    @GetMapping("/conversations/{id}/messages")
    public List<ConversationService.Message> messages(@PathVariable String id,
            @RequestHeader("X-Agent-Id") String agentId,
            @RequestParam(defaultValue = "50") @Min(1) @Max(100) int limit,
            @RequestParam(defaultValue = "0") @Min(0) long afterId) {
        return conversations.messages(agentId, id, limit, afterId);
    }
}
