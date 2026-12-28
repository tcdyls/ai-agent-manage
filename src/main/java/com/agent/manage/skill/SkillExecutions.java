package com.agent.manage.skill;

import com.agent.manage.artifact.ArtifactService;
import com.agent.manage.artifact.ArtifactService.Download;
import com.agent.manage.common.ApiException;
import com.agent.manage.common.Events;
import com.agent.manage.common.SafeLog;
import com.agent.manage.config.PlatformProperties;
import com.agent.manage.project.CommandExecutions;
import com.agent.manage.project.MavenOutput;
import com.agent.manage.project.ProjectService;
import com.agent.manage.project.WindowsSandbox;
import com.agent.manage.task.TaskStore.Task;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.DataClassRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import static com.agent.manage.skill.SkillValidator.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** 技能脚本不依赖项目命令记录；审批、运行实例、脱敏日志及输出通过一次性审批 ID 绑定。 */
@Service
public class SkillExecutions {
    private static final Logger LOG = LoggerFactory.getLogger(SkillExecutions.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern SENSITIVE = Pattern.compile(
        "(?i)-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----|\\b(?:sk-|ghp_|github_pat_)[\\w-]{12,}"
        + "|bearer\\s+[\\w.~-]+|(?:password|passwd|secret|credential|authorization|token|api[_-]?key)"
        + "[\"']?\\s*[:=]\\s*[\"']?[^\\s$#\"'{};,]+");
    private static final Pattern PRIVATE_ARG = Pattern.compile(
        "(?i)[\\p{Cc}]|[a-z]:[\\\\/]|\\\\\\\\|^/|(?:^|\\s)(?:--?|/)(?:c|command|enc\\w*|file|password|passwd|"
        + "credential|token|secret|api[_-]?key|access[_-]?token)(?=$|[=:\\s])|@[\\w.-]+\\.[\\w-]+");
    private static final String FROM = """
         FROM skill_execution e JOIN task t ON t.id=e.task_id AND t.agent_id=e.agent_id
         JOIN agent a ON a.id=e.agent_id AND a.deleted_at IS NULL WHERE e.agent_id=?
        """;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final SkillService catalog;
    private final SkillScriptRunner runner;
    private final ProjectService projects;
    private final Events events;
    private final Path directory;
    private final java.util.concurrent.ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final Semaphore slots = new Semaphore(2, true);
    private final Map<String, AtomicBoolean> stops = new ConcurrentHashMap<>();

    public SkillExecutions(JdbcTemplate jdbc, TransactionTemplate transactions, SkillService catalog,
                           SkillScriptRunner runner, ProjectService projects, Events events, PlatformProperties properties) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.catalog = catalog;
        this.runner = runner;
        this.projects = projects;
        this.events = events;
        this.directory = properties.dataDir().toAbsolutePath().normalize().resolve("skills/executions");
    }

    public record Output(String id, String name, int sizeBytes, String sha256, boolean verified) {}

    public record Execution(String id, String agentId, String taskId, String projectId, String approvalId,
                            String skillId, int skillVersion, String status, Integer exitCode, Long startedAt,
                            Long finishedAt, String errorCode, String summary, List<Output> outputs) {}

    public record Page(List<Execution> items, long total, int page, int pageSize) {}

    public record Outcome(String status, String errorCode, Integer exitCode, String summary,
                          List<Output> outputs, boolean truncated) {
        public Outcome(String status, String errorCode, Integer exitCode, String summary) {
            this(status, errorCode, exitCode, summary, List.of(), false);
        }
    }

    private record Row(String id, String agentId, String taskId, String projectId, String approvalId, String skillId,
                       int skillVersion, String status, Integer exitCode, Long startedAt, Long finishedAt,
                       String errorCode, String summary, String directoryKey, boolean truncated) {
        Execution response(List<Output> outputs) {
            return new Execution(id, agentId, taskId, projectId, approvalId, skillId, skillVersion, status, exitCode,
                startedAt, finishedAt, errorCode, summary, outputs);
        }
    }

