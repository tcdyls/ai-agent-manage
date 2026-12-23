package com.agent.manage.project;

import com.agent.manage.common.ApiException;
import com.agent.manage.common.SafeLog;
import com.agent.manage.config.PlatformProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.DataClassRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

/** 项目关联的是注册时的实际目录。即使路径相同，目录被替换后也不能沿用旧授权。 */
@Service
public class ProjectService {
    private static final Logger LOG = LoggerFactory.getLogger(ProjectService.class);
    private static final String SELECT = """
        SELECT id,name,root_path,root_key,created_at,updated_at,last_used_at FROM project WHERE deleted_at IS NULL
        """;
    private static final DataClassRowMapper<Row> ROW = new DataClassRowMapper<>(Row.class);
    private final JdbcTemplate jdbc;
    private final Path dataDir;

    public ProjectService(JdbcTemplate jdbc, PlatformProperties properties) {
        this.jdbc = jdbc;
        this.dataDir = properties.dataDir().toAbsolutePath().normalize();
    }

    private record Row(String id, String name, String rootPath, String rootKey,
                       long createdAt, long updatedAt, Long lastUsedAt) {
    }

    public record Project(String id, String name, String rootPath, boolean available,
                          long createdAt, long updatedAt, Long lastUsedAt) {
    }

    /** before 和 sha256 均为 null 表示只允许新增，空文件仍按已有文件核对。 */
    public record Change(String path, String before, String after, String diff, String sha256) {
    }

    /** 先取出记录再访问文件系统，避免检查不可用目录时一直占用数据库连接。 */
    public List<Project> list() {
        return jdbc.query(SELECT + " ORDER BY last_used_at DESC,created_at DESC,rowid DESC", ROW)
            .stream().map(this::view).toList();
    }

    public Project get(String id) {
        return view(row(id));
    }

    private Row row(String id) {
        return jdbc.query(SELECT + " AND id=?", ROW, id).stream().findFirst()
            .orElseThrow(() -> new ApiException(404, "PROJECT_NOT_FOUND", "项目不存在或已移除"));
    }

    /** 路径失效时仍可在项目列表查看、改名或解除关联。 */
    private Project view(Row row) {
        boolean available;
        try {
            available = row.rootKey().equals(ProjectFiles.rootKey(Path.of(row.rootPath()), dataDir));
        } catch (IOException | SecurityException | ApiException ex) {
            available = false;
        }
        return new Project(row.id(), row.name(), row.rootPath(), available,
            row.createdAt(), row.updatedAt(), row.lastUsedAt());
    }

    public Project require(String projectId) {
        Project project = get(projectId);
        if (!project.available()) {
            throw new ApiException(409, "PROJECT_UNAVAILABLE", "项目目录不可访问或已被替换，请检查本机目录");
        }
        return project;
    }

    /** 不创建输入的本机目录。目录身份由数据库唯一索引约束，并发添加只能成功一次。 */
    public Project create(String name, String rootPath) {
        String id = UUID.randomUUID().toString();
        long now = System.currentTimeMillis();
        try {
            Path path = ProjectFiles.parseRoot(rootPath);
            String key = ProjectFiles.rootKey(path, dataDir);
            if (jdbc.update("""
                    INSERT INTO project(id,name,root_path,root_key,created_at,updated_at)
                    VALUES(?,?,?,?,?,?) ON CONFLICT DO NOTHING
                    """, id, name.strip(), path.toString(), key, now, now) == 0) {
                throw new ApiException(409, "PROJECT_EXISTS", "该目录已添加");
            }
            LOG.info("已添加本机项目 projectId={}", id);
            return new Project(id, name.strip(), path.toString(), true, now, now, null);
        } catch (IOException | SecurityException ex) {
            throw error(400, "INVALID_PROJECT_PATH", "请选择存在且可读的本机项目目录", ex);
        }
    }

    public Project rename(String id, String name) {
        jdbc.update("UPDATE project SET name=?,updated_at=? WHERE id=? AND deleted_at IS NULL",
            name.strip(), System.currentTimeMillis(), id);
        return get(id);
    }

    public void touch(String projectId) {
        if (jdbc.update("UPDATE project SET last_used_at=? WHERE id=? AND deleted_at IS NULL",
                System.currentTimeMillis(), projectId) == 0) {
            throw new ApiException(404, "PROJECT_NOT_FOUND", "项目不存在或已移除");
        }
    }

    /** 解除关联只改变登记记录，绝不触碰源文件，也不让旧会话自动绑定重新添加的同名目录。 */
    public void remove(String id) {
        long now = System.currentTimeMillis();
        int changed = jdbc.update("""
            UPDATE project SET deleted_at=?,updated_at=? WHERE id=? AND deleted_at IS NULL AND NOT EXISTS (
              SELECT 1 FROM conversation c JOIN task t ON t.conversation_id=c.id
              WHERE c.project_id=project.id
                AND t.status IN ('QUEUED','RUNNING','INTERRUPTING','WAITING_APPROVAL','SAVING','PENDING_REVIEW'))
            """, now, now, id);
        if (changed == 0) {
            row(id);
            throw new ApiException(409, "ACTIVE_TASKS", "请先处理项目内的活动任务、待审批和待核对操作");
        }
        LOG.info("已解除本机项目关联 projectId={}", id);
    }

    public Object listFiles(String projectId, String path) {
        return files(projectId, files -> files.list(path));
    }

    public Object search(String projectId, String query) {
        return files(projectId, files -> files.search(query));
    }

    public String read(String projectId, String path) {
        return files(projectId, files -> files.read(path));
    }

    public Change preview(String projectId, String path, String content) {
        return files(projectId, files -> files.preview(path, content));
    }

    /** 同进程内多角色针对同一文件的审批串行复核，外部改动由文件锁和快照再次核对。 */
    public synchronized void apply(String projectId, Change change) {
        files(projectId, files -> {
            files.apply(change);
            return null;
        });
        LOG.info("已执行获批项目文件变更 projectId={}", projectId);
    }

    @FunctionalInterface
    private interface Access<T> {
        T run(ProjectFiles files) throws IOException;
    }

    /** 每次调用只使用数据库登记的根目录，模型参数不能自行指定或替换根目录。 */
    private <T> T files(String id, Access<T> access) {
        Row row = row(id);
        try (var files = new ProjectFiles(Path.of(row.rootPath()), row.rootKey(), dataDir)) {
            return access.run(files);
        } catch (IOException | SecurityException ex) {
            SafeLog.error(LOG, "无法访问项目文件 projectId=" + row.id(), ex);
            throw error(409, "PROJECT_FILE_UNAVAILABLE", "无法访问项目文件，请重新检查目录、权限和文件状态", ex);
        }
    }

    static ApiException error(int status, String code, String message, Throwable cause) {
        ApiException error = new ApiException(status, code, message);
        error.initCause(cause);
        return error;
    }
}
