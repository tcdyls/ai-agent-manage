package com.agent.manage.continuation;

import com.agent.manage.agent.AgentService;
import com.agent.manage.artifact.ArtifactService;
import com.agent.manage.artifact.ArtifactService.Artifact;
import com.agent.manage.common.ApiException;
import com.agent.manage.common.Events;
import com.agent.manage.common.SafeLog;
import com.agent.manage.conversation.ConversationService;
import com.agent.manage.task.TaskCheckpointService;
import com.agent.manage.task.TaskCheckpointService.Checkpoint;
import com.agent.manage.task.TaskService;
import com.agent.manage.task.TaskStore;
import com.agent.manage.model.ModelService.Selection;
import com.agent.manage.task.TaskStore.Task;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.DataClassRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** 同角色新会话只接收用户确认的进度材料，不恢复旧线程或复制旧消息。 */
@Service
public class ContinuationService {
    private static final Logger LOG = LoggerFactory.getLogger(ContinuationService.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final long PREVIEW_TTL = Duration.ofMinutes(5).toMillis();
    private static final Set<String> ALLOWED = Set.of("COMPLETED", "FAILED", "INTERRUPTED");
    private static final String SELECT = """
        SELECT c.id,s.agent_id,c.source_task_id,t.conversation_id AS target_conversation_id,
               c.target_task_id,t.status AS target_task_status,t.goal AS instruction,t.delivery_type,
               t.file_name,c.artifact_id,c.sha256,c.created_at,c.confirmed_at
        """;
    private static final String FROM = """
         FROM task_continuation c JOIN task s ON s.id=c.source_task_id
         JOIN task t ON t.id=c.target_task_id AND t.agent_id=s.agent_id AND t.source_id=c.id AND t.source_type='USER'
         JOIN agent a ON a.id=s.agent_id WHERE a.deleted_at IS NULL AND s.agent_id=?
        """;
    private static final DataClassRowMapper<Item> MAPPER = new DataClassRowMapper<>(Item.class);
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final AgentService agents;
    private final ConversationService conversations;
    private final TaskStore store;
    private final TaskService tasks;
    private final TaskCheckpointService checkpoints;
    private final Events events;
    private final Clock clock;
    /** 未确认的授权不落库，重复预览替换同一源任务上一次选择。 */
    private final Map<String, Draft> drafts = new ConcurrentHashMap<>();

    public ContinuationService(JdbcTemplate jdbc, TransactionTemplate transactions, AgentService agents,
                               ConversationService conversations, TaskStore store, @Lazy TaskService tasks,
                               TaskCheckpointService checkpoints, Events events, Optional<Clock> clock) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.agents = agents;
        this.conversations = conversations;
        this.store = store;
        this.tasks = tasks;
        this.checkpoints = checkpoints;
        this.events = events;
        this.clock = clock.orElseGet(Clock::systemUTC);
    }

    public record Request(@NotBlank @Size(max = 32000) String instruction,
                          @NotEmpty @Size(max = 6) List<@NotBlank String> include,
                          String artifactId, String deliveryType, String fileName) {
        @JsonAnySetter
        public void rejectExtraField(String field, Object value) {
            throw new IllegalArgumentException("续接请求包含不支持的字段");
        }
    }

    public record Preview(String continuationId, String agentId, String sourceTaskId, String sourceTaskStatus,
                          String instruction, List<String> include, String artifactId, String content,
                          int sizeBytes, String sha256, String deliveryType, String fileName, String impact,
                          long createdAt, long expiresAt) {
    }

    /** 回退到同会话较早进度时，连同实际进度来源一起复核。未选择的字段不会进入预览响应。 */
    private record Draft(Preview preview, Checkpoint checkpoint) {
    }

    public record Item(String id, String agentId, String sourceTaskId, String targetConversationId,
                       String targetTaskId, String targetTaskStatus, String instruction, String deliveryType,
                       String fileName, String artifactId, String sha256, long createdAt, long confirmedAt) {
    }

    public record Page(List<Item> items, int page, int pageSize, long total) {
    }