    private static final DataClassRowMapper<Row> ROW = new DataClassRowMapper<>(Row.class);
    private record Pack(Map<String,Object> view, SkillScriptRunner.Runtime runtime, Bundle bundle,
                        Map<String,byte[]> inputs, String entry, List<String> args, List<String> outputs, int timeout) {}
    private record Loaded(String name, String sha256, JsonNode references) {}
    private record Previous(String execution, String key, Output output) {}

    /** 审批只持久化可核对的范围和摘要，正文、项目文件以及材料不会混入审批列表和日志。 */
    public Map<String,Object> prepare(Task task, String skillId, int version, JsonNode args) {
        fields(args, "skillId", "relativePath", "args", "inputs", "outputs", "timeoutSeconds", "reason");
        return pack(task, skillId, version, args, false).view();
    }

    public void verify(Task task, Map<String,Object> script) {
        reviewed(task, script);
    }

    private Pack reviewed(Task task, Map<String,Object> script) {
        JsonNode bound = JSON.valueToTree(script);
        var pack = pack(task, text(bound, "skillId"), number(bound, "skillVersion"), bound, true);
        if (!bound.equals(JSON.valueToTree(pack.view()))) {
            throw new ApiException(409, "SKILL_APPROVAL_STALE", "脚本、解释器或输入发生变化，请重新申请");
        }
        return pack;
    }

    /** 实际执行时从同一批已验证的字节生成副本，校验后不再从项目或来源路径打开输入。 */
    private Pack pack(Task task, String id, int version, JsonNode args, boolean reviewed) {
        if (!"TEXT".equals(task.deliveryType()) || "MONITOR".equals(task.sourceType())
            || !text(args, "skillId").equals(id)) {
            throw denied();
        }
        var loaded = jdbc.query("""
            SELECT s.name,s.sha256,u.references_json FROM task_skill_snapshot s
            JOIN task_skill_context c ON c.task_id=s.task_id AND c.agent_id=s.agent_id
            JOIN task_skill_usage u ON u.task_id=s.task_id AND u.skill_id=s.skill_id AND u.round=c.round
            WHERE s.task_id=? AND s.agent_id=? AND s.skill_id=? AND s.version=? AND u.status='LOADED'
            """, (rs, row) -> new Loaded(rs.getString(1), rs.getString(2), parse(rs.getString(3))),
            task.id(), task.agentId(), id, version).stream().findFirst().orElseThrow(SkillExecutions::denied);
        Bundle bundle = validate(catalog.snapshot(task.agentId(), id, version));
        String entry = text(args, "relativePath");
        if (!bundle.digest().equals(loaded.sha256()) || !bundle.scripts().contains(entry)) {
            throw denied();
        }
        List<String> argv = strings(args, "args");
        String reason = text(args, "reason");
        limit("reason", reason.length(), 4096);
        limit("args", String.join(" ", argv).length(), 12000);
        if (argv.stream().anyMatch(v -> PRIVATE_ARG.matcher(v).find() || !UTF_8.newEncoder().canEncode(v))
            || SENSITIVE.matcher(String.join(" ", argv)).find() || SENSITIVE.matcher(reason).find()) {
            throw denied();
        }
        int timeout = number(args, "timeoutSeconds");
        limit("timeoutSeconds", timeout, SkillScriptRunner.TIMEOUT);
        List<String> outputs = strings(args, "outputs");
        var uniqueNames = new HashSet<String>();
        outputs.forEach(name -> filename(name, uniqueNames));
        var content = new LinkedHashMap<String,byte[]>();
        var inputs = inputs(task, bundle, loaded.references(), args.path("inputs"), reviewed, content);
        var runtime = runner.runtime(entry);
        var view = new LinkedHashMap<String,Object>();
        view.put("skillId", id);
        view.put("skillVersion", version);
        view.put("name", loaded.name());
        view.put("relativePath", entry);
        view.put("runtime", runtime.type());
        view.put("executable", runtime.executable().toString());
        view.put("runtimeSha256", runtime.digest());
        view.put("args", argv);
        view.put("cwd", "本次隔离目录 outputs");
        view.put("inputs", inputs);
        view.put("outputs", outputs);
        view.put("packageSha256", bundle.digest());
        view.put("network", false);
        view.put("timeoutSeconds", timeout);
        view.put("reason", reason);
        view.put("impact", "只读冻结技能及所列输入副本，只写本次输出目录，禁止联网和创建子进程");
        view.put("returnToModel", "执行状态、退出码、脱敏结果摘要");
        return new Pack(view, runtime, bundle, content, entry, argv, outputs, timeout);
    }

