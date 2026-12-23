package com.agent.manage.artifact;

import com.agent.manage.common.ApiException;
import com.agent.manage.common.SafeLog;
import com.agent.manage.config.PlatformProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.DataClassRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;

/** 平台只新增已获批准的文本文件。接口从任务归属解析目录，不接受调用方传入文件路径。 */
@Service
public class ArtifactService {
    private static final Logger LOG = LoggerFactory.getLogger(ArtifactService.class);
    private static final Pattern INTERNAL_ID = Pattern.compile("[a-zA-Z0-9_-]+");
    private static final Pattern INVALID_CHAR = Pattern.compile("[\\\\/:*?\"<>|\\p{Cc}]");
    private static final Pattern DEVICE = Pattern.compile("CON|PRN|AUX|NUL|CONIN\\$|CONOUT\\$|(?:COM|LPT)[0-9¹²³]",
        Pattern.CASE_INSENSITIVE);
    private static final String SELECT = """
        SELECT f.id, t.id AS task_id, t.agent_id, t.conversation_id, f.approval_id,
               f.file_name, f.size_bytes, f.sha256, f.created_at
        FROM task t JOIN agent a ON a.id = t.agent_id
        LEFT JOIN task_artifact f ON f.task_id = t.id
        WHERE a.deleted_at IS NULL AND t.agent_id = ?
        """;
    private static final DataClassRowMapper<Row> MAPPER = new DataClassRowMapper<>(Row.class);
    private final JdbcTemplate jdbc;
    private final Path root;

    public ArtifactService(JdbcTemplate jdbc, PlatformProperties properties) {
        this.jdbc = jdbc;
        this.root = properties.dataDir().toAbsolutePath().normalize();
    }

    private record Row(String id, String taskId, String agentId, String conversationId, String approvalId,
                       String fileName, Long sizeBytes, String sha256, Long createdAt) {
    }

    public record Artifact(String id, String taskId, String agentId, String conversationId, String approvalId,
                           String fileName, String relativePath, long sizeBytes, String sha256, long createdAt,
                           String integrity) {
    }

    public record Download(String fileName, byte[] content) {
    }

    /** 校验后原样使用文件名，避免自动改名导致最终落盘范围偏离预览。 */
    public static String validate(String deliveryType, String fileName) {
        String suffix = switch (deliveryType == null ? "" : deliveryType) {
            case "MARKDOWN_FILE" -> ".md";
            case "TEXT_FILE" -> ".txt";
            default -> throw new ApiException(400, "INVALID_DELIVERY_TYPE", "请选择 Markdown 或纯文本文件");
        };
        if (fileName == null || fileName.length() > 120 || !fileName.equals(fileName.strip())
            || fileName.startsWith(".") || INVALID_CHAR.matcher(fileName).find()
            || !fileName.toLowerCase(Locale.ROOT).endsWith(suffix)
            || !StandardCharsets.UTF_8.newEncoder().canEncode(fileName)
            || DEVICE.matcher(fileName.substring(0, fileName.indexOf('.')).stripTrailing()).matches()) {
            throw new ApiException(400, "INVALID_FILE_NAME", "请填写合法的单个文件名，最多 120 字符，扩展名为 " + suffix);
        }
        return fileName;
    }

