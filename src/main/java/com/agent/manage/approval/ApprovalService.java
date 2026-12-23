package com.agent.manage.approval;

import com.agent.manage.artifact.ArtifactService;
import com.agent.manage.common.ApiException;
import com.agent.manage.common.DeliveryFinished;
import com.agent.manage.common.Events;
import com.agent.manage.common.SafeLog;
import com.agent.manage.notification.NotificationService;
import com.agent.manage.task.TaskStore.Task;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.DataClassRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** 审批只授权当前任务、当前版本的一份文件。领取和结算各用短事务，文件操作在事务外执行。 */
@Service
public class ApprovalService {
    private static final Logger LOG = LoggerFactory.getLogger(ApprovalService.class);
    private static final Set<String> STATUSES = Set.of("PENDING", "APPROVED", "REJECTED", "SUPERSEDED", "CANCELLED");
    private static final String FROM = """
         FROM approval_request r JOIN task t ON t.id=r.task_id
         JOIN agent a ON a.id=t.agent_id
        """;
    private static final String SELECT = """
        SELECT r.id, r.task_id, t.agent_id, t.conversation_id, r.version, r.status, t.status AS task_status,
               r.delivery_type, r.file_name, r.size_bytes, r.sha256, r.created_at, r.decided_at
        """;
    private static final DataClassRowMapper<Item> ITEM = new DataClassRowMapper<>(Item.class);
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ArtifactService artifacts;
    private final NotificationService notifications;
    private final Events events;
    private final ApplicationEventPublisher publisher;

