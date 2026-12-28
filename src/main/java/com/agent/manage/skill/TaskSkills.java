package com.agent.manage.skill;

import com.agent.manage.auth.AuthService;
import com.agent.manage.codex.CodexEngine;
import com.agent.manage.common.ApiException;
import com.agent.manage.common.Events;
import com.agent.manage.project.ProjectTurn;
import com.agent.manage.skill.SkillResolver.Resolved;
import com.agent.manage.skill.SkillService.Item;
import com.agent.manage.task.TaskStore.Task;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import static com.agent.manage.skill.SkillVersions.json;
import static com.agent.manage.skill.SkillVersions.map;

/** 选择与入队同事务，解析目录与冻结版本同事务。磁盘校验和匹配轮次均在写事务外进行。 */
@Service
public class TaskSkills {
    private static final Logger LOG = LoggerFactory.getLogger(TaskSkills.class);
    private static final ObjectMapper JSON = new ObjectMapper()
        .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final SkillService catalog;
    private final CodexEngine engine;
    private final SkillApprovals approvals;
    private final Events events;

    public TaskSkills(JdbcTemplate jdbc, TransactionTemplate transactions, @Lazy SkillService catalog,
                      CodexEngine engine, @Lazy SkillApprovals approvals, Events events) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.catalog = catalog;
        this.engine = engine;
        this.approvals = approvals;
        this.events = events;
    }

    private record Context(String mode, String state, int round, Long frozenAt, String errorCode) {}
    private record Candidate(String skillId, String name, String description) {}
    private record Choice(String id, String scope, String name, int version, String trigger, boolean available) {}

    private Context context(String agent, String id) {
        return jdbc.query("""
            SELECT mode,state,round,frozen_at,error_code FROM task_skill_context WHERE task_id=? AND agent_id=?
            """, (r, i) -> new Context(r.getString(1), r.getString(2), r.getInt(3),
            (Long) r.getObject(4), r.getString(5)), id, agent).stream().findFirst().orElse(null);
    }

    public void refresh(String agent) {
        catalog.refreshVisible(agent);
    }

    public SkillResolver.Result resolve(String agent, String input, List<String> selected, String mode) {
        if ("OFF".equals(mode)) {
            return SkillResolver.resolve(input, selected, mode, List.of());
        }
        refresh(agent);
        return SkillResolver.resolve(input, selected, mode, catalog.effective(agent));
    }

    /** 模型为空表示平台的主动命令预览。交接与续接的 goal 只含本次指令，绝不解析已确认材料。 */
    public void recordSubmission(Task task, SkillResolver.Selection selection) {
        boolean applicable = task.model() != null;
        boolean monitor = "MONITOR".equals(task.sourceType());
        boolean off = selection != null && "OFF".equals(selection.mode());
        List<Item> visible = !applicable || monitor || off ? List.of() : catalog.effective(task.agentId());
        var parsed = SkillResolver.submit(monitor || !applicable ? "" : task.goal(), selection, visible);
        String state = !applicable ? "NOT_APPLICABLE" : off ? "OFF" : "PENDING";
        jdbc.update("INSERT INTO task_skill_context(task_id,agent_id,mode,state) VALUES(?,?,?,?)",
            task.id(), task.agentId(), parsed.mode(), state);
        pin(task, parsed.resolved(), true);
        changed(task, state);
    }

    /** 单条查询绑定版本摘要，候选也会阻止并发删除。匹配结束立刻释放未入选项。 */
    private void pin(Task task, List<Resolved> rows, boolean submission) {
        if (rows.isEmpty()) {
            return;
        }
        int inserted = jdbc.update("""
            INSERT INTO task_skill_snapshot(task_id,skill_id,agent_id,scope,name,submitted_version,
                                            version,trigger,position,sha256)
            SELECT ?,s.id,?,s.scope,s.name,CASE WHEN ? THEN v.version END,v.version,
                   json_extract(j.value,'$.trigger'),j.key,v.sha256
            FROM json_each(?) j JOIN skill s ON s.id=json_extract(j.value,'$.skillId')
            JOIN skill_version v ON v.skill_id=s.id AND v.version=json_extract(j.value,'$.version')
            WHERE (s.agent_id IS NULL OR s.agent_id=?) AND s.health='READY' AND s.enabled=1
            AND s.name=json_extract(j.value,'$.name') AND s.version=v.version
            """, task.id(), task.agentId(), submission, json(rows), task.agentId());
        if (inserted != rows.size()) {
            throw SkillResolver.changed();
        }
    }

    /** 读取的是已钉住的版本，后续轮次不重新检查当前开关，也不跟随同名覆盖。 */
    private List<Choice> choices(String agent, String id) {
        return jdbc.query("""
            SELECT x.skill_id,x.scope,x.name,x.version,x.trigger,
                   v.sha256=x.sha256 AND s.health<>'CLEANUP_PENDING' AND (s.agent_id IS NULL OR s.agent_id=x.agent_id)
            FROM task_skill_snapshot x LEFT JOIN skill s ON s.id=x.skill_id
            LEFT JOIN skill_version v ON v.skill_id=x.skill_id AND v.version=x.version
            WHERE x.task_id=? AND x.agent_id=? ORDER BY x.position
            """, (r, i) -> new Choice(r.getString(1), r.getString(2), r.getString(3), r.getInt(4),
            r.getString(5), r.getBoolean(6)), id, agent);
    }

    /** 首次出队只允许同 ID、同名且仍生效的显式技能升到新内容版本。重新关联即使字节不变也须重选。 */
    private List<Candidate> freeze(Task task, String mode) {
        List<Item> visible = catalog.effective(task.agentId());
        if ("EXPLICIT".equals(mode)) {
            List<Choice> selected = choices(task.agentId(), task.id());
            var byId = visible.stream().collect(Collectors.toMap(Item::id, Function.identity()));
            if (selected.isEmpty() || selected.stream().anyMatch(item -> !item.available()
                || !byId.containsKey(item.id()) || !byId.get(item.id()).name().equals(item.name()))
                || jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM task_skill_snapshot x JOIN skill_operation o ON o.skill_id=x.skill_id
                    WHERE x.task_id=? AND o.action='RELINK' AND o.status='APPLIED' AND o.created_at>=?)
                """, Boolean.class, task.id(), task.createdAt())) {
                throw SkillResolver.changed();
            }
            if (jdbc.update("""
                UPDATE task_skill_snapshot AS x SET version=v.version,sha256=v.sha256
                FROM skill s JOIN skill_version v ON s.id=v.skill_id AND s.version=v.version
                WHERE x.task_id=? AND x.agent_id=? AND x.skill_id=s.id
                """, task.id(), task.agentId()) != selected.size()) {
                throw missing();
            }
            return List.of();
        }
        List<Candidate> candidates = visible.stream().map(i -> new Candidate(i.id(), i.name(), i.description())).toList();
        if (json(candidates).length() > 128 * 1024) {
            throw capacity();
        }
        pin(task, visible.stream().map(i -> new Resolved(i.id(), i.name(), i.version(), "AUTO")).toList(), false);
        return candidates;
    }

    /** 独立匹配轮次不能访问项目、上下文、用户历史、监控读数和任何正文。 */
    private void match(Task task, AuthService.Lease lease, String goal, List<Candidate> candidates) {
        try {
            String input = json(Map.of("goal", goal, "candidates", candidates));
            String answer = engine.match(task.agentId(), lease.token(), lease.generation(), task.model(),
                task.reasoningEffort(), input);
            var ids = parseMatch(answer, candidates.stream().map(Candidate::skillId).collect(Collectors.toSet()));
            transactions.executeWithoutResult(tx -> {
                String selected = json(ids);
                jdbc.update("""
                    DELETE FROM task_skill_snapshot WHERE task_id=? AND skill_id NOT IN (SELECT value FROM json_each(?))
                    """, task.id(), selected);
                jdbc.update("""
                    UPDATE task_skill_snapshot AS s SET position=j.key FROM json_each(?) j
                    WHERE s.task_id=? AND s.skill_id=j.value
                    """, selected, task.id());
            });
        } catch (RuntimeException failure) {
            // 未确认候选决不能成为失败的使用项或持续阻塞删除。
            jdbc.update("DELETE FROM task_skill_snapshot WHERE task_id=? AND trigger='AUTO'", task.id());
            throw failure;
        }
    }

    static List<String> parseMatch(String raw, Set<String> allowed) {
        try {
            JsonNode result = raw == null ? null : JSON.readTree(raw);
            if (result != null && result.isObject() && result.size() == 1 && result.path("skillIds").isArray()) {
                Set<String> ids = new LinkedHashSet<>();
                for (JsonNode id : result.path("skillIds")) {
                    if (!id.isTextual() || !allowed.contains(id.textValue()) || !ids.add(id.textValue())) {
                        throw badResponse();
                    }
                }
                if (ids.size() <= SkillResolver.MAX_SELECTED) {
                    return List.copyOf(ids);
                }
            }
        } catch (IOException invalid) {
            var failure = badResponse();
            failure.initCause(invalid);
            throw failure;
        }
        throw badResponse();
    }

    /** 只在首次执行前同步，准备继续时只读取原版本。旧任务无记录，保留 P6 路径。 */
    public SkillTurn prepare(Task task, AuthService.Lease lease, String goal, ProjectTurn project) {
        Context prior = context(task.agentId(), task.id());
        if (prior == null) {
            requireLegacy(task.agentId(), task.id());
            return null;
        }
        if ("OFF".equals(prior.state()) || "NOT_APPLICABLE".equals(prior.state())) {
            return null;
        }
        boolean first = prior.frozenAt() == null;
        if (first) {
            refresh(task.agentId());
        }
        List<Candidate> candidates = transactions.execute(tx -> {
            if (jdbc.update("""
                UPDATE task_skill_context SET round=round+1,frozen_at=COALESCE(frozen_at,?),state='PENDING',error_code=NULL
                WHERE task_id=? AND agent_id=? AND round=? AND EXISTS(SELECT 1 FROM task WHERE id=? AND status='RUNNING')
                """, System.currentTimeMillis(), task.id(), task.agentId(), prior.round(), task.id()) != 1) {
                throw new ApiException(409, "NOT_RUNNING", "任务已结束或技能轮次已变化");
            }
            return first ? freeze(task, prior.mode()) : List.of();
        });
        if (!candidates.isEmpty()) {
            match(task, lease, goal, candidates);
        }
        int round = prior.round() + 1;
        List<Choice> selected = choices(task.agentId(), task.id());
        boolean controlled = jdbc.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM conversation c JOIN skill_thread s ON s.conversation_id=c.id AND s.thread_id=c.thread_id
            WHERE c.agent_id=? AND c.id=?)
            """, Boolean.class, task.agentId(), task.conversationId());
        if (selected.isEmpty()) {
            if ("EXPLICIT".equals(prior.mode())) {
                throw missing();
            }
            state(task, round, "NO_MATCH", null);
            return new SkillTurn(task, round, project, this, controlled ? approvals : null, List.of(), Map.of());
        }

        var packages = packages(task.agentId(), selected);
        if (packages.isEmpty() || packages.size() != selected.size() && "EXPLICIT".equals(prior.mode())) {
            throw missing();
        }
        var references = new HashMap<String, List<String>>();
        var scripts = new HashMap<String, List<String>>();
        jdbc.query("""
            SELECT f.skill_id,f.path,f.kind FROM task_skill_snapshot x JOIN skill_version_file f
            ON f.skill_id=x.skill_id AND f.version=x.version WHERE x.task_id=? AND x.agent_id=?
              AND (f.kind='SCRIPT' OR (f.editable=1 AND f.kind IN ('REFERENCE','OTHER') AND f.path NOT LIKE 'scripts/%'))
            ORDER BY f.skill_id,f.path
            """, rs -> {
            var paths = "SCRIPT".equals(rs.getString(3)) ? scripts : references;
            paths.computeIfAbsent(rs.getString(1), id -> new ArrayList<>()).add(rs.getString(2));
        }, task.id(), task.agentId());
        List<SkillTurn.Entry> entries = new ArrayList<>();
        var readable = new HashMap<String, Map<String, byte[]>>();
        for (Choice choice : selected) {
            String id = choice.id();
            var bundle = packages.get(id);
            if (bundle == null) {
                continue;
            }
            var paths = references.getOrDefault(id, List.of());
            readable.put(id, paths.stream().collect(Collectors.toMap(Function.identity(), bundle::get)));
            entries.add(new SkillTurn.Entry(id, choice.name(), choice.scope(), choice.version(),
                new String(bundle.get("SKILL.md"), StandardCharsets.UTF_8), paths, scripts.getOrDefault(id, List.of())));
        }
        // P6 线程可直接接收完整正文，但不能补注册 dynamicTools。需要引用或脚本时禁止静默降级。
        if (!controlled && (!references.isEmpty() || !scripts.isEmpty())) {
            throw new ApiException(409, "SKILL_UNAVAILABLE", "原会话无法恢复技能工具，请在新会话继续");
        }
        var turn = new SkillTurn(task, round, project, this, controlled ? approvals : null, entries, readable);
        if (turn.context().length() > 128 * 1024) {
            throw capacity();
        }
        return turn;
    }

    /** 缺失和清理中的历史版本绝不回落到当前版。 */
    private Map<String, Map<String, byte[]>> packages(String agent, List<Choice> selected) {
        Map<String, Integer> versions = new LinkedHashMap<>();
        selected.stream().filter(Choice::available).forEach(item -> versions.put(item.id(), item.version()));
        return versions.isEmpty() ? Map.of() : catalog.snapshots(agent, versions);
    }

    /** 旧任务从未拥有技能操作。带有技能步骤但快照丢失的任务不能伪装成旧版继续。 */
    private void requireLegacy(String agent, String id) {
        if (!jdbc.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM task t WHERE t.id=? AND t.agent_id=?
                AND NOT EXISTS(SELECT 1 FROM task_step s WHERE s.task_id=t.id AND s.kind IN ('SKILL_CHANGE','SKILL_SCRIPT')))
            """, Boolean.class, id, agent)) {
            throw missing();
        }
    }

    public void requireContinuable(String agent, String id) {
        Context current = context(agent, id);
        if (current == null) {
            requireLegacy(agent, id);
            return;
        }
        if ("NOT_APPLICABLE".equals(current.state()) || "OFF".equals(current.state())
            || "NO_MATCH".equals(current.state())) {
            return;
        }
        List<Choice> selected = choices(agent, id);
        if (!"LOADED".equals(current.state()) || selected.isEmpty() || packages(agent, selected).size() != selected.size()) {
            throw missing();
        }
    }

    /** 按实际交给模型的清单计数；自动匹配缺失部分版本时，保留其余项成功加载的证据。 */
    void loaded(Task task, int round, List<SkillTurn.Entry> entries) {
        transactions.executeWithoutResult(tx -> {
            String ids = json(entries.stream().map(SkillTurn.Entry::skillId).toList());
            int total = jdbc.update("""
                INSERT INTO task_skill_usage(task_id,skill_id,round,status,loaded_at,error_code)
                SELECT s.task_id,s.skill_id,c.round,CASE WHEN j.value IS NULL THEN 'FAILED' ELSE 'LOADED' END,
                    CASE WHEN j.value IS NOT NULL THEN ? END,CASE WHEN j.value IS NULL THEN 'SKILL_SNAPSHOT_MISSING' END
                FROM task_skill_snapshot s JOIN task_skill_context c ON c.task_id=s.task_id
                LEFT JOIN json_each(?) j ON j.value=s.skill_id
                WHERE s.task_id=? AND s.agent_id=? AND c.round=? AND c.state='PENDING'
                """, System.currentTimeMillis(), ids, task.id(), task.agentId(), round);
            if (total < entries.size()) {
                throw missing();
            }
            boolean partial = total > entries.size();
            state(task, round, partial ? "FAILED" : "LOADED", partial ? "SKILL_SNAPSHOT_MISSING" : null);
        });
        LOG.info("本轮已加载技能 agentId={} taskId={} round={} count={}", task.agentId(), task.id(), round, entries.size());
    }

    private void state(Task task, int round, String state, String error) {
        if (jdbc.update("""
            UPDATE task_skill_context SET state=?,error_code=? WHERE task_id=? AND agent_id=? AND round=?
            """, state, error, task.id(), task.agentId(), round) != 1) {
            throw missing();
        }
        changed(task, state);
    }

    void references(Task task, int round, String id, Set<String> paths) {
        if (jdbc.update("""
            UPDATE task_skill_usage SET references_json=? WHERE task_id=? AND round=? AND skill_id=? AND status='LOADED'
            """, json(paths), task.id(), round, id) != 1) {
            throw missing();
        }
        changed(task, context(task.agentId(), task.id()).state());
    }

    /** 结束未提交正文的轮次。任务在加载成功之后失败，不改写实际加载结果。 */
    public void failed(Task task, String code) {
        Context context = context(task.agentId(), task.id());
        if (context == null || !"PENDING".equals(context.state())) {
            return;
        }
        jdbc.update("""
            INSERT INTO task_skill_usage(task_id,skill_id,round,status,error_code)
            SELECT task_id,skill_id,?,'FAILED',? FROM task_skill_snapshot WHERE task_id=? AND agent_id=?
            """, Math.max(1, context.round()), code, task.id(), task.agentId());
        state(task, context.round(), "FAILED", code);
    }

    /** 中断时自动候选尚无加载回执，不能计为实际使用。第二轮起保留原任务快照。 */
    public void recover() {
        jdbc.update("""
            DELETE FROM task_skill_snapshot WHERE trigger='AUTO' AND task_id IN (
                SELECT c.task_id FROM task t JOIN task_skill_context c ON c.task_id=t.id
                WHERE t.status IN ('RUNNING','INTERRUPTING') AND c.round=1 AND c.state='PENDING')
            """);
        jdbc.update("""
            INSERT INTO task_skill_usage(task_id,skill_id,round,status,error_code)
            SELECT s.task_id,s.skill_id,MAX(1,c.round),'FAILED','SERVICE_RESTART'
            FROM task t JOIN task_skill_context c ON t.id=c.task_id JOIN task_skill_snapshot s ON s.task_id=t.id
            WHERE t.status IN ('RUNNING','INTERRUPTING') AND c.state='PENDING'
            """);
        jdbc.update("""
            UPDATE task_skill_context SET state='FAILED',error_code='SERVICE_RESTART'
            WHERE state='PENDING' AND task_id IN (SELECT id FROM task WHERE status IN ('RUNNING','INTERRUPTING'))
            """);
    }

    /** 按轮次读历史，技能源只参与跳转判断，不能覆盖历史名称、版本或归属。 */
    @Transactional(readOnly = true)
    public Map<String, Object> history(Task task) {
        Context c = context(task.agentId(), task.id());
        var result = map("taskId", task.id(), "agentId", task.agentId(), "mode", c == null ? null : c.mode(),
            "state", c == null ? "UNRECORDED" : c.state(), "frozenAt", c == null ? null : c.frozenAt(),
            "errorCode", c == null ? null : c.errorCode(), "items", List.of());
        if (c == null || c.round() == 0 && !"FAILED".equals(c.state())) {
            return result;
        }
        record Key(int round, String id) {}
        var approvalIds = new HashMap<Key,List<String>>();
        var executionIds = new HashMap<Key,List<String>>();
        jdbc.query("""
            SELECT s.round,s.skill_id,a.id,e.id FROM approval_request a
            JOIN skill_approval s ON s.approval_id=a.id LEFT JOIN skill_execution e ON e.approval_id=a.id
            JOIN task t ON t.id=a.task_id WHERE a.task_id=? AND t.agent_id=? ORDER BY a.version
            """, rs -> {
            Key key = new Key(rs.getInt(1), rs.getString(2));
            approvalIds.computeIfAbsent(key, k -> new ArrayList<>()).add(rs.getString(3));
            if (rs.getString(4) != null) {
                executionIds.computeIfAbsent(key, k -> new ArrayList<>()).add(rs.getString(4));
            }
        }, task.id(), task.agentId());
        result.put("items", jdbc.query("""
            SELECT x.skill_id,x.scope,x.name,x.submitted_version,x.version,x.trigger,u.round,u.status,u.loaded_at,
                   u.error_code,u.references_json,v.sha256=x.sha256 AND s.health<>'CLEANUP_PENDING'
            FROM task_skill_usage u JOIN task_skill_snapshot x ON x.task_id=u.task_id AND x.skill_id=u.skill_id
            LEFT JOIN skill s ON s.id=x.skill_id AND (s.agent_id=x.agent_id OR s.agent_id IS NULL)
            LEFT JOIN skill_version v ON v.skill_id=s.id AND v.version=x.version
            WHERE x.task_id=? AND x.agent_id=? ORDER BY u.round,x.position
            """, (r, i) -> {
            Key key = new Key(r.getInt(7), r.getString(1));
            try {
                return map("skillId", key.id(), "scope", r.getString(2), "name", r.getString(3),
                    "submittedVersion", r.getObject(4), "version", r.getInt(5), "trigger", r.getString(6),
                    "round", key.round(), "status", r.getString(8), "loadedAt", r.getObject(9),
                    "errorCode", r.getString(10), "references", JSON.readValue(r.getString(11), String[].class),
                    "sourceAvailable", r.getBoolean(12), "approvalIds", approvalIds.getOrDefault(key, List.of()),
                    "executionIds", executionIds.getOrDefault(key, List.of()));
            } catch (IOException error) {
                throw SkillVersions.storage(error);
            }
        }, task.id(), task.agentId()));
        return result;
    }

    private void changed(Task task, String state) {
        Runnable send = () -> events.send("task.skills.changed", Map.of("agentId", task.agentId(),
            "conversationId", task.conversationId(), "taskId", task.id(), "state", state));
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            send.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                send.run();
            }
        });
    }

    private static ApiException missing() {
        return new ApiException(409, "SKILL_SNAPSHOT_MISSING", "原技能快照不可用，请另发新任务");
    }

    private static ApiException capacity() {
        return new ApiException(413, "SKILL_LIMIT_EXCEEDED", "技能目录或本轮正文超出模型输入预算，请减少内容");
    }

    private static ApiException badResponse() {
        return new ApiException(502, "SKILL_MATCH_FAILED", "技能匹配结果无法核验，未发送正式任务");
    }
}
