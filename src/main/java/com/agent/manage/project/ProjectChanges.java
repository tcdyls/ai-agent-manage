package com.agent.manage.project;

import com.agent.manage.artifact.ArtifactService;
import com.agent.manage.common.ApiException;
import com.agent.manage.project.ProjectService.Change;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.DataClassRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.TreeSet;

/** 文件变更集。审批记录持有原文与新文，执行记录仅持有摘要、顺序与逐项状态。 */
@Service
public class ProjectChanges {
    static final int MAX_FILES = 20;
    private static final int MAX_TOTAL_BYTES = 1024 * 1024;
    private static final Logger LOG = LoggerFactory.getLogger(ProjectChanges.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private final JdbcTemplate jdbc;
    private final ProjectService projects;
    private final TransactionTemplate transactions;

    public ProjectChanges(JdbcTemplate jdbc, ProjectService projects, TransactionTemplate transactions) {
        this.jdbc = jdbc;
        this.projects = projects;
        this.transactions = transactions;
    }

    public record Item(String approvalId, int position, String path, String beforeSha256,
                       String afterSha256, String status, String errorCode, long updatedAt) {
    }

    /** 只允许互不覆盖的目标路径，同一个文件也不能既作为目标又作为另一目标的父目录。 */
    static void validate(List<Change> files) {
        if (files.isEmpty() || files.size() > MAX_FILES) {
            throw new ApiException(400, "INVALID_CHANGE_SET", "每批只接受 1 至 20 个文件");
        }
        var paths = new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
        long bytes = 0;
        for (Change file : files) {
            if (file == null || file.after() == null || !ProjectFiles.allowed(file.path())
                || !paths.add(file.path().replace('\\', '/'))) {
                throw new ApiException(400, "INVALID_CHANGE_SET", "变更路径重复或无效");
            }
            bytes += file.after().getBytes(StandardCharsets.UTF_8).length;
            if (bytes > MAX_TOTAL_BYTES) {
                throw new ApiException(400, "CHANGE_SET_TOO_LARGE", "本批修改后的文件内容合计不能超过 1 MiB");
            }
        }
        for (String path : paths) {
            for (int cut = path.indexOf('/'); cut >= 0; cut = path.indexOf('/', cut + 1)) {
                if (paths.contains(path.substring(0, cut))) {
                    throw new ApiException(400, "INVALID_CHANGE_SET", "目标文件与所需目录冲突");
                }
            }
        }
    }

    /** 由创建审批的事务调用。没有批准前只登记摘要，不接触文件系统。 */
    public void register(String approvalId, ProjectOperation op) {
        List<Change> files = op.files();
        validate(files);
        long now = System.currentTimeMillis();
        transactions.executeWithoutResult(tx -> {
            jdbc.update("INSERT INTO project_change_set(approval_id,file_count,created_at) VALUES(?,?,?)",
                approvalId, files.size(), now);
            for (int i = 0; i < files.size(); i++) {
                Change file = files.get(i);
                jdbc.update("""
                    INSERT INTO project_change(approval_id,position,path,before_sha256,after_sha256,status,updated_at)
                    VALUES(?,?,?,?,?,'PENDING',?)
                    """, approvalId, i + 1, file.path(), file.sha256(), digest(file.after()), now);
            }
        });
    }

    private static String digest(String content) {
        return ArtifactService.digest(content.getBytes(StandardCharsets.UTF_8));
    }

    /** 调用方先校验任务归属，再读取当前任务各次审批的文件结果。 */
    public List<Item> list(String taskId) {
        return jdbc.query("""
            SELECT c.* FROM project_change c JOIN approval_request a ON a.id=c.approval_id
            WHERE a.task_id=? ORDER BY a.version,c.position
            """, new DataClassRowMapper<>(Item.class), taskId);
    }

    private static ApiException conflict() {
        return new ApiException(409, "APPROVAL_SCOPE_CHANGED", "审批或变更记录已变化，不能执行");
    }

    /** 已领取的审批才可执行。对比原始审批内容，旧单文件申请仍按原版本内容校验。 */
    private void requireClaim(String id, ProjectOperation op) {
        record Claim(String content, String sha256, Integer count) {
        }
        List<Claim> claims = jdbc.query("""
            SELECT a.content, a.sha256, s.file_count FROM approval_request a JOIN task t ON t.id=a.task_id
            LEFT JOIN project_change_set s ON s.approval_id=a.id
            WHERE a.id=? AND a.delivery_type=? AND a.status='APPROVED' AND t.status='SAVING'
                AND t.project_id=? AND t.delivery_type='TEXT'
            """, (row, n) -> new Claim(row.getString(1), row.getString(2), (Integer) row.getObject(3)),
            id, op.action(), op.projectId());
        if (claims.size() != 1 || op.fileCount() == 0) {
            throw conflict();
        }
        Claim claim = claims.getFirst();
        try {
            if (!digest(claim.content()).equals(claim.sha256())
                    || !op.equals(JSON.readValue(claim.content(), ProjectOperation.class))) {
                throw conflict();
            }
        } catch (IOException ex) {
            throw ProjectService.error(409, "APPROVAL_SCOPE_CHANGED", "审批快照无法校验", ex);
        }
        List<Item> rows = jdbc.query("SELECT * FROM project_change WHERE approval_id=? ORDER BY position",
            new DataClassRowMapper<>(Item.class), id);
        // P5 待审批的单文件没有变更集，在审批通过后首次登记。不能补造已经执行过的记录。
        if (rows.isEmpty() && op.change() != null && claim.count() == null) {
            register(id, op);
            return;
        }
        if (rows.size() != op.fileCount() || !Objects.equals(rows.size(), claim.count())) {
            throw conflict();
        }
        for (int i = 0; i < rows.size(); i++) {
            Item row = rows.get(i);
            Change change = op.files().get(i);
            if (row.position() != i + 1 || !"PENDING".equals(row.status()) || !row.path().equals(change.path())
                || !Objects.equals(row.beforeSha256(), change.sha256()) || !row.afterSha256().equals(digest(change.after()))) {
                throw conflict();
            }
        }
    }

    /** 先检查整批，再独立提交每一项的写前和写后标记。不以数据库回滚冒充文件系统回滚。 */
    public void apply(String approvalId, ProjectOperation op) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("项目写入必须在审批领取事务提交后执行");
        }
        synchronized (projects) {
            requireClaim(approvalId, op);
            List<Change> files = op.files();
            for (int i = 0; i < files.size(); i++) {
                try {
                    projects.check(op.projectId(), files.get(i));
                } catch (RuntimeException ex) {
                    mark(approvalId, i + 1, "PENDING", "FAILED", code(ex));
                    cancel(approvalId);
                    throw ex;
                }
            }
            var created = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
            for (int i = 0; i < files.size(); i++) {
                int position = i + 1;
                try {
                    mark(approvalId, position, "PENDING", "WRITING", null);
                } catch (RuntimeException ex) {
                    if (i > 0) {
                        throw ProjectService.error(500, "CHANGE_SET_UNCERTAIN", "部分记录未能写入，请逐项核对", ex);
                    }
                    throw ex;
                }
                try {
                    projects.applyBatchItem(op.projectId(), files.get(i), created);
                } catch (RuntimeException ex) {
                    boolean uncertain = !(ex instanceof ApiException) || code(ex).endsWith("_UNCERTAIN");
                    mark(approvalId, position, "WRITING", uncertain ? "PENDING_REVIEW" : "FAILED", code(ex));
                    cancel(approvalId);
                    if (i > 0 || uncertain) {
                        throw ProjectService.error(500, "CHANGE_SET_UNCERTAIN", "操作可能部分完成，请逐项核对", ex);
                    }
                    throw ex;
                }
                try {
                    mark(approvalId, position, "WRITING", "APPLIED", null);
                } catch (RuntimeException ex) {
                    throw ProjectService.error(500, "CHANGE_SET_UNCERTAIN", "已写文件但未能保存结果，请核对", ex);
                }
            }
            LOG.info("项目文件操作已核验 approvalId={} projectId={} count={}",
                approvalId, op.projectId(), files.size());
        }
    }

    private static String code(RuntimeException ex) {
        return ex instanceof ApiException failure ? failure.code() : "OPERATION_UNCERTAIN";
    }

    private void mark(String id, int position, String previous, String status, String error) {
        if (jdbc.update("""
                UPDATE project_change SET status=?,error_code=?,updated_at=?
                WHERE approval_id=? AND position=? AND status=?
                """, status, error, System.currentTimeMillis(), id, position, previous) != 1) {
            throw conflict();
        }
    }

    /** 拒绝、取消或出现冲突后，未开始的项目统一跳过，不能重复领取。 */
    public void cancel(String approvalId) {
        jdbc.update("""
            UPDATE project_change SET status='SKIPPED',updated_at=? WHERE approval_id=? AND status='PENDING'
            """, System.currentTimeMillis(), approvalId);
    }

    /** 只有写入中断的文件需要人工核对，其余已核验和未执行项保持可区分，不会自动重写。 */
    public void recover(String approvalId) {
        transactions.executeWithoutResult(tx -> {
            jdbc.update("""
                UPDATE project_change SET status='PENDING_REVIEW',error_code='SERVICE_RESTART',updated_at=?
                WHERE approval_id=? AND status='WRITING'
                """, System.currentTimeMillis(), approvalId);
            cancel(approvalId);
        });
    }
}