    public ApprovalService(JdbcTemplate jdbc, TransactionTemplate transactions, ArtifactService artifacts,
                           NotificationService notifications, Events events, ApplicationEventPublisher publisher) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.artifacts = artifacts;
        this.notifications = notifications;
        this.events = events;
        this.publisher = publisher;
    }

    public record Filter(String agentId, String taskId, String status) {
    }

    public record Scope(@NotNull @Positive @JsonDeserialize(using = ApprovalVersionDeserializer.class) Integer version,
                        @NotBlank String deliveryType,
                        @NotBlank @Size(max = 120) String fileName, @Size(max = 32000) String content) {
    }

    public record Item(String id, String taskId, String agentId, String conversationId, int version,
                       String status, String taskStatus, String deliveryType, String fileName, long sizeBytes,
                       String sha256, long createdAt, Long decidedAt) {
    }

    public record Page(List<Item> items, int page, int pageSize, long total) {
    }

    public record Statistics(long total, long pending, long approved, long rejected, long superseded, long cancelled) {
    }

    public record Operation(String id, String taskId, String approvalId, String action, String result, long createdAt) {
    }

    public record Detail(@JsonUnwrapped Item item, String content, String relativePath, String action, String impact,
                         String verification, String artifactId, String errorCode, List<Operation> operations) {
    }

    /** 列表保留历史审批版本，只返回摘要，必须按角色查看正文。 */
    public Page list(Filter filter, int page, int pageSize) {
        if (page < 1 || pageSize < 1 || pageSize > 100) {
            throw new ApiException(400, "BAD_REQUEST", "页码从 1 开始，每页可查询 1 到 100 条审批");
        }
        List<Object> args = new ArrayList<>();
        String where = where(filter, args);
        return transactions.execute(tx -> {
            long total = jdbc.queryForObject("SELECT count(*)" + FROM + where, Long.class, args.toArray());
            args.add(pageSize);
            args.add((long) (page - 1) * pageSize);
            List<Item> items = jdbc.query(SELECT + FROM + where + " ORDER BY r.created_at DESC,r.rowid DESC LIMIT ? OFFSET ?",
                ITEM, args.toArray());
            return new Page(items, page, pageSize, total);
        });
    }

    /** 审批决策与执行结果分开统计，已批准不代表文件已保存。 */
    public Statistics statistics(Filter filter) {
        List<Object> args = new ArrayList<>();
        String where = where(filter, args);
        return jdbc.queryForObject("""
            SELECT count(*) AS total, count(*) FILTER (WHERE r.status='PENDING') AS pending,
                   count(*) FILTER (WHERE r.status='APPROVED') AS approved,
                   count(*) FILTER (WHERE r.status='REJECTED') AS rejected,
                   count(*) FILTER (WHERE r.status='SUPERSEDED') AS superseded,
                   count(*) FILTER (WHERE r.status='CANCELLED') AS cancelled
            """ + FROM + where, new DataClassRowMapper<>(Statistics.class), args.toArray());
    }

    private String where(Filter filter, List<Object> args) {
        String where = " WHERE a.deleted_at IS NULL";
        if (StringUtils.hasText(filter.agentId())) {
            where += " AND t.agent_id=?";
            args.add(filter.agentId());
        }
        if (StringUtils.hasText(filter.taskId())) {
            where += " AND r.task_id=?";
            args.add(filter.taskId());
        }
        if (filter.status() != null) {
            if (!STATUSES.contains(filter.status())) {
                throw new ApiException(400, "BAD_REQUEST", "审批状态无效");
            }
            where += " AND r.status=?";
            args.add(filter.status());
        }
        return where;
    }

    /** 详情和任务结果都显示该任务全部版本的审计轨迹。 */
    public List<Operation> history(String agentId, String taskId) {
        return jdbc.query("""
            SELECT l.id, l.task_id, l.approval_id, l.action, l.result, l.created_at
            FROM operation_log l JOIN task t ON l.task_id=t.id JOIN agent a ON t.agent_id=a.id
            WHERE a.deleted_at IS NULL AND t.agent_id=? AND l.task_id=? ORDER BY l.id
            """, new DataClassRowMapper<>(Operation.class), agentId, taskId);
    }

    public Detail detail(String agent, String id) {
        return transactions.execute(tx -> {
            Request request = get(agent, id);
            Item item = request.item();
            return new Detail(item, request.content(), ArtifactService.relativePath(agent, item.taskId(), item.fileName()),
                "SAVE_TEXT_FILE", "仅新增一份文件，禁止覆盖已有文件。", "保存后核对文件大小和 SHA-256 内容摘要。",
                request.artifactId(), request.errorCode(), history(agent, item.taskId()));
        });
    }

    private record Request(Item item, String content, String artifactId, String errorCode) {
    }

    private Request get(String agent, String id) {
        return jdbc.query(SELECT + ", r.content, t.error_code, f.id AS artifact_id" + FROM + """
            LEFT JOIN task_artifact f ON f.approval_id=r.id
            WHERE t.agent_id=? AND r.id=? AND a.deleted_at IS NULL
            """, (rs, n) -> new Request(ITEM.mapRow(rs, n), rs.getString("content"), rs.getString("artifact_id"),
                rs.getString("error_code")), agent, id).stream().findFirst()
            .orElseThrow(() -> new ApiException(404, "APPROVAL_NOT_FOUND", "审批不存在或不属于当前角色"));
    }

    /** 与模型最终文本和任务状态一同提交。保存完整快照，后续调整交付内容不会改写原始对话。 */
    public void request(Task task, String output) {
        transactions.executeWithoutResult(tx -> create(task, 1, output));
    }

    private String create(Task task, int version, String content) {
        String id = UUID.randomUUID().toString();
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        jdbc.update("""
            INSERT INTO approval_request(id,task_id,version,status,delivery_type,file_name,content,size_bytes,sha256,created_at)
            VALUES (?,?,?,'PENDING',?,?,?,?,?,?)
            """, id, task.id(), version, task.deliveryType(), task.fileName(), content, bytes.length,
            ArtifactService.digest(bytes), System.currentTimeMillis());
        audit(task.id(), id, "REQUEST", "PENDING");
        notifications.task(task.id(), "WAITING_APPROVAL", id, null);
        changed("approval.created", task, id, version, "PENDING");
        emit("task.waiting_approval", task);
        return id;
    }

    /** 换文件名、格式或正文均要求创建新审批，旧的 ID 和版本不可授权新内容。 */
    public Detail revise(String agent, String id, Scope scope) {
        String name = ArtifactService.validate(scope.deliveryType(), scope.fileName());
        String next = transactions.execute(tx -> {
            Request request = get(agent, id);
            Item item = request.item();
            checkVersion(item, scope.version());
            String content = scope.content() == null ? request.content() : scope.content();
            if (!StringUtils.hasText(content) || !StandardCharsets.UTF_8.newEncoder().canEncode(content)) {
                throw new ApiException(400, "BAD_REQUEST", "文件内容须为有效的非空文本");
            }
            if (name.equals(item.fileName()) && scope.deliveryType().equals(item.deliveryType())
                && content.equals(request.content())) {
                throw new ApiException(409, "APPROVAL_UNCHANGED", "审批范围未变化");
            }
            decide(item, "SUPERSEDED", "REVISE");
            requireChanged(jdbc.update("""
                UPDATE task SET delivery_type=?,file_name=? WHERE id=? AND agent_id=? AND status='WAITING_APPROVAL'
                """, scope.deliveryType(), name, item.taskId(), agent));
            return create(task(item.taskId()), item.version() + 1, content);
        });
        return detail(agent, next);
    }

    /** 仅成功领取的一方执行一次。相同版本并发重复批准返回当前结果，不再次触碰文件。 */
    public Detail approve(String agent, String id, int version) {
        // 必须先独立提交领取事务。外层事务回滚无法撤销已经写出的文件。
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("文件审批必须在外层事务之外调用");
        }
        Request claim = transactions.execute(tx -> {
            Request request = get(agent, id);
            Item item = request.item();
            checkVersion(item, version);
            if ("APPROVED".equals(item.status())) {
                return null;
            }
            byte[] bytes = request.content().getBytes(StandardCharsets.UTF_8);
            if (bytes.length != item.sizeBytes() || !ArtifactService.digest(bytes).equals(item.sha256())) {
                throw new ApiException(409, "APPROVAL_SCOPE_CHANGED", "审批内容校验失败，请重新核对范围");
            }
            ArtifactService.validate(item.deliveryType(), item.fileName());
            decide(item, "APPROVED", "APPROVE");
            requireChanged(jdbc.update("""
                UPDATE task SET status='SAVING' WHERE id=? AND agent_id=? AND conversation_id=?
                AND status='WAITING_APPROVAL' AND delivery_type=? AND file_name=?
                AND EXISTS (SELECT 1 FROM agent WHERE id=task.agent_id AND deleted_at IS NULL AND enabled=1)
                AND EXISTS (SELECT 1 FROM conversation WHERE id=task.conversation_id AND archived_at IS NULL)
                """, item.taskId(), agent, item.conversationId(), item.deliveryType(), item.fileName()));
            emit("task.saving", task(item.taskId()));
            return request;
        });
        if (claim != null) {
            save(claim);
        }
        return detail(agent, id);
    }

    private void save(Request request) {
        Item item = request.item();
        String status = "COMPLETED";
        String code = null;
        try {
            artifacts.save(item.agentId(), item.taskId(), item.fileName(), request.content().getBytes(StandardCharsets.UTF_8));
        } catch (RuntimeException failure) {
            code = failure instanceof ApiException known ? known.code() : "WRITE_UNCERTAIN";
            status = "WRITE_UNCERTAIN".equals(code) ? "PENDING_REVIEW" : "FAILED";
            SafeLog.error(LOG, "审批后保存异常 taskId=" + item.taskId() + " approvalId=" + item.id(), failure);
        }
        finish(item, status, code, "SAVE");
    }

    /** 服务中断时可能已经写入文件，只核对结果，不自动重写。 */
    public void recover() {
        List<Item> pending = jdbc.query(SELECT + FROM + """
            WHERE a.deleted_at IS NULL AND t.status='SAVING' AND r.status='APPROVED'
            """, ITEM);
        for (Item item : pending) {
            boolean saved = artifacts.matches(item.agentId(), item.taskId(), item.fileName(), item.sizeBytes(), item.sha256());
            finish(item, saved ? "COMPLETED" : "PENDING_REVIEW", saved ? null : "SERVICE_RESTART", "RECOVER");
        }
    }

    /** 产物、终态和站内提醒必须同时存在，核对不确定时不生成可下载记录。 */
    private void finish(Item item, String status, String code, String action) {
        transactions.executeWithoutResult(tx -> {
            long now = System.currentTimeMillis();
            requireChanged(jdbc.update("""
                UPDATE task SET status=?,error_code=?,finished_at=? WHERE id=? AND agent_id=? AND status='SAVING'
                """, status, code, now, item.taskId(), item.agentId()));
            String artifactId = null;
            if ("COMPLETED".equals(status)) {
                artifactId = UUID.randomUUID().toString();
                jdbc.update("""
                    INSERT INTO task_artifact(id,task_id,approval_id,file_name,size_bytes,sha256,created_at)
                    VALUES (?,?,?,?,?,?,?)
                    """, artifactId, item.taskId(), item.id(), item.fileName(), item.sizeBytes(), item.sha256(), now);
                emit("artifact.created", Map.of("agentId", item.agentId(), "conversationId", item.conversationId(),
                    "taskId", item.taskId(), "artifactId", artifactId));
            }
            audit(item.taskId(), item.id(), action, code == null ? status : code);
            notifyResult(item, status, artifactId);
        });
        if (!"RECOVER".equals(action)) {
            publisher.publishEvent(new DeliveryFinished(item.agentId(), item.taskId()));
        }
    }

    public Detail reject(String agent, String id, int version) {
        boolean rejected = Boolean.TRUE.equals(transactions.execute(tx -> {
            Item item = get(agent, id).item();
            checkVersion(item, version);
            if ("REJECTED".equals(item.status())) {
                return false;
            }
            close(item, "REJECTED", "REJECT", "APPROVAL_REJECTED");
            return true;
        }));
        Detail result = detail(agent, id);
        if (rejected) {
            publisher.publishEvent(new DeliveryFinished(agent, result.item().taskId()));
        }
        return result;
    }

    /** 等待期间取消任务时，同一事务内使待审批记录失效。 */
    public void cancel(String agent, String taskId) {
        transactions.executeWithoutResult(tx -> {
            Item item = jdbc.query(SELECT + FROM + """
                WHERE a.deleted_at IS NULL AND t.agent_id=? AND r.task_id=? AND r.status='PENDING'
                """, ITEM, agent, taskId).stream().findFirst().orElseThrow(ApprovalService::conflict);
            close(item, "CANCELLED", "CANCEL", null);
        });
        publisher.publishEvent(new DeliveryFinished(agent, taskId));
    }

    private void close(Item item, String status, String action, String code) {
        decide(item, status, action);
        requireChanged(jdbc.update("""
            UPDATE task SET status='CANCELLED',error_code=?,finished_at=?
            WHERE id=? AND agent_id=? AND status='WAITING_APPROVAL'
            """, code, System.currentTimeMillis(), item.taskId(), item.agentId()));
        notifyResult(item, "CANCELLED", null);
    }

    private void notifyResult(Item item, String status, String artifactId) {
        jdbc.update("UPDATE conversation SET updated_at=? WHERE id=? AND agent_id=?",
            System.currentTimeMillis(), item.conversationId(), item.agentId());
        notifications.task(item.taskId(), status, item.id(), artifactId);
    }

    private void checkVersion(Item item, int version) {
        if (item.version() != version) {
            throw new ApiException(409, "APPROVAL_VERSION_MISMATCH", "审批版本不匹配，请重新核对");
        }
    }

    /** 决策、范围修改和取消竞争相同的单次领取条件，后到请求不能覆盖已有结论。 */
    private void decide(Item item, String status, String action) {
        requireChanged(jdbc.update("""
            UPDATE approval_request SET status=?,decided_at=? WHERE id=? AND task_id=? AND version=? AND status='PENDING'
            """, status, System.currentTimeMillis(), item.id(), item.taskId(), item.version()));
        audit(item.taskId(), item.id(), action, status);
        changed("approval.updated", task(item.taskId()), item.id(), item.version(), status);
    }

    private Task task(String id) {
        return jdbc.queryForObject("SELECT * FROM task WHERE id=?", new DataClassRowMapper<>(Task.class), id);
    }

    private void requireChanged(int rows) {
        if (rows != 1) {
            throw conflict();
        }
    }

    private static ApiException conflict() {
        return new ApiException(409, "APPROVAL_CLOSED", "审批已失效或任务状态已变更，请刷新后核对");
    }

    private void audit(String taskId, String approvalId, String action, String result) {
        jdbc.update("INSERT INTO operation_log(task_id,approval_id,action,result,created_at) VALUES (?,?,?,?,?)",
            taskId, approvalId, action, result, System.currentTimeMillis());
        LOG.info("审批操作 taskId={} approvalId={} action={} result={}", taskId, approvalId, action, result);
    }

    private void changed(String event, Task task, String id, int version, String status) {
        emit(event, Map.of("agentId", task.agentId(), "conversationId", task.conversationId(), "taskId", task.id(),
            "approvalId", id, "version", version, "status", status));
    }

    /** 等外层任务事务提交之后广播，回滚时前端不会收到虚假的审批或产物。 */
    private void emit(String event, Object payload) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                events.send(event, payload);
            }
        });
    }
}
