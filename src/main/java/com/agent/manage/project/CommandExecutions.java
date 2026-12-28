package com.agent.manage.project;

import com.agent.manage.common.ApiException;
import com.agent.manage.common.Events;
import com.agent.manage.common.SafeLog;
import com.agent.manage.config.PlatformProperties;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.DataClassRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.StandardOpenOption.*;

/** 进程不占用推理槽位。先持久化一次性领取，再异步调度；重启仅结算中断记录。 */
@Service
public class CommandExecutions {
    private static final Logger LOG = LoggerFactory.getLogger(CommandExecutions.class);
    private static final int MAX_BYTES = 10 * 1024 * 1024;
    private static final String FROM = """
         FROM command_execution e JOIN task t ON t.id=e.task_id
         JOIN agent a ON a.id=t.agent_id WHERE a.deleted_at IS NULL AND t.agent_id=?
        """;
    private static final DataClassRowMapper<Execution> ROW = new DataClassRowMapper<>(Execution.class);
    private final java.util.concurrent.ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final Semaphore slots = new Semaphore(2, true);
    private final Map<String, Semaphore> projects = new ConcurrentHashMap<>();
    private final Map<String, AtomicBoolean> stops = new ConcurrentHashMap<>();
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ProjectCommands commands;
    private final Events events;
    private final Path directory;

