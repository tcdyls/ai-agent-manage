package com.agent.manage.approval;

import com.agent.manage.artifact.ArtifactService;
import com.agent.manage.common.ApiException;
import com.agent.manage.common.DeliveryFinished;
import com.agent.manage.common.Events;
import com.agent.manage.common.SafeLog;
import com.agent.manage.notification.NotificationService;
import com.agent.manage.task.TaskStore.Task;
import com.agent.manage.project.ProjectCommands;
import com.agent.manage.project.CommandExecutions;
import com.agent.manage.project.ProjectChanges;
import com.agent.manage.task.TaskSteps;
import com.agent.manage.skill.SkillApprovals;
import com.agent.manage.skill.SkillApprovals.Proposal;
import com.agent.manage.skill.SkillApprovals.Result;
import com.agent.manage.skill.SkillExecutions.Outcome;
import com.agent.manage.project.ProjectOperation;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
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

/** 一次决定只授权当前任务、当前版本的一项操作。领取和结算各用短事务，文件操作在事务外执行。 */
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
    private static final ObjectMapper JSON = new ObjectMapper();
    private ProjectChanges changes;
    private CommandExecutions executions;
    private TaskSteps steps;
    private SkillApprovals skills;

    @Autowired
    public void bindSkills(SkillApprovals skills) {
        this.skills = skills;
    }

    @Autowired
    public void bindProjects(ProjectChanges changes, CommandExecutions executions, TaskSteps steps) {
        this.changes = changes;
        this.executions = executions;
        this.steps = steps;
    }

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

    public record Filter(String agentId, String taskId, String status, String deliveryType) {
        public Filter(String agentId, String taskId, String status) {
            this(agentId, taskId, status, null);
        }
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
                         String verification, String artifactId, String errorCode, List<Operation> operations,
                         ProjectOperation projectOperation, ProjectCommands.Result executionResult,
                         Map<String,Object> skillChange, Map<String,Object> skillScript, Result skillResult) {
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
        if (filter.deliveryType() != null) {
            if (!Set.of("TEXT_FILE", "MARKDOWN_FILE", "PROJECT_FILE", "PROJECT_FILE_BATCH", "PROJECT_COMMAND",
                "SKILL_SCRIPT", "SKILL_CHANGE").contains(filter.deliveryType())) {
                throw new ApiException(400, "BAD_REQUEST", "审批类型无效");
            }
            where += " AND r.delivery_type=?";
            args.add(filter.deliveryType());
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
            if (skillAction(item)) {
                boolean script = "SKILL_SCRIPT".equals(item.deliveryType());
                var data = decode(request.content(), Proposal.class).payload();
                return new Detail(item, null, null, item.deliveryType(), (String) data.get("impact"),
                    null, null, request.errorCode(), history(agent, item.taskId()), null, null,
                    script ? null : data, script ? data : null,
                    request.result() == null ? null : decode(request.result(), Result.class));
            }
            if (projectAction(item)) {
                ProjectOperation op = decode(request.content(), ProjectOperation.class);
                return new Detail(item, null, op.change() == null ? null : op.change().path(), op.action(),
                    op.impact(), op.verification(), null, request.errorCode(), history(agent, item.taskId()), op,
                    request.result() == null ? null : decode(request.result(), ProjectCommands.Result.class), null, null, null);
            }
            return new Detail(item, request.content(), ArtifactService.relativePath(agent, item.taskId(), item.fileName()),
                "SAVE_TEXT_FILE", "仅新增一份文件，禁止覆盖已有文件。", "保存后核对文件大小和 SHA-256 内容摘要。",
                request.artifactId(), request.errorCode(), history(agent, item.taskId()), null, null, null, null, null);
        });
    }

    private record Request(Item item, String content, String artifactId, String errorCode, String result) {
    }

    private Request get(String agent, String id) {
        return jdbc.query(SELECT + ", r.content, CASE WHEN s.finished_at IS NOT NULL THEN s.error_code ELSE t.error_code END AS error_code,"
            + " f.id AS artifact_id, r.execution_result" + FROM + """
            LEFT JOIN task_step s ON s.approval_id=r.id
            LEFT JOIN task_artifact f ON f.approval_id=r.id
            WHERE t.agent_id=? AND r.id=? AND a.deleted_at IS NULL
            """, (rs, n) -> new Request(ITEM.mapRow(rs, n), rs.getString("content"), rs.getString("artifact_id"),
                rs.getString("error_code"), rs.getString("execution_result")), agent, id).stream().findFirst()
            .orElseThrow(() -> new ApiException(404, "APPROVAL_NOT_FOUND", "审批不存在或不属于当前角色"));
    }

    /** 与模型最终文本和任务状态一同提交。保存完整快照，后续调整交付内容不会改写原始对话。 */
    public void request(Task task, String output) {
        transactions.executeWithoutResult(tx -> create(task, 1, output));
    }

    private static boolean projectAction(Item item) {
        return Set.of("PROJECT_FILE", "PROJECT_FILE_BATCH", "PROJECT_COMMAND").contains(item.deliveryType());
    }

    private static boolean skillAction(Item item) {
        return "SKILL_SCRIPT".equals(item.deliveryType()) || "SKILL_CHANGE".equals(item.deliveryType());
    }

    /** 同轮项目操作与技能操作共用唯一的审批版本和执行步骤。 */
    public String requestSkill(Task task, Map<String,Object> proposal) {
        String content = encode(proposal);
        Proposal op = decode(content, Proposal.class);
        if (!"TEXT".equals(task.deliveryType()) || "MONITOR".equals(task.sourceType())
            || !Set.of("SKILL_CHANGE", "SKILL_SCRIPT").contains(op.kind())) {
            throw conflict();
        }
        int version = jdbc.queryForObject("SELECT COALESCE(MAX(version),0)+1 FROM approval_request WHERE task_id=?",
            Integer.class, task.id());
        String id = create(task, version, content, op.kind(), (String) op.payload().get("name"));
        skills.index(task, id, op);
        steps.register(task.id(), version, id, op.kind());
        return id;
    }

    private static String encode(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("无法保存项目操作快照", e);
        }
    }

    private static <T> T decode(String value, Class<T> type) {
        try {
            return JSON.readValue(value, type);
        } catch (java.io.IOException e) {
            SafeLog.error(LOG, "项目操作快照无法解析", e);
            throw new ApiException(409, "APPROVAL_SCOPE_CHANGED", "项目操作快照损坏");
        }
    }

    /** 只接收当前轮次产生的结构化提案，普通回复里的命令或代码块不会成为审批。 */
    public String requestProject(Task task, ProjectOperation operation) {
        if (!operation.projectId().equals(task.projectId()) || !"TEXT".equals(task.deliveryType())) {
            throw conflict();
        }
        int version = jdbc.queryForObject("SELECT COALESCE(MAX(version),0)+1 FROM approval_request WHERE task_id=?",
            Integer.class, task.id());
        String label = switch (operation.action()) {
            case "PROJECT_COMMAND" -> String.join(" ", operation.command().command().subList(0, 2));
            case "PROJECT_FILE_BATCH" -> "修改 " + operation.fileCount() + " 个文件";
            default -> operation.change().path();
        };
        String id = create(task, version, encode(operation), operation.action(), label);
        steps.register(task.id(), version, id, operation.action());
        if (operation.command() == null) {
            changes.register(id, operation);
            changed("project.changes.proposed", task, id, version, "PENDING");
        }
        return id;
    }

    private String create(Task task, int version, String content) {
        return create(task, version, content, task.deliveryType(), task.fileName());
    }

    private String create(Task task, int version, String content, String deliveryType, String fileName) {
        String id = UUID.randomUUID().toString();
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        jdbc.update("""
            INSERT INTO approval_request(id,task_id,version,status,delivery_type,file_name,content,size_bytes,sha256,created_at)
            VALUES (?,?,?,'PENDING',?,?,?,?,?,?)
            """, id, task.id(), version, deliveryType, fileName, content, bytes.length,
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
            if (projectAction(item) || skillAction(item)) {
                throw new ApiException(409, "APPROVAL_SCOPE_CHANGED", "项目和技能操作变更须重新提交任务并审批");
            }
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
        return approve(agent, id, version, false);
    }

    public Detail approve(String agent, String id, int version, boolean autoContinue) {
        return approve(agent, id, version, autoContinue, false);
    }

    public Detail approve(String agent, String id, int version, Boolean auto, boolean reviewed) {
        // 必须先独立提交领取事务。外层事务回滚无法撤销已经写出的文件。
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("文件审批必须在外层事务之外调用");
        }
        if (skillAction(get(agent, id).item())) {
            requireReview(reviewed);
            synchronized (skills.lock()) {
                return approveSkill(agent, id, version, auto);
            }
        }
        boolean autoContinue = Boolean.TRUE.equals(auto);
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
            if (projectAction(item)) {
                Task task = task(item.taskId());
                ProjectOperation op = decode(request.content(), ProjectOperation.class);
                if (!op.projectId().equals(task.projectId()) || !op.action().equals(item.deliveryType())
                    || !"TEXT".equals(task.deliveryType())) {
                    throw conflict();
                }
                steps.claim(task, version, id, op.action(), autoContinue);
                if (op.command() != null) {
                    executions.register(id, task.id(), op.command());
                }
                changed("task.step.started", task, id, version, "RUNNING");
            } else {
                if (autoContinue) {
                    throw new ApiException(400, "BAD_REQUEST", "文件交付不支持继续项目任务");
                }
                ArtifactService.validate(item.deliveryType(), item.fileName());
            }
            decide(item, "APPROVED", "APPROVE");
            requireChanged(jdbc.update("""
                UPDATE task SET status='SAVING' WHERE id=? AND agent_id=? AND conversation_id=?
                AND status='WAITING_APPROVAL' AND delivery_type=? AND file_name IS ?
                AND EXISTS (SELECT 1 FROM agent WHERE id=task.agent_id AND deleted_at IS NULL AND enabled=1)
                AND EXISTS (SELECT 1 FROM conversation WHERE id=task.conversation_id AND archived_at IS NULL)
                """, item.taskId(), agent, item.conversationId(),
                projectAction(item) ? "TEXT" : item.deliveryType(), projectAction(item) ? null : item.fileName()));
            emit("task.saving", task(item.taskId()));
            return request;
        });
        if (claim != null) {
            if (projectAction(claim.item())) {
                executeProject(claim);
            } else {
                save(claim);
            }
        }
        return detail(agent, id);
    }

    private static void requireReview(boolean reviewed) {
        if (!reviewed) {
            throw new ApiException(403, "SKILL_ACTION_DENIED", "请使用支持技能审批的客户端核对本次申请");
        }
    }

    /** 重放已批准的请求只读当前结果。核对在事务外进行，领取条件与拒绝、取消竞争。 */
    private Detail approveSkill(String agent, String id, int version, Boolean auto) {
        Request request = get(agent, id);
        Item item = request.item();
        checkVersion(item, version);
        boolean script = "SKILL_SCRIPT".equals(item.deliveryType());
        if (!script && auto != null) {
            throw new ApiException(400, "BAD_REQUEST", "技能修改不支持继续参数");
        }
        if ("APPROVED".equals(item.status())) {
            return detail(agent, id);
        }
        if (!"PENDING".equals(item.status()) || !"WAITING_APPROVAL".equals(item.taskStatus())) {
            throw conflict();
        }
        Task task = task(item.taskId());
        Proposal op;
        try {
            byte[] bytes = request.content().getBytes(StandardCharsets.UTF_8);
            if (bytes.length != item.sizeBytes() || !ArtifactService.digest(bytes).equals(item.sha256())) {
                throw conflict();
            }
            op = decode(request.content(), Proposal.class);
            if (!item.deliveryType().equals(op.kind())) {
                throw conflict();
            }
            skills.verify(task, id, op);
        } catch (ApiException ex) {
            SafeLog.error(LOG, "技能审批已失效 approvalId=" + id + " code=" + ex.code(), ex);
            // 此事务必须先提交，否则 409 会把已失效步骤重新留在等待审批中。
            transactions.executeWithoutResult(tx -> {
                decide(item, "SUPERSEDED", "INVALIDATE");
                requireChanged(jdbc.update("""
                    UPDATE task SET status='FAILED',error_code='SKILL_APPROVAL_STALE',finished_at=?
                    WHERE id=? AND status='WAITING_APPROVAL'
                    """, System.currentTimeMillis(), task.id()));
                saveSkillResult(item, new Result("FAILED", null, null, null, "SKILL_APPROVAL_STALE"));
                steps.finishSkill(task.id(), id, "FAILED", "SKILL_APPROVAL_STALE", null, false);
                changed("task.step.completed", task, id, version, "FAILED");
                notifyResult(item, "FAILED", null);
            });
            publisher.publishEvent(new DeliveryFinished(agent, item.taskId()));
            throw new ApiException(409, "SKILL_APPROVAL_STALE", "申请范围已失效，需重新申请", Map.of("reason", ex.code()));
        }
        boolean automatic = Boolean.TRUE.equals(auto);
        String execution = transactions.execute(tx -> {
            decide(item, "APPROVED", "APPROVE");
            requireChanged(jdbc.update("""
                UPDATE task SET status='SAVING' WHERE id=? AND agent_id=? AND conversation_id=?
                AND status='WAITING_APPROVAL' AND delivery_type='TEXT'
                AND EXISTS(SELECT 1 FROM agent WHERE id=task.agent_id AND enabled=1 AND deleted_at IS NULL)
                AND EXISTS(SELECT 1 FROM conversation WHERE id=task.conversation_id AND archived_at IS NULL)
                AND EXISTS(SELECT 1 FROM approval_request WHERE id=? AND sha256=? AND content=?)
                """, task.id(), agent, task.conversationId(), id, item.sha256(), request.content()));
            steps.claim(task, version, id, op.kind(), automatic);
            String executionId = script ? skills.register(task, id, op) : null;
            saveSkillResult(item, new Result("RUNNING", op.skillId(), op.version(), executionId, null));
            changed("task.step.started", task, id, version, "RUNNING");
            emit("task.saving", task(task.id()));
            return executionId;
        });
        if (script) {
            try {
                skills.dispatch(task, id, op, outcome -> {
                    Result result = new Result(outcome.status(), op.skillId(), op.version(), execution, outcome.errorCode());
                    boolean resume = automatic && "COMPLETED".equals(result.status()) && skills.canContinue(task);
                    finishSkill(item, result, outcome, resume);
                });
            } catch (RuntimeException ex) {
                SafeLog.error(LOG, "技能脚本调度未确认 approvalId=" + id, ex);
                var failure = new Outcome("PENDING_REVIEW", "SKILL_EXECUTION_UNCERTAIN", null, null);
                finishSkill(item, new Result(failure.status(), op.skillId(), op.version(), execution,
                    failure.errorCode()), failure, false);
            }
        } else {
            Result result;
            try {
                result = skills.save(task, op);
            } catch (RuntimeException ex) {
                SafeLog.error(LOG, "建议保存失败 approvalId=" + id, ex);
                String code = ex instanceof ApiException known ? known.code() : "SKILL_WRITE_UNCERTAIN";
                boolean uncertain = code.endsWith("_UNCERTAIN") || "SKILL_STORAGE_UNAVAILABLE".equals(code);
                result = new Result(uncertain ? "PENDING_REVIEW" : "FAILED", op.skillId(), op.version(), null, code);
            }
            finishSkill(item, result, null, false);
        }
        return detail(agent, id);
    }

    private void saveSkillResult(Item item, Result result) {
        requireChanged(jdbc.update("UPDATE approval_request SET execution_result=? WHERE id=?", encode(result), item.id()));
        if (result.skillId() != null && "COMPLETED".equals(result.status()) && "SKILL_CHANGE".equals(item.deliveryType())) {
            jdbc.update("UPDATE skill_approval SET skill_id=?,skill_version=? WHERE approval_id=?",
                result.skillId(), result.version(), item.id());
        }
    }

    /** 执行结果、步骤和用户可见通知同事务提交。重启时绝不重复运行脚本或写回来源。 */
    private void finishSkill(Item item, Result result, Outcome outcome, boolean automatic) {
        transactions.executeWithoutResult(tx -> {
            requireChanged(jdbc.update("""
                UPDATE task SET status=?,error_code=?,finished_at=? WHERE id=? AND agent_id=? AND status='SAVING'
                """, result.status(), result.errorCode(), System.currentTimeMillis(), item.taskId(), item.agentId()));
            if (outcome != null) {
                skills.finish(item.id(), outcome);
            }
            saveSkillResult(item, result);
            boolean continued = steps.finishSkill(item.taskId(), item.id(), result.status(), result.errorCode(), outcome, automatic);
            changed("task.step.completed", task(item.taskId()), item.id(), item.version(), result.status());
            audit(item.taskId(), item.id(), item.deliveryType(),
                result.errorCode() == null ? result.status() : result.errorCode());
            if (!continued) {
                notifyResult(item, result.status(), null);
            }
        });
        publisher.publishEvent(new DeliveryFinished(item.agentId(), item.taskId()));
    }

    /** 领取事务已提交。崩溃或超时不能重放可能已生效的操作。 */
    private void executeProject(Request request) {
        Item item = request.item();
        ProjectOperation op = decode(request.content(), ProjectOperation.class);
        if (op.command() != null) {
            executions.dispatch(item.agentId(), item.id(), op.command(),
                outcome -> finish(item, outcome.status(), outcome.code(), op.action(), outcome.result()));
            return;
        }
        String code = null;
        String status = "COMPLETED";
        try {
            changes.apply(item.id(), op);
        } catch (RuntimeException ex) {
            code = ex instanceof ApiException known ? known.code() : "OPERATION_UNCERTAIN";
            status = code.endsWith("_UNCERTAIN") ? "PENDING_REVIEW" : "FAILED";
            SafeLog.error(LOG, "项目操作失败 taskId=" + item.taskId() + " approvalId=" + item.id(), ex);
        }
        finish(item, status, code, op.action(), null);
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
        finish(item, status, code, "SAVE", null);
    }

    /** 一次性核对原服务已领取的全部技能操作。待批准不变，已开始的副作用禁止自动重试。 */
    private void recoverSkills() {
        skills.recover();
        var ids = jdbc.queryForList("""
            SELECT s.approval_id FROM task t JOIN task_step s ON s.task_id=t.id
            JOIN approval_request a ON a.id=s.approval_id AND a.task_id=t.id
            WHERE t.status='SAVING' AND s.status='RUNNING' AND a.status='APPROVED'
              AND s.kind IN ('SKILL_SCRIPT','SKILL_CHANGE')
            """, String.class);
        if (ids.isEmpty()) {
            return;
        }
        String approvals = encode(ids);
        long now = System.currentTimeMillis();
        jdbc.update("""
            UPDATE task_step SET status='PENDING_REVIEW',error_code='SERVICE_RESTART',finished_at=?,
                summary='技能操作期间服务中断，请核对结果' WHERE approval_id IN (SELECT value FROM json_each(?))
            """, now, approvals);
        jdbc.update("""
            UPDATE approval_request SET execution_result=json_set(execution_result,
                '$.status','PENDING_REVIEW','$.errorCode','SERVICE_RESTART') WHERE id IN (SELECT value FROM json_each(?))
            """, approvals);
        jdbc.update("""
            UPDATE task SET status='PENDING_REVIEW',error_code='SERVICE_RESTART',finished_at=?
            WHERE id IN (SELECT task_id FROM task_step WHERE approval_id IN (SELECT value FROM json_each(?)))
            """, now, approvals);
        jdbc.update("""
            UPDATE conversation SET updated_at=? WHERE id IN (SELECT t.conversation_id FROM task t JOIN task_step s
                ON t.id=s.task_id WHERE s.approval_id IN (SELECT value FROM json_each(?)))
            """, now, approvals);
        jdbc.update("""
            INSERT INTO operation_log(task_id,approval_id,action,result,created_at)
            SELECT task_id,approval_id,'RECOVER','SERVICE_RESTART',? FROM task_step
            WHERE approval_id IN (SELECT value FROM json_each(?))
            """, now, approvals);
        notifications.reviews(approvals);
        LOG.warn("服务中断的技能审批已转人工核对 count={}", ids.size());
    }

    /** 服务中断时可能已经写入文件，只核对结果，不自动重写。 */
    public void recover() {
        if (skills != null) {
            transactions.executeWithoutResult(tx -> recoverSkills());
        }
        List<Item> pending = jdbc.query(SELECT + FROM + """
            WHERE a.deleted_at IS NULL AND t.status='SAVING' AND r.status='APPROVED'
              AND r.version=(SELECT MAX(version) FROM approval_request WHERE task_id=t.id)
            """, ITEM);
        for (Item item : pending) {
            if (skillAction(item)) {
                throw new IllegalStateException("发现无法关联执行步骤的技能审批，已停止恢复");
            }
            if (projectAction(item) && !"PROJECT_COMMAND".equals(item.deliveryType())) {
                changes.recover(item.id());
            }
            boolean saved = !projectAction(item) && artifacts.matches(item.agentId(), item.taskId(), item.fileName(), item.sizeBytes(), item.sha256());
            finish(item, saved ? "COMPLETED" : "PENDING_REVIEW", saved ? null : "SERVICE_RESTART", "RECOVER", null);
        }
    }

    /** 产物、终态和站内提醒必须同时存在，核对不确定时不生成可下载记录。 */
    private void finish(Item item, String status, String code, String action, ProjectCommands.Result result) {
        transactions.executeWithoutResult(tx -> {
            long now = System.currentTimeMillis();
            requireChanged(jdbc.update("""
                UPDATE task SET status=?,error_code=?,finished_at=? WHERE id=? AND agent_id=? AND status='SAVING'
                """, status, code, now, item.taskId(), item.agentId()));
            boolean continued = false;
            String artifactId = null;
            if (projectAction(item)) {
                if ("PROJECT_COMMAND".equals(item.deliveryType())) {
                    executions.finish(item.id(), status, code, result);
                } else if ("COMPLETED".equals(status)) {
                    changed("project.changes.applied", task(item.taskId()), item.id(), item.version(), status);
                }
                continued = steps.finish(item.taskId(), item.id(), status, code, result);
                changed("task.step.completed", task(item.taskId()), item.id(), item.version(), status);
                if (result != null) {
                    requireChanged(jdbc.update("UPDATE approval_request SET execution_result=? WHERE id=?", encode(result), item.id()));
                }
                emit("project.operation.finished", Map.of("agentId", item.agentId(), "taskId", item.taskId(),
                    "approvalId", item.id(), "status", status));
            } else if ("COMPLETED".equals(status)) {
                artifactId = UUID.randomUUID().toString();
                jdbc.update("""
                    INSERT INTO task_artifact(id,task_id,approval_id,file_name,size_bytes,sha256,created_at)
                    VALUES (?,?,?,?,?,?,?)
                    """, artifactId, item.taskId(), item.id(), item.fileName(), item.sizeBytes(), item.sha256(), now);
                emit("artifact.created", Map.of("agentId", item.agentId(), "conversationId", item.conversationId(),
                    "taskId", item.taskId(), "artifactId", artifactId));
            }
            audit(item.taskId(), item.id(), action, code == null ? status : code);
            if (!continued) {
                notifyResult(item, status, artifactId);
            }
        });
        if (!"RECOVER".equals(action)) {
            publisher.publishEvent(new DeliveryFinished(item.agentId(), item.taskId()));
        }
    }

    public Detail reject(String agent, String id, int version) {
        return reject(agent, id, version, false);
    }

    public Detail reject(String agent, String id, int version, boolean reviewed) {
        boolean rejected = Boolean.TRUE.equals(transactions.execute(tx -> {
            Item item = get(agent, id).item();
            if (skillAction(item)) {
                requireReview(reviewed);
            }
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
        if (skillAction(item)) {
            var op = decode(get(item.agentId(), item.id()).content(), Proposal.class);
            saveSkillResult(item, new Result(status, op.skillId(), op.version(), null, code));
            steps.finishSkill(item.taskId(), item.id(), status, code, null, false);
            changed("task.step.completed", task(item.taskId()), item.id(), item.version(), status);
        }
        if (projectAction(item)) {
            if (!"PROJECT_COMMAND".equals(item.deliveryType())) {
                changes.cancel(item.id());
            }
            steps.finish(item.taskId(), item.id(), status, code, null);
            changed("task.step.completed", task(item.taskId()), item.id(), item.version(), status);
        }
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