    private static List<String> strings(JsonNode args, String key) {
        JsonNode list = args.path(key);
        if (!list.isArray()) {
            throw invalid(key, "请提供字符串数组");
        }
        limit(key, list.size(), MAX_FILES);
        var result = new ArrayList<String>();
        for (JsonNode item : list) {
            if (!item.isTextual()) {
                throw invalid(key, "请提供字符串数组");
            }
            result.add(item.textValue());
        }
        return List.copyOf(result);
    }

    private static void filename(String name, Set<String> used) {
        path(name);
        if (name.contains("/") || !used.add(key(name)) || SENSITIVE.matcher(name).find()) {
            throw badPath();
        }
    }

    private List<Map<String,Object>> inputs(Task task, Bundle bundle, JsonNode references, JsonNode list,
                                            boolean reviewed, Map<String,byte[]> content) {
        if (!list.isArray()) {
            throw invalid("inputs", "请提供输入清单");
        }
        limit("inputs", list.size(), MAX_FILES);
        var used = new HashSet<String>();
        var projectPaths = new ArrayList<String>();
        var outputIds = new ArrayList<String>();
        var read = new HashSet<String>();
        references.forEach(ref -> read.add(ref.textValue()));
        boolean material = false;
        for (JsonNode item : list) {
            if (reviewed) {
                fields(item, "sourceType", "path", "displayName", "sizeBytes", "sha256");
            } else {
                fields(item, "sourceType", "path", "displayName");
            }
            filename(text(item, "displayName"), used);
            String path = item.path("path").textValue();
            switch (text(item, "sourceType")) {
                case "REFERENCE" -> {
                    if (path == null || !references.isArray() || !read.contains(path) || path.startsWith("scripts/")
                        || bundle.files().stream().noneMatch(file -> file.path().equals(path) && file.editable()
                            && ("REFERENCE".equals(file.kind()) || "OTHER".equals(file.kind())))) {
                        throw denied();
                    }
                }
                case "PROJECT" -> {
                    if (task.projectId() == null) {
                        throw denied();
                    }
                    path(path);
                    projectPaths.add(path);
                }
                case "OUTPUT" -> outputIds.add(text(item, "path"));
                case "HANDOFF", "CONTINUATION" -> {
                    String type = "HANDOFF".equals(task.sourceType()) ? "HANDOFF" : "CONTINUATION";
                    if (task.sourceId() == null || !"".equals(path) || !item.path("sourceType").asText().equals(type)) {
                        throw denied();
                    }
                    material = true;
                }
                default -> throw denied();
            }
        }
        // 只按目标任务和当前角色批量读，不能拿任意历史 ID 或源会话充当输入。
        Map<String,byte[]> project = projectPaths.isEmpty() ? Map.of() : projects.readInputs(task.projectId(), projectPaths);
        Map<String,Previous> previous = outputIds.isEmpty() ? Map.of() : previous(task, outputIds);
        byte[] confirmed = material ? confirmed(task) : null;
        var manifest = new ArrayList<Map<String,Object>>();
        long total = 0;
        for (JsonNode item : list) {
            String source = text(item, "sourceType");
            String name = text(item, "displayName");
            String path = item.path("path").textValue();
            byte[] bytes = switch (source) {
                case "REFERENCE" -> bundle.bytes().get(path);
                case "PROJECT" -> project.get(path);
                case "OUTPUT" -> {
                    var prior = previous.get(path);
                    if (prior == null) {
                        throw denied();
                    }
                    yield verified(task.agentId(), prior.execution(), prior.key(), prior.output());
                }
                default -> confirmed;
            };
            if (bytes == null) {
                throw denied();
            }
            total += bytes.length;
            limit("输入字节数", total, MAX_BYTES);
            safeBytes(bytes);
            content.put(name, bytes);
            manifest.add(Map.of("sourceType", source, "path", path, "displayName", name,
                "sizeBytes", bytes.length, "sha256", ArtifactService.digest(bytes)));
        }
        return manifest;
    }

