package com.agent.manage.handoff;

import com.agent.manage.agent.AgentService;
import com.agent.manage.artifact.ArtifactService;
import com.agent.manage.common.ApiException;
import com.agent.manage.conversation.ConversationService;
import com.agent.manage.notification.NotificationService;
import com.agent.manage.task.TaskService;
import com.agent.manage.task.TaskStore;
import com.agent.manage.model.ModelService.Selection;
import com.agent.manage.task.TaskStore.Task;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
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

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** 交接只复制已确认的材料，不转让源线程、文件读取权或任何操作审批。 */
@Service
public class HandoffService {
    private static final Logger LOG = LoggerFactory.getLogger(HandoffService.class);
    private static final long PREVIEW_TTL = Duration.ofMinutes(5).toMillis();
    private static final String FROM = """
         FROM task_handoff h JOIN task s ON s.id=h.source_task_id JOIN agent a ON a.id=s.agent_id
         JOIN task t ON t.id=h.target_task_id JOIN agent b ON b.id=t.agent_id
         WHERE (a.deleted_at IS NULL OR b.deleted_at IS NULL)
        """;
    // 一方删除不收回已交接材料，但不能再从另一方的历史记录跳转到已隐藏的资源。
    private static final String SELECT = """
        SELECT h.id, CASE WHEN a.deleted_at IS NULL THEN a.id END source_agent_id,
               CASE WHEN a.deleted_at IS NULL THEN s.id END source_task_id,
               CASE WHEN b.deleted_at IS NULL THEN b.id END target_agent_id,
               CASE WHEN b.deleted_at IS NULL THEN t.conversation_id END target_conversation_id,
               CASE WHEN b.deleted_at IS NULL THEN t.id END target_task_id,
               CASE WHEN b.deleted_at IS NULL THEN t.status END target_task_status,
               CASE WHEN h.artifact_id IS NULL THEN 'SUMMARY' ELSE 'ARTIFACT' END handoff_type,
               h.delivery_type,h.file_name,h.created_at,h.confirmed_at
        """;
    private static final DataClassRowMapper<Item> MAPPER = new DataClassRowMapper<>(Item.class);
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final AgentService agents;
    private final ConversationService conversations;
    private final TaskStore store;
    private final TaskService tasks;
    private final ArtifactService artifacts;
    private final NotificationService notifications;
    private final Clock clock;
    /** 每个源任务只保留最新一次预览，重启后未确认的预览自然失效。 */
    private final Map<String, Preview> previews = new ConcurrentHashMap<>();