    /** 文件内容按 UTF-8 字节核验，批准后不再转换编码或换行。 */
    public static String digest(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("无法计算文件摘要", ex);
        }
    }

    /** 预览、保存和读取共用相同的路径规则。 */
    public static String relativePath(String agentId, String taskId, String fileName) {
        if (agentId == null || taskId == null || !INTERNAL_ID.matcher(agentId).matches()
            || !INTERNAL_ID.matcher(taskId).matches()) {
            throw unsafePath();
        }
        boolean markdown = fileName != null && fileName.toLowerCase(Locale.ROOT).endsWith(".md");
        validate(markdown ? "MARKDOWN_FILE" : "TEXT_FILE", fileName);
        return "agents/" + agentId + "/artifacts/" + taskId + "/" + fileName;
    }

    /** 逐层核对真实路径后再创建下一层，防止已有目录链接将文件引到其他角色或外部目录。 */
    private Path resolve(String agentId, String taskId, String name, boolean create) throws IOException {
        Path relative = Path.of(relativePath(agentId, taskId, name));
        Path dir = root;
        if (!dir.toRealPath().equals(dir)) {
            throw unsafePath();
        }
        for (Path segment : relative.getParent()) {
            dir = dir.resolve(segment);
            if (create && Files.notExists(dir, NOFOLLOW_LINKS)) {
                try {
                    Files.createDirectory(dir);
                } catch (FileAlreadyExistsException concurrent) {
                    // 其他任务可能刚创建了公共父目录，仍然要检查类型及真实路径。
                }
            }
            if (Files.isSymbolicLink(dir) || !dir.toRealPath().equals(dir) || !Files.isDirectory(dir, NOFOLLOW_LINKS)) {
                throw unsafePath();
            }
        }
        return dir.resolve(relative.getFileName());
    }

    private static ApiException unsafePath() {
        return new ApiException(409, "UNSAFE_PATH", "产物路径不安全，已停止操作");
    }

    /** CREATE_NEW 防止并发覆盖。已创建的文件若无法核实，只允许人工核对，不能重写或清理。 */
    public void save(String agentId, String taskId, String fileName, byte[] content) {
        boolean created = false;
        try {
            Path file = resolve(agentId, taskId, fileName, true);
            try (FileChannel channel = FileChannel.open(file, CREATE_NEW, WRITE, NOFOLLOW_LINKS)) {
                created = true;
                ByteBuffer data = ByteBuffer.wrap(content);
                while (data.hasRemaining()) {
                    channel.write(data);
                }
                channel.force(true);
            }
        } catch (FileAlreadyExistsException conflict) {
            ApiException failure = new ApiException(409, "FILE_EXISTS", "目标文件已存在，未覆盖");
            failure.initCause(conflict);
            throw failure;
        } catch (IOException | SecurityException ex) {
            // 保留原始异常供处理审批结果的一层统一脱敏记录，避免重复打印堆栈。
            ApiException failure = new ApiException(500, created ? "WRITE_UNCERTAIN" : "WRITE_FAILED",
                created ? "无法确认文件写入结果，请核对" : "无法创建产物，请检查本地目录");
            failure.initCause(ex);
            throw failure;
        }
        if (!matches(agentId, taskId, fileName, content.length, digest(content))) {
            throw new ApiException(500, "WRITE_UNCERTAIN", "产物未通过写入校验，请核对");
        }
    }

    /** 重启核对只读取，不创建目录或文件。 */
    public boolean matches(String agentId, String taskId, String fileName, long sizeBytes, String sha256) {
        return "VERIFIED".equals(inspect(agentId, taskId, fileName, sizeBytes, sha256).status());
    }

    private record Inspection(String status, byte[] content) {
    }

    /** 只返回已经校验过的字节，防止核验和再次打开下载之间文件内容发生变化。 */
    private Inspection inspect(String agentId, String taskId, String fileName, long size, String sha256) {
        try {
            Path file = resolve(agentId, taskId, fileName, false);
            if (Files.isSymbolicLink(file) || !file.toRealPath().equals(file) || !Files.isRegularFile(file, NOFOLLOW_LINKS)) {
                return new Inspection("UNAVAILABLE", null);
            }
            try (FileChannel channel = FileChannel.open(file, READ, NOFOLLOW_LINKS)) {
                if (channel.size() != size || size < 0 || size > Integer.MAX_VALUE) {
                    return new Inspection("MODIFIED", null);
                }
                ByteBuffer data = ByteBuffer.allocate((int) size);
                while (data.hasRemaining()) {
                    if (channel.read(data) < 0) {
                        return new Inspection("MODIFIED", null);
                    }
                }
                if (channel.size() != size || !digest(data.array()).equals(sha256)) {
                    return new Inspection("MODIFIED", null);
                }
                return new Inspection("VERIFIED", data.array());
            }
        } catch (NoSuchFileException missing) {
            return new Inspection("MISSING", null);
        } catch (ApiException | IOException | SecurityException ex) {
            SafeLog.error(LOG, "产物不可读取 agentId=" + agentId + " taskId=" + taskId, ex);
            return new Inspection("UNAVAILABLE", null);
        }
    }

    /** 任务存在但尚无文件时返回空列表，角色不匹配或已删除时返回 404。 */
    public List<Artifact> list(String agentId, String taskId) {
        List<Row> rows = jdbc.query(SELECT + " AND t.id = ?", MAPPER, agentId, taskId);
        if (rows.isEmpty()) {
            throw new ApiException(404, "TASK_NOT_FOUND", "任务不存在或不属于当前角色");
        }
        return rows.stream().filter(row -> row.id() != null).map(this::describe).toList();
    }

    public Artifact get(String agentId, String id) {
        return describe(find(agentId, id));
    }

    private Row find(String agentId, String id) {
        return jdbc.query(SELECT + " AND f.id = ?", MAPPER, agentId, id).stream().findFirst()
            .orElseThrow(() -> new ApiException(404, "ARTIFACT_NOT_FOUND", "产物不存在或不属于当前角色"));
    }

    private Artifact describe(Row row) {
        Inspection check = inspect(row.agentId(), row.taskId(), row.fileName(), row.sizeBytes(), row.sha256());
        return new Artifact(row.id(), row.taskId(), row.agentId(), row.conversationId(), row.approvalId(),
            row.fileName(), relativePath(row.agentId(), row.taskId(), row.fileName()), row.sizeBytes(), row.sha256(),
            row.createdAt(), check.status());
    }

    /** 下载前重新核对，不能复用列表查询时的检查结论。 */
    public Download download(String agentId, String id) {
        Row row = find(agentId, id);
        Inspection check = inspect(row.agentId(), row.taskId(), row.fileName(), row.sizeBytes(), row.sha256());
        if (!"VERIFIED".equals(check.status())) {
            throw new ApiException(409, "ARTIFACT_" + check.status(), "产物已丢失、变更或无法读取，请核对本地文件");
        }
        return new Download(row.fileName(), check.content());
    }
}