    private byte[] confirmed(Task task) {
        String table = "HANDOFF".equals(task.sourceType()) ? "task_handoff" : "task_continuation";
        return jdbc.query("SELECT content,sha256 FROM " + table + " WHERE id=? AND target_task_id=? AND confirmed_at IS NOT NULL",
            (rs, row) -> {
                byte[] data = rs.getString(1).getBytes(UTF_8);
                if (!ArtifactService.digest(data).equals(rs.getString(2))) {
                    throw denied();
                }
                return data;
            }, task.sourceId(), task.id()).stream().findFirst().orElseThrow(SkillExecutions::denied);
    }

    private Map<String,Previous> previous(Task task, List<String> ids) {
        var results = new LinkedHashMap<String,Previous>();
        jdbc.query("""
            SELECT e.id,e.directory_key,o.id,o.name,o.size_bytes,o.sha256
            FROM skill_execution_output o JOIN skill_execution e ON e.id=o.execution_id
            WHERE o.id IN (SELECT value FROM json_each(?)) AND e.agent_id=? AND e.task_id=? AND e.status='SUCCEEDED'
            """, rs -> {
                var output = new Output(rs.getString(3), rs.getString(4), rs.getInt(5), rs.getString(6), true);
                results.put(output.id(), new Previous(rs.getString(1), rs.getString(2), output));
            }, JSON.valueToTree(ids).toString(), task.agentId(), task.id());
        return results;
    }

    private static JsonNode parse(String json) {
        try {
            return JSON.readTree(json);
        } catch (IOException failure) {
            var error = denied();
            error.initCause(failure);
            throw error;
        }
    }

    private static void safeBytes(byte[] bytes) {
        if (SENSITIVE.matcher(new String(bytes, UTF_8)).find()) {
            throw denied();
        }
    }

    private static ApiException denied() {
        return new ApiException(403, "SKILL_ACTION_DENIED", "脚本参数或输入超出本轮已授权范围");
    }

    static ApiException missingPackage() {
        return new ApiException(404, "SKILL_VERSION_NOT_FOUND", "未找到可核对的脚本审批包");
    }

    /** 绑定旧版本和原审批包摘要，目录同步或改名不会改变审批展示。 */
    Bundle files(String agent, String approval) {
        record Binding(String id, int version, String content, String digest) {}
        var binding = jdbc.query("""
            SELECT s.skill_id,s.skill_version,r.content,r.sha256 FROM approval_request r
            JOIN skill_approval s ON s.approval_id=r.id JOIN task t ON t.id=r.task_id
            JOIN agent a ON a.id=t.agent_id AND a.deleted_at IS NULL
            WHERE r.id=? AND t.agent_id=? AND r.delivery_type='SKILL_SCRIPT'
            """, (rs, i) -> new Binding(rs.getString(1), rs.getInt(2), rs.getString(3), rs.getString(4)),
            approval, agent).stream().findFirst().orElseThrow(SkillExecutions::missingPackage);
        JsonNode payload = parse(binding.content()).path("payload");
        if (!ArtifactService.digest(binding.content().getBytes(UTF_8)).equals(binding.digest())
            || !binding.id().equals(payload.path("skillId").textValue())
            || binding.version() != payload.path("skillVersion").asInt()) {
            throw missingPackage();
        }
        Bundle packageFiles = validate(catalog.snapshot(agent, binding.id(), binding.version()));
        if (!packageFiles.digest().equals(payload.path("packageSha256").textValue())) {
            throw missingPackage();
        }
        return packageFiles;
    }