    public HandoffService(JdbcTemplate jdbc, TransactionTemplate transactions, AgentService agents,
                          ConversationService conversations, TaskStore store, @Lazy TaskService tasks,
                          ArtifactService artifacts, NotificationService notifications, Optional<Clock> clock) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.agents = agents;
        this.conversations = conversations;
        this.store = store;
        this.tasks = tasks;
        this.artifacts = artifacts;
        this.notifications = notifications;
        this.clock = clock.orElseGet(Clock::systemUTC);
    }

    public record Request(@NotBlank String targetAgentId, @NotBlank @Size(max = 32000) String instruction,
                          @NotBlank @Pattern(regexp = "SUMMARY|ARTIFACT") String handoffType,
                          @Size(max = 32000) String summary, String artifactId, String deliveryType, String fileName) {
        @JsonAnySetter
        public void rejectExtraField(String field, Object value) {
            throw new IllegalArgumentException("交接范围包含不支持的字段");
        }
    }

    public record Preview(String handoffId, String sourceAgentId, String sourceTaskId, String targetAgentId,
                          String instruction, String handoffType, String artifactId, String content, int sizeBytes,
                          String sha256, String deliveryType, String fileName, String impact, long createdAt,
                          long expiresAt) {
    }

    public record Item(String id, String sourceAgentId, String sourceTaskId, String targetAgentId,
                       String targetConversationId, String targetTaskId, String targetTaskStatus, String handoffType,
                       String deliveryType, String fileName, long createdAt, long confirmedAt) {
    }

    public record Detail(@JsonUnwrapped Item item, String instruction, String sha256, String content, String artifactId) {
    }

    public record Page(List<Item> items, int page, int pageSize, long total) {
    }

    /** 预览不创建会话、持久化材料或请求模型。 */
    @Transactional(readOnly = true)
    public Preview preview(String agent, String taskId, Request input) {
        requireParticipants(agent, taskId, input.targetAgentId());
        String delivery = input.deliveryType() == null ? "TEXT" : input.deliveryType();
        String impact = "仅将本次指令与指定材料交给目标角色，创建新会话和任务，可能消耗模型用量。";
        if ("TEXT".equals(delivery)) {
            if (input.fileName() != null) {
                throw new ApiException(400, "INVALID_FILE_NAME", "纯文本任务不接受文件名");
            }
            impact += "目标任务仅返回文本。";
        } else {
            ArtifactService.validate(delivery, input.fileName());
            impact += "目标任务保存文件前须独立审批。";
        }
        String content;
        if ("SUMMARY".equals(input.handoffType()) && input.artifactId() == null && StringUtils.hasText(input.summary())) {
            content = input.summary();
        } else if ("ARTIFACT".equals(input.handoffType()) && input.summary() == null && StringUtils.hasText(input.artifactId())) {
            content = artifact(agent, taskId, input.artifactId());
        } else {
            throw new ApiException(400, "BAD_REQUEST", "请选择指定摘要或已批准产物，不能同时提交");
        }
        if (content.length() + input.instruction().length() > 32000
            || !StandardCharsets.UTF_8.newEncoder().canEncode(content)
            || !StandardCharsets.UTF_8.newEncoder().canEncode(input.instruction())) {
            throw new ApiException(400, "BAD_REQUEST", "指令与材料须是有效文本，合计最多 32000 字符");
        }
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        long now = clock.millis();
        Preview preview = new Preview(UUID.randomUUID().toString(), agent, taskId, input.targetAgentId(),
            input.instruction(), input.handoffType(), input.artifactId(), content, bytes.length,
            ArtifactService.digest(bytes), delivery, input.fileName(), impact, now, now + PREVIEW_TTL);
        previews.values().removeIf(value -> value.expiresAt() <= now);
        previews.put(taskId, preview);
        return preview;
    }

    private void requireParticipants(String agent, String taskId, String target) {
        if (!"COMPLETED".equals(store.get(agent, taskId).status())) {
            throw new ApiException(409, "HANDOFF_NOT_READY", "仅已完成的任务可以交接");
        }
        if (agent.equals(target)) {
            throw new ApiException(400, "BAD_REQUEST", "目标角色不能与源角色相同");
        }
        agents.requireEnabled(agent);
        agents.requireEnabled(target);
    }

    /** 禁止借用同一角色其他任务的文件。下载服务一次读取并核验实际字节，不再按路径重新打开。 */
    private String artifact(String agent, String taskId, String artifactId) {
        boolean approved = jdbc.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM task_artifact f JOIN approval_request r
                ON r.id=f.approval_id AND r.task_id=f.task_id
                WHERE f.id=? AND f.task_id=? AND r.status='APPROVED'
                AND r.sha256=f.sha256 AND r.size_bytes=f.size_bytes AND r.file_name=f.file_name)
            """, Boolean.class, artifactId, taskId);
        if (!approved) {
            throw new ApiException(404, "ARTIFACT_NOT_FOUND", "未找到该任务已批准的产物");
        }
        byte[] bytes = artifacts.download(agent, artifactId).content();
        return new String(bytes, StandardCharsets.UTF_8);
    }

    /** 同一预览并发确认时只入队一次。重复请求优先返回已提交的记录，避免重启或授权失效后重复执行。 */
    public Detail confirm(String agent, String taskId, String id) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("交接确认必须在外层事务之外调用");
        }
        Preview preview = previews.get(taskId);
        if (preview == null || !preview.handoffId().equals(id) || !preview.sourceAgentId().equals(agent)) {
            return confirmed(agent, taskId, id);
        }
        synchronized (preview) {
            if (previews.get(taskId) != preview || expired(preview)) {
                return confirmed(agent, taskId, id);
            }
            long epoch = tasks.prepareDerived();
            Selection selected = tasks.derivedModel(preview.targetAgentId());
            Task task = transactions.execute(tx -> enqueue(preview, selected));
            previews.remove(taskId, preview);
            LOG.info("交接已入队 handoffId={} sourceTaskId={} targetTaskId={}", id, taskId, task.id());
            tasks.dispatchDerived(task, epoch);
            return detail(agent, id);
        }
    }

    private boolean expired(Preview preview) {
        return preview.expiresAt() <= clock.millis();
    }

    private Detail confirmed(String agent, String taskId, String id) {
        return find(id, " AND a.id=? AND a.deleted_at IS NULL AND s.id=?", agent, taskId)
            .orElseThrow(HandoffService::invalidPreview);
    }

    private static ApiException invalidPreview() {
        return new ApiException(409, "HANDOFF_PREVIEW_INVALID", "交接预览不存在、已过期或范围已改变，请重新预览");
    }

    /** 在同一事务中复核预览、保存目标任务与授权快照，失败时不会留下空会话或通知。 */
    private Task enqueue(Preview preview, Selection selected) {
        String sourceTask = preview.sourceTaskId();
        String target = preview.targetAgentId();
        requireParticipants(preview.sourceAgentId(), sourceTask, target);
        if (preview.artifactId() != null
            && !preview.content().equals(artifact(preview.sourceAgentId(), sourceTask, preview.artifactId()))) {
            throw invalidPreview();
        }
        if (previews.get(sourceTask) != preview || expired(preview)) {
            throw invalidPreview();
        }
        String conversation = conversations.create(target, "交接任务").id();
        Task task = store.enqueueDerived(target, conversation, preview.instruction(), preview.deliveryType(),
            preview.fileName(), "HANDOFF", preview.handoffId(), selected);
        jdbc.update("""
            INSERT INTO task_handoff(id,source_task_id,target_task_id,artifact_id,content,sha256,
                                     delivery_type,file_name,created_at,confirmed_at)
            VALUES (?,?,?,?,?,?,?,?,?,?)
            """, preview.handoffId(), sourceTask, task.id(), preview.artifactId(), preview.content(), preview.sha256(),
            preview.deliveryType(), preview.fileName(), preview.createdAt(), clock.millis());
        notifications.handoff(task);
        return task;
    }

    /** 只在目标任务执行时加载已授权的材料。目标任务可独立恢复，不回查源会话或原始文件。 */
    public String material(Task task) {
        if ("HANDOFF".equals(task.sourceType())) {
            return jdbc.query("""
                SELECT h.content FROM task_handoff h JOIN task t ON t.id=h.target_task_id
                JOIN agent a ON a.id=t.agent_id
                WHERE h.id=? AND t.id=? AND t.agent_id=? AND a.deleted_at IS NULL
                """, (rs, row) -> rs.getString(1), task.sourceId(), task.id(), task.agentId())
                .stream().findFirst().orElseThrow(HandoffService::missing);
        }
        throw missing();
    }

    private static ApiException missing() {
        return new ApiException(404, "HANDOFF_NOT_FOUND", "交接记录不存在或不属于当前角色");
    }

    public Detail detail(String agent, String id) {
        return find(id, " AND ((a.id=? AND a.deleted_at IS NULL) OR (b.id=? AND b.deleted_at IS NULL))", agent, agent)
            .orElseThrow(HandoffService::missing);
    }

    private Optional<Detail> find(String id, String filter, String agent, String other) {
        return jdbc.query(SELECT + """
            ,t.goal,h.sha256,h.content,CASE WHEN a.deleted_at IS NULL THEN h.artifact_id END artifact_id
            """ + FROM + " AND h.id=?" + filter, (rs, row) -> new Detail(MAPPER.mapRow(rs, row),
                rs.getString("goal"), rs.getString("sha256"), rs.getString("content"), rs.getString("artifact_id")),
            id, agent, other).stream().findFirst();
    }

    @Transactional(readOnly = true)
    public Page list(String sourceAgentId, String targetAgentId, int page, int pageSize) {
        List<Object> args = new ArrayList<>();
        String where = FROM;
        if (StringUtils.hasText(sourceAgentId)) {
            where += " AND a.id=? AND a.deleted_at IS NULL";
            args.add(sourceAgentId);
        }
        if (StringUtils.hasText(targetAgentId)) {
            where += " AND b.id=? AND b.deleted_at IS NULL";
            args.add(targetAgentId);
        }
        return page(where, args, page, pageSize);
    }

    @Transactional(readOnly = true)
    public Page related(String agent, String taskId, int page, int pageSize) {
        store.get(agent, taskId);
        return page(FROM + " AND (s.id=? OR t.id=?)", new ArrayList<>(List.of(taskId, taskId)), page, pageSize);
    }

    private Page page(String where, List<Object> args, int page, int pageSize) {
        if (page < 1 || pageSize < 1 || pageSize > 100) {
            throw new ApiException(400, "BAD_REQUEST", "页码从 1 开始，每页可查询 1 到 100 条交接记录");
        }
        long total = jdbc.queryForObject("SELECT count(*) " + where, Long.class, args.toArray());
        args.add(pageSize);
        args.add((long) (page - 1) * pageSize);
        return new Page(jdbc.query(SELECT + where + " ORDER BY h.confirmed_at DESC,h.rowid DESC LIMIT ? OFFSET ?",
            MAPPER, args.toArray()), page, pageSize, total);
    }
}
