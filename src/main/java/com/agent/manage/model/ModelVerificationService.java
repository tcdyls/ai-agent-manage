package com.agent.manage.model;

import com.agent.manage.auth.AuthService;
import com.agent.manage.common.ApiException;
import com.agent.manage.common.SafeLog;
import com.agent.manage.task.TaskService;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.DataClassRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** 逐项复用单模型验证和执行名额。只在短事务中记录进度，不持有数据库连接等待推理。 */
@Service
public class ModelVerificationService {
    private static final Logger LOG = LoggerFactory.getLogger(ModelVerificationService.class);
    private static final Set<String> STOP = Set.of("NOT_LOGGED_IN", "AUTH_EXPIRED", "AUTH_CHANGED", "PLAN_DENIED",
        "USAGE_LIMIT", "OAUTH_UNAVAILABLE", "CREDENTIAL_STORAGE_ERROR", "BUSY");
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ModelService models;
    private final AuthService auth;
    private final TaskService tasks;
    private volatile boolean closing;
    private Thread worker;

    public ModelVerificationService(JdbcTemplate jdbc, TransactionTemplate transactions, ModelService models,
                                    AuthService auth, TaskService tasks) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.models = models;
        this.auth = auth;
        this.tasks = tasks;
    }

    public record Item(int position, String model, String status, String errorCode, Long finishedAt) {
    }

    public record Job(String id, String status, String errorCode, long createdAt, Long startedAt, Long finishedAt,
                      int total, int completed, List<Item> items) {
    }

    /** 已发出的验证可能已消耗套餐用量。恢复仅结束悬挂记录，绝不重放。 */
    @PostConstruct
    void recover() {
        transactions.executeWithoutResult(tx -> {
            long now = System.currentTimeMillis();
            jdbc.update("""
                UPDATE model_verification_item SET status=CASE WHEN status='RUNNING' THEN 'INTERRUPTED' ELSE 'SKIPPED' END,
                    error_code='SERVICE_RESTART',finished_at=? WHERE status IN ('RUNNING','PENDING')
                """, now);
            int count = jdbc.update("""
                UPDATE model_verification_job SET status='INTERRUPTED',error_code='SERVICE_RESTART',finished_at=?
                WHERE status IN ('QUEUED','RUNNING')
                """, now);
            if (count > 0) {
                LOG.info("已中断上次未完成的模型验证作业 数量={}", count);
            }
        });
    }

    /** 在接受作业前校验整份清单，不允许遗漏模型、重复模型或隐式验证全部。 */
    public synchronized Job submit(List<String> requested) {
        if (closing || (worker != null && worker.isAlive())) {
            throw new ApiException(409, "VERIFICATION_BUSY", "已有批量验证正在执行或服务正在停止");
        }
        if (requested.isEmpty() || new HashSet<>(requested).size() != requested.size()) {
            throw new ApiException(400, "INVALID_MODEL_LIST", "请明确选择要验证的模型，不能重复");
        }
        var catalog = new HashMap<String, ModelService.Model>();
        models.models(false).forEach(entry -> catalog.putIfAbsent(entry.details().model(), entry.details()));
        for (String model : requested) {
            var detail = catalog.get(model);
            if (detail == null) {
                throw new ApiException(400, "MODEL_NOT_FOUND", "请从当前模型目录选择模型");
            }
            if (!detail.acceptsText()) {
                throw new ApiException(400, "UNSUPPORTED_INPUT", "所选模型不支持文本验证");
            }
        }
        long generation = auth.lease(true).generation();
        if ("USAGE_LIMIT".equals(auth.status().get("status"))) {
            throw new ApiException(429, "USAGE_LIMIT", "已达到用量上限，请在恢复后先单独验证模型");
        }
        String id = UUID.randomUUID().toString();
        Job job = transactions.execute(tx -> {
            jdbc.update("INSERT INTO model_verification_job(id,status,created_at) VALUES (?,'QUEUED',?)",
                id, System.currentTimeMillis());
            int position = 0;
            for (String model : requested) {
                jdbc.update("""
                    INSERT INTO model_verification_item(job_id,position,model,status) VALUES (?,?,?,'PENDING')
                    """, id, ++position, model);
            }
            return detail(id);
        });
        worker = Thread.ofVirtual().name("model-verification-" + id).start(() -> run(job, generation));
        LOG.info("模型批量验证已受理 jobId={} total={}", id, job.total());
        return job;
    }

    /** 列表与汇总在同一快照内读取，仅返回安全的错误分类。 */
    public Job detail(String id) {
        return transactions.execute(tx -> {
            var items = jdbc.query("""
                SELECT position,model,status,error_code,finished_at FROM model_verification_item
                WHERE job_id=? ORDER BY position
                """, new DataClassRowMapper<>(Item.class), id);
            int completed = (int) items.stream().filter(item -> item.finishedAt() != null).count();
            return jdbc.query("""
                SELECT status,error_code,created_at,started_at,finished_at FROM model_verification_job WHERE id=?
                """, (rs, index) -> new Job(id, rs.getString("status"), rs.getString("error_code"),
                    rs.getLong("created_at"), rs.getObject("started_at") == null ? null : rs.getLong("started_at"),
                    rs.getObject("finished_at") == null ? null : rs.getLong("finished_at"),
                    items.size(), completed, List.copyOf(items)), id).stream().findFirst()
                .orElseThrow(() -> new ApiException(404, "VERIFICATION_JOB_NOT_FOUND", "模型验证作业不存在"));
        });
    }

    /** 账号或套餐异常后停止，不将同一授权问题重复探测到所有模型上。 */
    private void run(Job job, long generation) {
        String id = job.id();
        try {
            jdbc.update("UPDATE model_verification_job SET status='RUNNING',started_at=? WHERE id=?",
                System.currentTimeMillis(), id);
            for (Item item : job.items()) {
                if (closing || auth.generation() != generation || "USAGE_LIMIT".equals(auth.status().get("status"))) {
                    finish(id, closing ? "INTERRUPTED" : "STOPPED", closing ? "SERVICE_RESTART"
                        : auth.generation() != generation ? "AUTH_CHANGED" : "USAGE_LIMIT");
                    return;
                }
                jdbc.update("UPDATE model_verification_item SET status='RUNNING' WHERE job_id=? AND position=?",
                    id, item.position());
                String status = "AVAILABLE";
                String code = null;
                try {
                    tasks.verify(item.model(), null);
                } catch (ApiException ex) {
                    code = ex.code();
                    SafeLog.error(LOG, "模型验证失败 jobId=" + id + " position=" + item.position(), ex);
                    if (STOP.contains(code)) {
                        finish(id, "STOPPED", code);
                        return;
                    }
                    status = switch (code) {
                        case "MODEL_UNAVAILABLE", "MODEL_MISMATCH", "MODEL_NOT_FOUND", "UNSUPPORTED_INPUT" -> "UNAVAILABLE";
                        default -> "TEMPORARILY_UNAVAILABLE";
                    };
                }
                jdbc.update("""
                    UPDATE model_verification_item SET status=?,error_code=?,finished_at=? WHERE job_id=? AND position=?
                    """, status, code, System.currentTimeMillis(), id, item.position());
            }
            finish(id, "COMPLETED", null);
        } catch (RuntimeException failure) {
            SafeLog.error(LOG, "模型验证作业异常 jobId=" + id, failure);
            finish(id, "INTERRUPTED", "VERIFICATION_INTERRUPTED");
        }
    }

    /** STOPPED 表示本批提前终止，尚未发送的项显式标记跳过。 */
    private void finish(String id, String status, String error) {
        transactions.executeWithoutResult(tx -> {
            long now = System.currentTimeMillis();
            if (error != null) {
                jdbc.update("""
                    UPDATE model_verification_item SET status=CASE WHEN status='PENDING' THEN 'SKIPPED' ELSE ? END,
                        error_code=?,finished_at=? WHERE job_id=? AND status IN ('RUNNING','PENDING')
                    """, "INTERRUPTED".equals(status) ? "INTERRUPTED" : "TEMPORARILY_UNAVAILABLE", error, now, id);
            }
            jdbc.update("UPDATE model_verification_job SET status=?,error_code=?,finished_at=? WHERE id=?",
                status, error, now, id);
        });
        LOG.info("批量模型验证结束 jobId={} status={} code={}", id, status, error);
    }

    @PreDestroy
    synchronized void shutdown() {
        closing = true;
    }
}