    /** 与审批领取、任务 SAVING 和步骤领取同事务。审批唯一键杜绝网络重试生成第二个执行。 */
    public String register(Task task, String approval, Map<String,Object> script) {
        String id = UUID.randomUUID().toString();
        if (jdbc.update("""
            INSERT INTO skill_execution(id,agent_id,task_id,project_id,approval_id,skill_id,skill_version,status,created_at)
            SELECT ?,t.agent_id,t.id,t.project_id,r.id,s.skill_id,s.skill_version,'QUEUED',?
            FROM task t JOIN approval_request r ON r.task_id=t.id JOIN skill_approval s ON s.approval_id=r.id
            WHERE t.id=? AND t.agent_id=? AND t.status='SAVING' AND r.id=? AND r.delivery_type='SKILL_SCRIPT'
            AND r.status='APPROVED' AND s.skill_id=? AND s.skill_version=?
            """, id, System.currentTimeMillis(), task.id(), task.agentId(), approval, script.get("skillId"),
            script.get("skillVersion")) != 1) {
            throw denied();
        }
        return id;
    }

    public void dispatch(Task task, String approval, Map<String,Object> script, Consumer<Outcome> settle) {
        Row row = jdbc.query("SELECT e.*" + FROM + " AND e.task_id=? AND e.approval_id=?", ROW, task.agentId(),
            task.id(), approval).stream().findFirst().orElseThrow(SkillExecutions::missing);
        var stop = new AtomicBoolean("CANCELLING".equals(row.status()));
        if (!Set.of("QUEUED", "CANCELLING").contains(row.status()) || stops.putIfAbsent(row.id(), stop) != null) {
            return;
        }
        changed(row, row.status());
        workers.execute(() -> {
            boolean acquired = false;
            try {
                Outcome outcome;
                try {
                    while (!stop.get() && !(acquired = slots.tryAcquire(150, TimeUnit.MILLISECONDS))) {
                        // 排队取消只等当前时间片，不必等前一个执行完毕。
                    }
                    outcome = acquired ? run(row, task, script, stop) : cancelled();
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    outcome = cancelled();
                } catch (IOException | RuntimeException | LinkageError failure) {
                    SafeLog.error(LOG, "技能脚本运行失败 executionId=" + row.id(), failure);
                    outcome = failure instanceof ApiException error
                        ? new Outcome("FAILED", error.code(), null, "脚本范围或输出核验失败")
                        : new Outcome("PENDING_REVIEW", "SKILL_EXECUTION_UNCERTAIN", null, "无法确认执行结果，请人工核对");
                }
                settle.accept(outcome);
                changed(row, terminal(outcome));
                LOG.info("技能脚本已结算 executionId={} status={}", row.id(), terminal(outcome));
            } catch (RuntimeException ex) {
                SafeLog.error(LOG, "技能脚本结算失败，请人工核对 executionId=" + row.id(), ex);
            } finally {
                if (acquired) {
                    slots.release();
                }
                stops.remove(row.id(), stop);
            }
        });
    }