    /** 预览仅核对本地数据，不启动线程、发起授权或新建会话。 */
    @Transactional(readOnly = true)
    public Preview preview(String agent, String taskId, Request input) {
        Task task = store.get(agent, taskId);
        if (!ALLOWED.contains(task.status()) || "MONITOR".equals(task.sourceType())) {
            throw new ApiException(409, "CONTINUATION_NOT_READY", "仅已完成、失败或已中断的非监控任务可以续接");
        }
        agents.requireEnabled(agent);
        String delivery = input.deliveryType() == null ? "TEXT" : input.deliveryType();
        String impact = "将在当前角色下新建会话和任务，仅带入所选材料，可能消耗模型用量。";
        if ("TEXT".equals(delivery)) {
            if (input.fileName() != null) {
                throw new ApiException(400, "INVALID_FILE_NAME", "纯文本任务不接受文件名");
            }
            impact += "新任务仅返回文本。";
        } else {
            ArtifactService.validate(delivery, input.fileName());
            impact += "新任务保存文件前须独立审批。";
        }
        Checkpoint checkpoint = checkpoints.get(agent, taskId);
        String content = selected(input, checkpoint);
        if (content.length() + input.instruction().length() > 32000
            || !StandardCharsets.UTF_8.newEncoder().canEncode(input.instruction())
            || !StandardCharsets.UTF_8.newEncoder().canEncode(content)) {
            throw invalid("指令与续接材料须是有效文本，合计最多 32000 字符");
        }
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        long now = clock.millis();
        Preview preview = new Preview(UUID.randomUUID().toString(), agent, taskId, task.status(), input.instruction(),
            List.copyOf(input.include()), input.artifactId(), content, bytes.length, ArtifactService.digest(bytes),
            delivery, input.fileName(), impact, now, now + PREVIEW_TTL);
        drafts.values().removeIf(value -> value.preview().expiresAt() <= now);
        drafts.put(taskId, new Draft(preview, checkpoint));
        return preview;
    }

    /** 按用户选择的顺序生成可核对的 JSON，不接受客户端提供的历史正文。 */
    private String selected(Request request, Checkpoint checkpoint) {
        List<String> include = request.include();
        if (include == null || include.isEmpty() || include.stream().distinct().count() != include.size()) {
            throw invalid("请至少选择一项续接材料，且不能重复");
        }
        if (include.contains("ARTIFACT") ? !StringUtils.hasText(request.artifactId()) : request.artifactId() != null) {
            throw invalid("仅选择产物时须提供产物 ID");
        }
        Map<String, Object> data = new LinkedHashMap<>();
        for (String part : include) {
            switch (part) {
                case "GOAL" -> data.put("goal", checkpoint.goal());
                case "PROGRESS" -> data.put("progress", checkpoint.progress());
                case "COMPLETED_STEPS" -> data.put("completedSteps", checkpoint.completedSteps());
                case "PENDING_DECISIONS" -> data.put("pendingDecisions", checkpoint.pendingDecisions());
                case "NEXT_STEP" -> data.put("nextStep", checkpoint.nextStep());
                case "ARTIFACT" -> data.put("artifact", approvedContent(checkpoint, request.artifactId()));
                default -> throw invalid("续接材料类型无效");
            }
        }
        if (data.values().stream().anyMatch(value -> value == null || value instanceof List<?> list && list.isEmpty()
            || value instanceof String text && text.isBlank())) {
            throw invalid("所选材料为空，请核对任务进度后重新选择");
        }
        return JSON.writeValueAsString(data);
    }

    /** 进度服务已实时核验文件。仅使用同任务且摘要一致的已批准正文，避免再次打开文件。 */
    private String approvedContent(Checkpoint checkpoint, String id) {
        Artifact artifact = checkpoint.artifacts().stream().filter(item -> item.id().equals(id)
            && item.taskId().equals(checkpoint.taskId()) && item.agentId().equals(checkpoint.agentId()))
            .findFirst().orElseThrow(() -> new ApiException(404, "ARTIFACT_NOT_FOUND", "未找到源任务的产物"));
        if (!"VERIFIED".equals(artifact.integrity())) {
            throw new ApiException(409, "ARTIFACT_" + artifact.integrity(), "产物已丢失、变更或无法读取");
        }
        String text = jdbc.query("""
            SELECT content FROM approval_request WHERE id=? AND task_id=? AND status='APPROVED'
            AND sha256=? AND size_bytes=? AND file_name=?
            """, (rs, row) -> rs.getString(1), artifact.approvalId(), artifact.taskId(), artifact.sha256(),
            artifact.sizeBytes(), artifact.fileName()).stream().findFirst()
            .orElseThrow(() -> new ApiException(404, "ARTIFACT_NOT_FOUND", "未找到源任务已批准的产物"));
        if (!artifact.sha256().equals(ArtifactService.digest(text.getBytes(StandardCharsets.UTF_8)))) {
            throw new ApiException(409, "ARTIFACT_MODIFIED", "产物与已批准正文不符");
        }
        return text;
    }