    public CommandExecutions(JdbcTemplate jdbc, TransactionTemplate transactions, ProjectCommands commands,
                             Events events, PlatformProperties properties) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.commands = commands;
        this.events = events;
        this.directory = properties.dataDir().toAbsolutePath().normalize().resolve("command-logs");
    }

    public record Execution(String id, String projectId, String taskId, String approvalId, String program,
                            String operation, String status, long createdAt, Long startedAt, Long finishedAt,
                            Integer exitCode, String errorCode, boolean truncated) {
    }

    public record Page(List<Execution> items, long total, int page, int pageSize) {
    }

    public record Logs(String text, long nextCursor, boolean hasMore, boolean truncated) {
    }

    public record Outcome(String status, String code, ProjectCommands.Result result) {
    }

    public Page list(String agent, String project, String task, int page, int pageSize) {
        if (page < 1 || pageSize < 1 || pageSize > 100) {
            throw new ApiException(400, "BAD_REQUEST", "页码从 1 开始，每页最多 100 条");
        }
        var args = new ArrayList<Object>();
        args.add(agent);
        String where = FROM;
        if (project != null) {
            where += " AND e.project_id=?";
            args.add(project);
        }
        if (task != null) {
            where += " AND e.task_id=?";
            args.add(task);
        }
        long count = jdbc.queryForObject("SELECT count(*)" + where, Long.class, args.toArray());
        args.add(pageSize);
        args.add((long) (page - 1) * pageSize);
        return new Page(jdbc.query("SELECT e.*" + where + " ORDER BY e.created_at DESC,e.rowid DESC LIMIT ? OFFSET ?",
            ROW, args.toArray()), count, page, pageSize);
    }

    public Execution get(String agent, String id) {
        return jdbc.query("SELECT e.*" + FROM + " AND e.id=?", ROW, agent, id).stream().findFirst()
            .orElseThrow(() -> new ApiException(404, "COMMAND_NOT_FOUND", "找不到对应的命令执行记录"));
    }

    /** 状态查询仅引用已授权的执行结果，刷新页面不会触发 git。 */
    public Execution gitStatus(String agent, String project) {
        return jdbc.query("SELECT e.*" + FROM + """
            AND e.project_id=? AND e.program='git' AND e.operation='status' AND e.status='SUCCEEDED'
            ORDER BY e.finished_at DESC,e.rowid DESC LIMIT 1
            """, ROW, agent, project).stream().findFirst()
            .orElseThrow(() -> new ApiException(404, "GIT_STATUS_NOT_FOUND", "请先申请并批准 git status"));
    }

    /** 返回 UTF-8 字节游标，避免分页时将一个中文字符拆成两段。 */
    public Logs logs(String agent, String id, long cursor, int limit) {
        Execution execution = get(agent, id);
        return readLogs(directory.resolve(execution.id() + ".log"), execution.truncated(), cursor, limit);
    }

    /** 命令和技能共用 UTF-8 字节游标。调用方先确认资源归属，路径只从已登记的执行 ID 构造。 */
    public static Logs readLogs(Path path, boolean truncated, long cursor, int limit) {
        if (cursor < 0 || cursor > MAX_BYTES || limit < 4 || limit > 65536) {
            throw invalidCursor();
        }
        try {
            if (!Files.exists(path) && cursor == 0) {
                return new Logs("", 0, false, truncated);
            }
            try (var input = FileChannel.open(path, READ, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                long size = input.size();
                if (cursor > size) {
                    throw invalidCursor();
                }
                ByteBuffer buffer = ByteBuffer.allocate((int) Math.min(limit, size - cursor));
                input.position(cursor);
                while (buffer.hasRemaining() && input.read(buffer) > 0) {
                    // 单次本地文件读取可能没有填满缓冲区。
                }
                buffer.flip();
                var chars = java.nio.CharBuffer.allocate(limit);
                if (UTF_8.newDecoder().decode(buffer, chars, false).isError()) {
                    throw invalidCursor();
                }
                long next = cursor + buffer.position();
                return new Logs(chars.flip().toString(), next, next < size, truncated);
            }
        } catch (IOException e) {
            throw ProjectService.error(409, "COMMAND_LOG_UNAVAILABLE", "无法读取执行日志", e);
        }
    }

    private static ApiException invalidCursor() {
        return new ApiException(400, "INVALID_CURSOR", "请传入上次返回的游标和 4 至 65536 的读取长度");
    }

    public void register(String approval, String task, ProjectCommands.Spec spec) {
        jdbc.update("""
            INSERT INTO command_execution(id,project_id,task_id,approval_id,program,operation,status,created_at)
            VALUES(?,?,?,?,?,?,'QUEUED',?)
            """, UUID.randomUUID().toString(), spec.projectId(), task, approval, spec.command().getFirst(),
            spec.command().get(1), System.currentTimeMillis());
    }

    public void dispatch(String agent, String approval, ProjectCommands.Spec spec, Consumer<Outcome> settle) {
        Execution execution = jdbc.queryForObject("SELECT * FROM command_execution WHERE approval_id=?", ROW, approval);
        var stop = new AtomicBoolean();
        stops.put(execution.id(), stop);
        send(agent, execution, "queued", 0);
        workers.execute(() -> {
            Semaphore project = projects.computeIfAbsent(spec.projectId(), key -> new Semaphore(1, true));
            boolean locked = false;
            boolean acquired = false;
            try {
                locked = acquire(project, stop);
                acquired = locked && acquire(slots, stop);
                Outcome outcome = acquired ? run(agent, execution, spec, stop) : cancelled();
                settle.accept(outcome);
                String name = switch (outcome.status()) {
                    case "COMPLETED" -> "completed";
                    case "CANCELLED" -> "cancelled";
                    default -> "failed";
                };
                send(agent, execution, name, 0);
            } catch (RuntimeException failure) {
                SafeLog.error(LOG, "命令结算失败，请核对 executionId=" + execution.id(), failure);
            } finally {
                if (acquired) {
                    slots.release();
                }
                if (locked) {
                    project.release();
                }
                stops.remove(execution.id());
            }
        });
    }

    private static boolean acquire(Semaphore semaphore, AtomicBoolean stop) {
        try {
            while (!stop.get()) {
                if (semaphore.tryAcquire(150, TimeUnit.MILLISECONDS)) {
                    return true;
                }
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
        return false;
    }

    private Outcome run(String agent, Execution execution, ProjectCommands.Spec spec, AtomicBoolean stop) {
        if (jdbc.update("UPDATE command_execution SET status='RUNNING',started_at=? WHERE id=? AND status='QUEUED'",
            System.currentTimeMillis(), execution.id()) != 1) {
            return cancelled();
        }
        send(agent, execution, "started", 0);
        try {
            Files.createDirectories(directory);
            if (!directory.toRealPath().equals(directory)) {
                throw new IOException("命令日志目录已变化");
            }
            try (var log = FileChannel.open(directory.resolve(execution.id() + ".log"), WRITE, CREATE_NEW)) {
                class Capture implements Consumer<String> {
                    private long size;
                    private boolean truncated;
                    private long lastEvent;

                    @Override
                    public synchronized void accept(String text) {
                        if (truncated || text.isEmpty()) {
                            return;
                        }
                        byte[] bytes = ProjectCommands.redact(text).getBytes(UTF_8);
                        int length = (int) Math.min(bytes.length, MAX_BYTES - size);
                        if (length < bytes.length) {
                            truncated = true;
                            while (length > 0 && (bytes[length] & 0xc0) == 0x80) {
                                length--;
                            }
                        }
                        var buffer = ByteBuffer.wrap(bytes, 0, length);
                        try {
                            while (buffer.hasRemaining()) {
                                size += log.write(buffer);
                            }
                        } catch (IOException ex) {
                            truncated = true;
                            SafeLog.error(LOG, "执行日志写入失败 executionId=" + execution.id(), ex);
                        }
                        if (System.nanoTime() - lastEvent > 250_000_000) {
                            send(agent, execution, "output", size);
                            lastEvent = System.nanoTime();
                        }
                    }
                }
                Capture capture = new Capture();
                var raw = commands.run(spec.projectId(), spec, capture, stop::get);
                if (capture.size == 0) {
                    capture.accept(raw.output());
                }
                var result = new ProjectCommands.Result(raw.exitCode(), raw.timedOut(),
                    ProjectCommands.safeSummary(raw.output()), raw.durationMs(), raw.truncated() || capture.truncated,
                    raw.artifactDirectory());
                if (raw.timedOut()) {
                    return new Outcome("PENDING_REVIEW", "COMMAND_TIMEOUT", result);
                }
                if (stop.get() && raw.exitCode() != 0) {
                    return cancelled();
                }
                return raw.exitCode() == 0 ? new Outcome("COMPLETED", null, result)
                    : new Outcome("FAILED", "COMMAND_FAILED", result);
            }
        } catch (IOException | RuntimeException ex) {
            String code = ex instanceof ApiException api ? api.code() : "COMMAND_UNCERTAIN";
            if ("COMMAND_CANCELLED".equals(code)) {
                return cancelled();
            }
            SafeLog.error(LOG, "执行失败 executionId=" + execution.id(), ex);
            return new Outcome(code.endsWith("_UNCERTAIN") ? "PENDING_REVIEW" : "FAILED", code, null);
        }
    }

    private static Outcome cancelled() {
        return new Outcome("CANCELLED", "COMMAND_CANCELLED", null);
    }

    /** 与任务和审批结果原子结算，重启时不会重新执行排队中的命令。 */
    public void finish(String approval, String state, String code, ProjectCommands.Result result) {
        String status = switch (state) {
            case "COMPLETED" -> "SUCCEEDED";
            case "PENDING_REVIEW" -> "COMMAND_TIMEOUT".equals(code) ? "TIMED_OUT" : "PENDING_REVIEW";
            default -> state;
        };
        jdbc.update("""
            UPDATE command_execution SET status=?,error_code=?,exit_code=?,truncated=?,finished_at=?
            WHERE approval_id=? AND status IN ('RUNNING','QUEUED','CANCELLING')
            """, status, code, result == null ? null : result.exitCode(), result != null && result.truncated(),
            System.currentTimeMillis(), approval);
    }

    public Execution cancel(String agent, String id) {
        transactions.executeWithoutResult(tx -> {
            Execution execution = get(agent, id);
            if (!List.of("CANCELLED", "CANCELLING").contains(execution.status()) && jdbc.update("""
                UPDATE command_execution SET status='CANCELLING' WHERE id=? AND status IN ('QUEUED','RUNNING')
                """, execution.id()) != 1) {
                throw new ApiException(409, "COMMAND_FINISHED", "命令已结束");
            }
        });
        stops.computeIfPresent(id, (key, stop) -> {
            stop.set(true);
            return stop;
        });
        return get(agent, id);
    }

    private void send(String agent, Execution e, String event, long cursor) {
        events.send("command." + event, Map.of("agentId", agent, "executionId", e.id(),
            "taskId", e.taskId(), "approvalId", e.approvalId(), "cursor", cursor));
    }

    @PreDestroy
    public void shutdown() {
        stops.values().forEach(stop -> stop.set(true));
        workers.close();
    }
}