    private Outcome run(Row row, Task task, Map<String,Object> script, AtomicBoolean stop) throws IOException {
        if (jdbc.update("""
            UPDATE skill_execution SET status='RUNNING',started_at=? WHERE id=? AND status='QUEUED'
            AND EXISTS(SELECT 1 FROM task t JOIN agent a ON a.id=t.agent_id JOIN conversation c ON c.id=t.conversation_id
            WHERE t.id=skill_execution.task_id AND t.agent_id=skill_execution.agent_id AND t.status='SAVING'
            AND a.deleted_at IS NULL AND a.enabled=1 AND c.archived_at IS NULL AND c.agent_id=t.agent_id
            AND c.project_id IS t.project_id AND t.project_id IS skill_execution.project_id)
            """, System.currentTimeMillis(), row.id()) != 1) {
            return "CANCELLING".equals(find(row.agentId(), row.id()).status()) ? cancelled()
                : new Outcome("FAILED", "SKILL_ACTION_DENIED", null, "执行权限已变化");
        }
        changed(row, "RUNNING");
        Pack pack = reviewed(task, script);
        Path root = root(row.agentId(), row.id());
        try (var guard = new SkillFiles()) {
            guard.directory(root.getParent(), true);
            Files.createDirectory(root);
            String key = guard.directory(root, false);
            Path path = root.resolve("execution.log");
            try (var log = Files.newOutputStream(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                guard.pin(path, false);
                if (jdbc.update("UPDATE skill_execution SET directory_key=? WHERE id=? AND status IN ('RUNNING','CANCELLING')",
                    key, row.id()) != 1) {
                    throw denied();
                }
                // 管道按行脱敏、限长，SSE 只提示增量。模型只拿固定摘要，不拿 stdout 或 stderr 的内容。
                var output = new MavenOutput(root, new Consumer<>() {
                    private long last;
                    @Override
                    public void accept(String line) {
                        try {
                            log.write(line.getBytes(UTF_8));
                        } catch (IOException failure) {
                            throw new UncheckedIOException(failure);
                        }
                        if (System.nanoTime() - last > 250_000_000) {
                            last = System.nanoTime();
                            events.send("skill.execution.log", Map.of("agentId", row.agentId(), "executionId", row.id()));
                        }
                    }
                });
                WindowsSandbox.Exit exit;
                try {
                    exit = runner.execute(root, pack.runtime(), pack.bundle().bytes(), pack.inputs(), pack.entry(),
                        pack.args(), pack.timeout(), stop::get, output::append);
                } finally {
                    output.finish();
                }
                if (exit.cancelled()) {
                    return new Outcome("CANCELLED", "SKILL_SCRIPT_CANCELLED", null, "脚本已取消", List.of(), output.logTruncated());
                }
                if (exit.timedOut()) {
                    return new Outcome("FAILED", "SKILL_SCRIPT_TIMEOUT", null, "脚本已超时", List.of(), output.logTruncated());
                }
                if (exit.code() != 0) {
                    return new Outcome("FAILED", "SKILL_SCRIPT_FAILED", exit.code(), "解释器返回非零退出码",
                        List.of(), output.logTruncated());
                }
                try {
                    List<Output> verified = collect(root, pack.outputs());
                    return new Outcome("COMPLETED", null, 0, "脚本执行成功，已核验 " + verified.size() + " 个输出文件",
                        verified, output.logTruncated());
                } catch (IOException | ApiException ex) {
                    SafeLog.error(LOG, "技能脚本产出核验失败 executionId=" + row.id(), ex);
                    return new Outcome("FAILED", "SKILL_OUTPUT_INVALID", 0, "产出缺失或未通过核验",
                        List.of(), output.logTruncated());
                }
            }
        }
    }

    /** 输出必须与获批文件名集合完全相符，目录、链接、未声明的文件、缺失产出都不视为成功。 */
    static List<Output> collect(Path root, List<String> expected) throws IOException {
        var names = new HashSet<>(expected);
        var verified = new ArrayList<Output>();
        long total = 0;
        Path folder = root.resolve("outputs");
        try (var guard = new SkillFiles()) {
            guard.directory(folder, false);
            try (var files = Files.newDirectoryStream(folder)) {
                for (Path file : files) {
                    String name = file.getFileName().toString();
                    if (!names.remove(name)) {
                        throw denied();
                    }
                    byte[] data = SkillFiles.read(folder, name);
                    total += data.length;
                    limit("输出字节数", total, MAX_BYTES);
                    safeBytes(data);
                    verified.add(new Output(UUID.randomUUID().toString(), name, data.length,
                        ArtifactService.digest(data), true));
                }
            }
        }
        if (!names.isEmpty()) {
            throw denied();
        }
        return List.copyOf(verified);
    }

    private static Outcome cancelled() {
        return new Outcome("CANCELLED", "SKILL_SCRIPT_CANCELLED", null, "脚本已取消");
    }

    private static String terminal(Outcome result) {
        if ("SKILL_SCRIPT_TIMEOUT".equals(result.errorCode())) {
            return "TIMED_OUT";
        }
        return "COMPLETED".equals(result.status()) ? "SUCCEEDED" : result.status();
    }

    /** 与审批、任务、步骤一同结算，禁止重复回调修改状态或发布重复产物。 */
    public void finish(String approval, Outcome result) {
        if (jdbc.update("""
            UPDATE skill_execution SET status=?,error_code=?,exit_code=?,summary=?,truncated=?,finished_at=?
            WHERE approval_id=? AND status IN ('RUNNING','QUEUED','CANCELLING')
            """, terminal(result), result.errorCode(), result.exitCode(), result.summary(), result.truncated(),
            System.currentTimeMillis(), approval) != 1) {
            throw denied();
        }
        if (!result.outputs().isEmpty() && "COMPLETED".equals(result.status())) {
            jdbc.batchUpdate("""
                INSERT INTO skill_execution_output(id,execution_id,name,size_bytes,sha256)
                SELECT ?,id,?,?,? FROM skill_execution WHERE approval_id=? AND status='SUCCEEDED'
                """, result.outputs(), 50, (statement, file) -> {
                    statement.setString(1, file.id());
                    statement.setString(2, file.name());
                    statement.setInt(3, file.sizeBytes());
                    statement.setString(4, file.sha256());
                    statement.setString(5, approval);
                });
        }
    }

    public void recover() {
        int count = jdbc.update("""
            UPDATE skill_execution SET status='PENDING_REVIEW',error_code='SKILL_EXECUTION_UNCERTAIN',
                finished_at=?,summary='服务中断，请人工核对执行结果'
            WHERE status IN ('QUEUED','RUNNING','CANCELLING')
            """, System.currentTimeMillis());
        if (count > 0) {
            LOG.warn("中断的技能脚本转人工核对 count={}", count);
        }
    }

    public Page list(String agent, String task, String skill, String status, int page, int pageSize) {
        long start = (page - 1L) * pageSize;
        if (page < 1 || pageSize < 1 || pageSize > 100) {
            throw new ApiException(400, "BAD_REQUEST", "页码从 1 开始，每页最多 100 条");
        }
        var args = new ArrayList<Object>();
        args.add(agent);
        String where = FROM;
        if (task != null) {
            where += " AND e.task_id=?";
            args.add(task);
        }
        if (skill != null) {
            where += " AND e.skill_id=?";
            args.add(skill);
        }
        if (status != null) {
            where += " AND e.status=?";
            args.add(status);
        }
        long total = jdbc.queryForObject("SELECT count(*)" + where, Long.class, args.toArray());
        if (total <= start) {
            return new Page(List.of(), total, page, pageSize);
        }
        args.add(pageSize);
        args.add(start);
        var rows = jdbc.query("SELECT e.*" + where + " ORDER BY e.created_at DESC,e.id LIMIT ? OFFSET ?",
            ROW, args.toArray());
        return new Page(rows.stream().map(row -> row.response(List.of())).toList(), total, page, pageSize);
    }

    private Row find(String agent, String id) {
        return jdbc.query("SELECT e.*" + FROM + " AND e.id=?", ROW, agent, id).stream().findFirst()
            .orElseThrow(SkillExecutions::missing);
    }

    private static ApiException missing() {
        return new ApiException(404, "SKILL_EXECUTION_NOT_FOUND", "无法找到对应执行或产物");
    }

    private List<Output> outputs(Row row) {
        if (!"SUCCEEDED".equals(row.status())) {
            return List.of();
        }
        return jdbc.query("""
            SELECT id,name,size_bytes,sha256 FROM skill_execution_output WHERE execution_id=? ORDER BY name
            """, (rs, i) -> new Output(rs.getString(1), rs.getString(2), rs.getInt(3), rs.getString(4), true), row.id());
    }

    public Execution get(String agent, String id) {
        Row row = find(agent, id);
        return row.response(outputs(row).stream().map(file -> {
            try {
                verified(agent, id, row.directoryKey(), file);
                return file;
            } catch (ApiException unavailable) {
                return new Output(file.id(), file.name(), file.sizeBytes(), file.sha256(), false);
            }
        }).toList());
    }

    public Download download(String agent, String id, String outputId) {
        Row row = find(agent, id);
        var file = outputs(row).stream().filter(item -> item.id().equals(outputId)).findFirst()
            .orElseThrow(SkillExecutions::missing);
        return new Download(file.name(), verified(agent, id, row.directoryKey(), file));
    }

    private Path root(String agent, String id) {
        path(agent);
        path(id);
        if (agent.contains("/") || id.contains("/")) {
            throw denied();
        }
        return directory.resolve(agent).resolve(id);
    }

    private byte[] verified(String agent, String id, String identity, Output file) {
        Path root = root(agent, id);
        try (var guard = new SkillFiles()) {
            if (!guard.directory(root, false).equals(identity) || file.name().contains("/")) {
                throw missing();
            }
            byte[] bytes = SkillFiles.read(root.resolve("outputs"), file.name());
            if (bytes.length != file.sizeBytes() || !file.sha256().equals(ArtifactService.digest(bytes))) {
                throw missing();
            }
            return bytes;
        } catch (IOException ex) {
            var unavailable = missing();
            unavailable.initCause(ex);
            throw unavailable;
        }
    }

    public CommandExecutions.Logs logs(String agent, String id, long cursor, int limit) {
        Row row = find(agent, id);
        if (row.directoryKey() == null) {
            if (cursor != 0 || limit < 4 || limit > 65536) {
                throw new ApiException(400, "INVALID_CURSOR", "请核对日志游标及读取长度");
            }
            return new CommandExecutions.Logs("", 0, false, row.truncated());
        }
        Path root = root(agent, id);
        Path path = root.resolve("execution.log");
        try (var guard = new SkillFiles()) {
            if (!guard.directory(root, false).equals(row.directoryKey())) {
                throw missing();
            }
            guard.pin(path, false);
            return CommandExecutions.readLogs(path, row.truncated(), cursor, limit);
        } catch (IOException ex) {
            var unavailable = missing();
            unavailable.initCause(ex);
            throw unavailable;
        }
    }

    public Execution cancel(String agent, String id) {
        transactions.executeWithoutResult(tx -> {
            Row row = find(agent, id);
            if (!Set.of("CANCELLING", "CANCELLED").contains(row.status()) && jdbc.update("""
                UPDATE skill_execution SET status='CANCELLING' WHERE id=? AND agent_id=? AND status IN ('QUEUED','RUNNING')
                """, id, agent) != 1) {
                throw new ApiException(409, "SKILL_EXECUTION_FINISHED", "当前执行已结束");
            }
        });
        AtomicBoolean stop = stops.get(id);
        if (stop != null) {
            stop.set(true);
        }
        Row row = find(agent, id);
        changed(row, row.status());
        return row.response(List.of());
    }

    private void changed(Row row, String status) {
        events.send("skill.execution.changed", Map.of("agentId", row.agentId(), "taskId", row.taskId(),
            "executionId", row.id(), "approvalId", row.approvalId(), "status", status));
    }

    @PreDestroy
    public void shutdown() {
        stops.values().forEach(stop -> stop.set(true));
        workers.close();
    }
}