    /** 同一预览仅创建一个任务，已确认记录优先复用，重启后也不会重复消费授权。 */
    public Item confirm(String agent, String taskId, String id) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("续接确认必须在外层事务之外调用");
        }
        store.get(agent, taskId);
        Draft draft = drafts.get(taskId);
        if (draft == null || !draft.preview().continuationId().equals(id)) {
            return confirmed(agent, taskId, id);
        }
        synchronized (draft) {
            if (drafts.get(taskId) != draft || draft.preview().expiresAt() <= clock.millis()) {
                return confirmed(agent, taskId, id);
            }
            long epoch = tasks.prepareDerived();
            Selection selected = tasks.derivedModel(agent);
            Task target = transactions.execute(tx -> enqueue(draft, selected));
            drafts.remove(taskId, draft);
            LOG.info("续接任务已入队 continuationId={} sourceTaskId={} targetTaskId={}", id, taskId, target.id());
            try {
                events.send("continuation.created", Map.of("agentId", agent, "continuationId", id,
                    "sourceTaskId", taskId, "conversationId", target.conversationId(), "taskId", target.id()));
            } catch (RuntimeException failure) {
                SafeLog.error(LOG, "续接事件推送异常 continuationId=" + id, failure);
            }
            tasks.dispatchDerived(target, epoch);
            return confirmed(agent, taskId, id);
        }
    }

    /** 在同一数据库事务内复核源状态与完整进度，再写入新会话、任务和一次性材料。 */
    private Task enqueue(Draft draft, Selection selected) {
        Preview preview = draft.preview();
        String agent = preview.agentId();
        String sourceId = preview.sourceTaskId();
        Task source = store.get(agent, sourceId);
        if (!source.status().equals(preview.sourceTaskStatus()) || "MONITOR".equals(source.sourceType())
            || !draft.checkpoint().equals(checkpoints.get(agent, sourceId))
            || drafts.get(sourceId) != draft || preview.expiresAt() <= clock.millis()) {
            drafts.remove(sourceId, draft);
            throw invalidPreview();
        }
        String conversation = conversations.create(agent, "续接任务").id();
        Task target = store.enqueueDerived(agent, conversation, preview.instruction(), preview.deliveryType(),
            preview.fileName(), "USER", preview.continuationId(), selected);
        jdbc.update("""
            INSERT INTO task_continuation(id,source_task_id,target_task_id,artifact_id,content,sha256,
                                          created_at,confirmed_at) VALUES (?,?,?,?,?,?,?,?)
            """, preview.continuationId(), sourceId, target.id(), preview.artifactId(), preview.content(),
            preview.sha256(), preview.createdAt(), clock.millis());
        return target;
    }

    private Item confirmed(String agent, String sourceTaskId, String id) {
        return jdbc.query(SELECT + FROM + " AND c.source_task_id=? AND c.id=?", MAPPER, agent, sourceTaskId, id)
            .stream().findFirst().orElseThrow(ContinuationService::invalidPreview);
    }

    /** 仅绑定的目标任务可取快照，不在同一会话后续新建的普通任务中自动附加。 */
    public String material(Task task) {
        if (!"USER".equals(task.sourceType()) || task.sourceId() == null) {
            throw new ApiException(404, "TASK_NOT_FOUND", "未找到对应续接任务");
        }
        return jdbc.query("SELECT c.content,c.sha256 " + FROM + " AND c.id=? AND t.id=?", (rs, row) -> {
            String content = rs.getString(1);
            if (!ArtifactService.digest(content.getBytes(StandardCharsets.UTF_8)).equals(rs.getString(2))) {
                throw new ApiException(409, "CONTINUATION_MATERIAL_INVALID", "续接材料校验失败");
            }
            return content;
        }, task.agentId(), task.sourceId(), task.id()).stream().findFirst()
            .orElseThrow(() -> new ApiException(404, "TASK_NOT_FOUND", "未找到对应续接任务"));
    }

    /** 跨会话展示本任务的直接来源及后续任务，不展开其他任务的正文。 */
    @Transactional(readOnly = true)
    public Page related(String agent, String taskId, int page, int pageSize) {
        store.get(agent, taskId);
        if (page < 1 || pageSize < 1 || pageSize > 100) {
            throw invalid("页码从 1 开始，每页可查询 1 到 100 条续接记录");
        }
        String where = FROM + " AND (c.source_task_id=? OR c.target_task_id=?)";
        long total = jdbc.queryForObject("SELECT count(*) " + where, Long.class, agent, taskId, taskId);
        List<Item> items = jdbc.query(SELECT + where + " ORDER BY c.confirmed_at DESC,c.rowid DESC LIMIT ? OFFSET ?",
            MAPPER, agent, taskId, taskId, pageSize, (page - 1L) * pageSize);
        return new Page(items, page, pageSize, total);
    }

    private static ApiException invalid(String message) {
        return new ApiException(400, "BAD_REQUEST", message);
    }

    private static ApiException invalidPreview() {
        return new ApiException(409, "CONTINUATION_PREVIEW_INVALID", "续接预览失效或进度已更新，请重新预览");
    }
}
