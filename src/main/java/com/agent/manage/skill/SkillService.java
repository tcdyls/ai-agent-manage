package com.agent.manage.skill;

import com.agent.manage.common.ApiException;
import com.agent.manage.common.Events;
import com.agent.manage.common.SafeLog;
import com.agent.manage.config.PlatformProperties;
import com.agent.manage.skill.SkillSources.Link;
import com.agent.manage.skill.SkillSources.Root;
import com.agent.manage.skill.SkillValidator.Bundle;
import com.agent.manage.skill.SkillVersions.Stored;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.DataClassRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import static com.agent.manage.skill.SkillValidator.*;
import static com.agent.manage.skill.SkillVersions.*;

/** 写操作与删除、关联、项目登记在同一实例锁内串行。目录 I/O 在数据库短事务外完成。 */
@Service
public class SkillService {
    private static final Logger LOG = LoggerFactory.getLogger(SkillService.class);
    private static final String ITEMS = """
        SELECT id,scope,agent_id,source,name,description,version,revision,enabled,health,has_scripts,updated_at FROM skill
        """;
    private static final String ORDER = " ORDER BY updated_at DESC,id";
    private static final DataClassRowMapper<Item> ITEM = new DataClassRowMapper<>(Item.class);
    private static final DataClassRowMapper<Link> LINK = new DataClassRowMapper<>(Link.class);
    final JdbcTemplate jdbc;
    final SkillVersions versions;
    final SkillSources sources;
    final SkillPreviews previews;
    final SkillScans scans;
    final TransactionTemplate tx;
    private final Events events;

    public SkillService(JdbcTemplate jdbc, TransactionTemplate tx, PlatformProperties props, Events events) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.events = events;
        var data = props.dataDir().toAbsolutePath().normalize();
        versions = new SkillVersions(jdbc, data.resolve("skills"));
        sources = new SkillSources(data);
        previews = new SkillPreviews(this);
        scans = new SkillScans(this);
    }

    public record Item(String id, String scope, String agentId, String source, String name, String description,
                       int version, int revision, boolean enabled, String health, boolean hasScripts, long updatedAt) {}

    /** 先阻断上次崩溃时未完成核验的外部写回，再核对孤立版本。不会在启动时访问外部源目录。 */
    @jakarta.annotation.PostConstruct
    void recover() {
        jdbc.update("""
            UPDATE skill SET health='UNREADABLE',revision=revision+1,updated_at=?
            WHERE id IN (SELECT skill_id FROM skill_link WHERE error_code='SKILL_WRITE_UNCERTAIN')
            AND health NOT IN ('UNREADABLE','CLEANUP_PENDING')
            """, System.currentTimeMillis());
        versions.recover();
    }

    static ApiException missing() {
        return new ApiException(404, "SKILL_NOT_FOUND", "技能不存在");
    }

    static ApiException unavailable() {
        return new ApiException(409, "SKILL_UNAVAILABLE", "技能暂不可用，请检查关联来源或待清理项");
    }

    static ApiException nameConflict() {
        return new ApiException(409, "SKILL_NAME_CONFLICT", "目标空间已有同名技能，请改名或取消");
    }

    static ApiException stale() {
        return new ApiException(409, "SKILL_APPROVAL_STALE", "技能建议已失效，请重新核对");
    }

    static ApiException expired() {
        return new ApiException(409, "SKILL_PREVIEW_EXPIRED", "预览已过期、已消费或不属于此空间，请重新预览");
    }

    static String scope(String owner) {
        return owner == null ? "PUBLIC" : "PRIVATE";
    }

    /** 项目可由任一角色查阅，即使某个关联技能已经停用也不能重叠。 */
    public static void checkProjectRoot(JdbcTemplate jdbc, Path path, String key) {
        var roots = jdbc.query("SELECT root_path,root_key FROM skill_link",
            (row, n) -> new Root(null, row.getString(1), row.getString(2)));
        for (var root : roots) {
            if (root.key().equals(key) || SkillSources.overlap(path, Path.of(root.path()))) {
                throw SkillSources.conflict();
            }
        }
    }

    boolean agent(String owner) {
        if (owner == null) {
            return true;
        }
        return jdbc.queryForList("SELECT enabled FROM agent WHERE id=? AND deleted_at IS NULL",
            Integer.class, owner).stream().findFirst().orElseThrow(SkillService::missing) == 1;
    }

    Item item(String owner, String id) {
        agent(owner);
        var value = jdbc.query(ITEMS + " WHERE id=? AND agent_id IS ?", ITEM, id, owner)
            .stream().findFirst().orElseThrow(SkillService::missing);
        if ("CLEANUP_PENDING".equals(value.health())) {
            throw unavailable();
        }
        return value;
    }

    Link link(String id) {
        return jdbc.query("SELECT * FROM skill_link WHERE skill_id=?", LINK, id).stream().findFirst().orElse(null);
    }

    void unique(String owner, String name, String exclude) {
        if (jdbc.queryForObject("SELECT count(*) FROM skill WHERE agent_id IS ? AND name_key=? AND id IS NOT ?",
            Integer.class, owner, key(name), exclude) != 0) {
            throw nameConflict();
        }
    }

    private static boolean matches(Item item, String q) {
        if (q == null || q.isBlank()) {
            return true;
        }
        String needle = key(q.strip());
        return key(item.name()).contains(needle) || key(item.description()).contains(needle);
    }

    Map<String, Object> list(String owner, String q, String source, Boolean enabled, String health, int page, int size) {
        agent(owner);
        if (source != null && !Set.of("CREATED", "IMPORTED", "LINKED", "COPIED").contains(source)
            || health != null && !Set.of("READY","MISSING","REPLACED","INVALID","CONFLICT","UNREADABLE","CLEANUP_PENDING").contains(health)) {
            throw invalid("filter", "来源或健康状态无效");
        }
        var all = jdbc.query(ITEMS + " WHERE agent_id IS ?" + ORDER, ITEM, owner);
        return page(all.stream().filter(i -> matches(i, q))
            .filter(i -> source == null || source.equals(i.source()))
            .filter(i -> health == null || health.equals(i.health()))
            .filter(i -> enabled == null || enabled == i.enabled()).toList(), page, size);
    }

    Map<String, Object> detail(String owner, String id) {
        Item item = item(owner, id);
        var result = describe(item);
        result.put("files", versions.files(item, item.version()));
        if ("LINKED".equals(item.source())) {
            Link link = link(id);
            result.put("externalPath", link.rootPath());
            result.put("lastSyncAt", link.lastSyncAt());
            result.put("errorCode", link.errorCode());
        }
        return result;
    }

    static Map<String, Object> describe(Item item) {
        return map("id", item.id(), "scope", item.scope(), "agentId", item.agentId(), "source", item.source(),
            "name", item.name(), "description", item.description(), "version", item.version(), "revision", item.revision(),
            "enabled", item.enabled(), "health", item.health(), "hasScripts", item.hasScripts(), "updatedAt", item.updatedAt());
    }

    private record View(Item item, String preference, String reason, String winner) {
        Map<String, Object> response() {
            var result = describe(item);
            result.put("preference", preference);
            result.put("effective", reason == null);
            result.put("reason", reason);
            result.put("winningSkillId", winner);
            return result;
        }
    }

    /** 先判断专属开关，再判断健康状态。损坏且开启的专属版保留名字，不能静默切换公共版。 */
    private List<View> visible(String agent) {
        boolean active = agent(agent);
        var items = jdbc.query(ITEMS + " WHERE agent_id IS NULL OR agent_id=?" + ORDER, ITEM, agent);
        var privateItems = items.stream().filter(i -> i.agentId() != null && i.enabled())
            .collect(Collectors.toMap(i -> key(i.name()), Function.identity()));
        var disabled = Set.copyOf(jdbc.queryForList(
            "SELECT skill_id FROM skill_preference WHERE agent_id=? AND preference='DISABLED'", String.class, agent));
        var result = new ArrayList<View>();
        for (var item : items) {
            Item shadow = item.agentId() == null ? privateItems.get(key(item.name())) : null;
            String preference = item.agentId() != null ? null : disabled.contains(item.id()) ? "DISABLED" : "FOLLOW";
            String reason = !active ? "AGENT_DISABLED" : !item.enabled() ? "DISABLED" :
                "DISABLED".equals(preference) ? "OPTED_OUT" :
                shadow != null ? ("READY".equals(shadow.health()) ? "SHADOWED" : "PRIVATE_INVALID") :
                !"READY".equals(item.health()) ? "SOURCE_INVALID" : null;
            result.add(new View(item, preference, reason, reason == null ? item.id()
                : "SHADOWED".equals(reason) ? shadow.id() : null));
        }
        return result;
    }

    public List<Item> effective(String agent) {
        return visible(agent).stream().filter(v -> v.reason() == null).map(View::item).toList();
    }

    Map<String, Object> effective(String agent, String view, String q, int page, int size) {
        if (!Set.of("PUBLIC", "EFFECTIVE").contains(view)) {
            throw invalid("view", "视图无效");
        }
        return page(visible(agent).stream().filter(v -> matches(v.item(), q))
            .filter(v -> "PUBLIC".equals(view) ? v.item().agentId() == null : v.reason() == null)
            .map(View::response).toList(), page, size);
    }

    synchronized Map<String, Object> preference(String agent, String id, JsonNode request) {
        fields(request, "expectedPreference", "preference");
        String current = text(request, "expectedPreference"), next = text(request, "preference");
        if (!Set.of("FOLLOW", "DISABLED").containsAll(List.of(current, next))) {
            throw invalid("preference", "仅允许 FOLLOW 或 DISABLED");
        }
        tx.executeWithoutResult(status -> {
            agent(agent);
            Item target = item(null, id);
            if (!current.equals(preferenceOf(agent, id))) {
                throw new ApiException(409, "SKILL_REVISION_CONFLICT", "角色偏好已经变化，请刷新");
            }
            if (!current.equals(next)) {
                if ("FOLLOW".equals(next)) {
                    jdbc.update("DELETE FROM skill_preference WHERE agent_id=? AND skill_id=?", agent, id);
                } else {
                    jdbc.update("""
                        INSERT INTO skill_preference(agent_id,skill_id,preference,updated_at) VALUES(?,?,?,?)
                        ON CONFLICT(agent_id,skill_id) DO UPDATE SET preference=excluded.preference,updated_at=excluded.updated_at
                        """, agent, id, next, System.currentTimeMillis());
                }
                audit(null, "PREFERENCE", agent, target, target.version(), "USER", "APPLIED", null, null);
            }
        });
        if (!current.equals(next)) {
            events.send("skill.preference.changed", Map.of("agentId", agent, "skillId", id));
        }
        return visible(agent).stream().filter(v -> id.equals(v.item().id())).findFirst().orElseThrow().response();
    }

    String preferenceOf(String agent, String id) {
        return jdbc.queryForList("SELECT preference FROM skill_preference WHERE agent_id=? AND skill_id=?",
            String.class, agent, id).stream().findFirst().orElse("FOLLOW");
    }

    public Map<String, Map<String, byte[]>> snapshots(String agentId, Map<String, Integer> requested) {
        agent(agentId);
        return versions.snapshots(agentId, requested);
    }

    public Map<String, byte[]> snapshot(String agentId, String skillId, int version) {
        var files = snapshots(agentId, Map.of(skillId, version)).get(skillId);
        if (files == null) {
            throw new ApiException(409, "SKILL_SNAPSHOT_MISSING", "冻结的技能版本已不可用");
        }
        return files;
    }

    public synchronized Map<String, Object> suggest(String agent, Map<String, Object> request) {
        return previews.suggestion(agent, JSON.valueToTree(request)).view();
    }

    public synchronized Map<String, Object> saveSuggestion(String agent, String taskId,
            Map<String, Object> request, Map<String, Object> approved) {
        var draft = previews.suggestion(agent, JSON.valueToTree(request));
        if (!json(draft.view()).equals(json(approved)) && !JSON.valueToTree(draft.view()).equals(JSON.valueToTree(approved))) {
            throw stale();
        }
        return previews.apply(draft, taskId);
    }

    void changed(Item item, String action) {
        events.send("skill.changed", map("scope", item.scope(), "agentId", item.agentId(), "skillId", item.id(),
            "revision", item.revision(), "action", action));
        LOG.info("技能状态已提交 skillId={} revision={} action={}", item.id(), item.revision(), action);
    }

    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 30000)
    synchronized void expirePreviews() {
        long now = System.currentTimeMillis();
        previews.expire(now);
        scans.expire(now);
    }

    Map<String, Object> receipt(String preview) {
        return jdbc.query("""
            SELECT id,status,skill_id,after_version,error_code,details FROM skill_operation WHERE preview_id=?
            """, (row, n) -> {
                String detail = row.getString("details");
                try {
                    return map("operationId", row.getString(1), "status", row.getString(2),
                        "skillId", row.getString(3), "version", row.getObject(4), "errorCode", row.getString(5),
                        "item", detail == null ? null : JSON.readValue(detail, Object.class));
                } catch (java.io.IOException error) {
                    throw storage(error);
                }
            }, preview).stream().findFirst().orElseThrow(SkillService::expired);
    }

    String audit(String preview, String action, String owner, Item item, Integer before, String actor,
                 String status, String errorCode, Object details) {
        String operation = UUID.randomUUID().toString();
        jdbc.update("""
            INSERT INTO skill_operation(id,preview_id,action,scope,agent_id,skill_id,name,before_version,
                after_version,actor,status,error_code,created_at,details) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            """, operation, preview, action, scope(owner), owner, item == null ? null : item.id(),
            item == null ? null : item.name(), before, item == null ? null : item.version(),
            actor, status, errorCode, System.currentTimeMillis(), details == null ? null : json(details));
        return operation;
    }

    record Write(String owner, Item current, String source, boolean enabled, Bundle bundle, Root link,
                 String action, String origin, String actor, Integer restored, String task, String preview) {}

    private static Item next(Write write, boolean changed) {
        var old = write.current();
        var data = write.bundle();
        return new Item(old == null ? UUID.randomUUID().toString() : old.id(), scope(write.owner()), write.owner(),
            write.source(), data.name(), data.description(), old == null ? 1 : old.version() + (changed ? 1 : 0),
            old == null ? 1 : old.revision() + 1, write.enabled(), "READY", !data.scripts().isEmpty(), System.currentTimeMillis());
    }

    /** 先核验托管副本。涉及外部多文件写回时先持久化未核实标志，崩溃后阻止自动同步半成品。 */
    Map<String, Object> commit(Write write, Bundle base, boolean writeBack) {
        Item old = write.current();
        boolean content = old == null || !base.digest().equals(write.bundle().digest());
        if (!content && !"RELINK".equals(write.origin())) {
            throw invalid("files", "内容没有变化，无需保存");
        }
        Item target = next(write, content);
        Stored prepared = content ? versions.prepare(target, write.bundle()) : null;
        boolean written = false;
        Map<String, Object> result;
        try {
            if (writeBack) {
                jdbc.update("UPDATE skill_link SET error_code='SKILL_WRITE_UNCERTAIN' WHERE skill_id=?", old.id());
                sources.write(write.link(), base, write.bundle());
                written = true;
            }
            result = tx.execute(status -> persist(write, target, prepared));
        } catch (RuntimeException failure) {
            boolean uncertain = failure instanceof ApiException api && "SKILL_WRITE_UNCERTAIN".equals(api.code());
            if (written) {
                try {
                    sources.write(write.link(), write.bundle(), base);
                } catch (RuntimeException rollback) {
                    failure.addSuppressed(rollback);
                    uncertain = true;
                }
            }
            if (prepared != null) {
                versions.discard(prepared);
            }
            if (writeBack) {
                if (uncertain) {
                    markUncertain(old);
                    var error = new ApiException(409, "SKILL_WRITE_UNCERTAIN", "请核对原件后重新关联");
                    error.initCause(failure);
                    throw error;
                }
                jdbc.update("UPDATE skill_link SET error_code=NULL WHERE skill_id=?", old.id());
            }
            if (failure instanceof DataAccessException) {
                throw storage(failure);
            }
            throw failure;
        }
        if (prepared != null) {
            versions.finish(prepared);
        }
        changed(target, write.action());
        return result;
    }

    private void markUncertain(Item old) {
        jdbc.update("""
            UPDATE skill SET health='UNREADABLE',revision=revision+1,updated_at=?
            WHERE id=? AND health<>'CLEANUP_PENDING'
            """, System.currentTimeMillis(), old.id());
        changed(item(old.agentId(), old.id()), "SAVE");
    }

    private Map<String, Object> persist(Write write, Item target, Stored record) {
        Item old = write.current();
        agent(write.owner());
        if (old == null) {
            jdbc.update("""
                INSERT INTO skill(id,scope,agent_id,source,name,name_key,description,version,revision,enabled,health,
                    has_scripts,created_at,updated_at) VALUES(?,?,?,?,?,?,?,1,1,?,'READY',?,?,?)
                """, target.id(), target.scope(), target.agentId(), target.source(), target.name(), key(target.name()),
                target.description(), target.enabled(), target.hasScripts(), target.updatedAt(), target.updatedAt());
        } else if (jdbc.update("""
            UPDATE skill SET name=?,name_key=?,description=?,version=?,revision=?,enabled=?,health='READY',
                has_scripts=?,updated_at=? WHERE id=? AND agent_id IS ? AND revision=? AND health<>'CLEANUP_PENDING'
            """, target.name(), key(target.name()), target.description(), target.version(), target.revision(),
            target.enabled(), target.hasScripts(), target.updatedAt(), old.id(), old.agentId(), old.revision()) != 1) {
            throw SkillFiles.changed();
        }
        if (record != null) {
            versions.append(record, write.bundle(), write.origin(), write.actor(), write.task(), write.restored());
        }
        if (write.link() != null) {
            Root root = write.link();
            jdbc.update("""
                INSERT INTO skill_link(skill_id,root_path,root_key,input_path,last_sync_at,error_code) VALUES(?,?,?,?,?,NULL)
                ON CONFLICT(skill_id) DO UPDATE SET root_path=excluded.root_path,root_key=excluded.root_key,
                    input_path=excluded.input_path,last_sync_at=excluded.last_sync_at,error_code=NULL
                """, target.id(), root.path(), root.key(), root.input(), target.updatedAt());
        }
        return result(write.preview(), write.action(), write.owner(), target, old == null ? null : old.version(), write.actor());
    }

    Map<String, Object> result(String preview, String action, String owner, Item item, Integer before, String actor) {
        String operation = audit(preview, action, owner, item, before, actor, "APPLIED", null, preview == null ? null : item);
        return map("operationId", operation, "status", "APPLIED", "item", item, "skillId", item.id(),
            "version", item.version(), "errorCode", null);
    }

    Map<String, Object> toggle(Item before, boolean enabled, String preview) {
        var result = tx.execute(status -> {
            if (jdbc.update("""
                UPDATE skill SET enabled=?,revision=revision+1,updated_at=? WHERE id=? AND agent_id IS ?
                AND revision=? AND health<>'CLEANUP_PENDING'
                """, enabled, System.currentTimeMillis(), before.id(), before.agentId(), before.revision()) != 1) {
                throw SkillFiles.changed();
            }
            Item after = item(before.agentId(), before.id());
            return result(preview, "SET_ENABLED", before.agentId(), after, before.version(), "USER");
        });
        changed((Item) result.get("item"), "SET_ENABLED");
        return result;
    }

    public synchronized void refreshVisible(String owner) {
        agent(owner);
        refresh(owner, null, true);
    }

    /** 进入删除状态就丢弃未确认内容和引用该来源的跨空间预览，不能靠预览缓存恢复被删内容。 */
    public synchronized void invalidateDeleted(String agent, String skillId) {
        previews.invalidate(agent, skillId);
        scans.invalidate(agent);
    }

    private record Sync(Item old, Item next, String code, Stored storage, List<FileInfo> files) {}

    /** 批量读取关联、冲突名和基准摘要。文件核对全部在事务外进行，未变化的内容不生成版本。 */
    synchronized Map<String, Object> refresh(String owner, String skillId, boolean includePublic) {
        agent(owner);
        if (skillId != null && !"LINKED".equals(item(owner, skillId).source())) {
            throw invalid("skillId", "仅关联技能支持刷新");
        }
        String scope = " (s.agent_id IS ?" + (includePublic ? " OR s.agent_id IS NULL" : "") + ")";
        var args = new ArrayList<Object>();
        args.add(owner);
        var names = jdbc.query("SELECT id,agent_id,name_key FROM skill s WHERE" + scope,
            (row, n) -> Map.entry(row.getString("agent_id") + ":" + row.getString("name_key"), row.getString("id")),
            args.toArray()).stream().collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
        if (skillId != null) {
            scope += " AND s.id=?";
            args.add(skillId);
        }
        record Source(Item item, Link link, String digest) {}
        var rows = jdbc.query("""
            SELECT s.*,l.*,v.sha256 FROM skill s JOIN skill_link l ON l.skill_id=s.id
            JOIN skill_version v ON v.skill_id=s.id AND v.version=s.version
            WHERE s.source='LINKED' AND s.health<>'CLEANUP_PENDING' AND
            """ + scope + " ORDER BY s.id", (row, n) -> new Source(ITEM.mapRow(row, n), LINK.mapRow(row, n), row.getString("sha256")),
            args.toArray());
        List<Map<String, Object>> responses = new ArrayList<>();
        var batch = new ArrayList<Sync>();
        for (var row : rows) {
            var old = row.item();
            Item next = old;
            String code = null;
            Stored prepared = null;
            List<FileInfo> files = List.of();
            try {
                if ("SKILL_WRITE_UNCERTAIN".equals(row.link().errorCode())) {
                    throw new ApiException(409, "SKILL_WRITE_UNCERTAIN", "请核对原件后重新关联");
                }
                Bundle data = sources.read(row.link().root());
                String targetName = old.agentId() + ":" + key(data.name());
                String reserved = names.putIfAbsent(targetName, old.id());
                if (reserved != null && !old.id().equals(reserved)) {
                    throw nameConflict();
                }
                if (!data.digest().equals(row.digest())) {
                    next = next(new Write(old.agentId(), old, old.source(), old.enabled(), data, row.link().root(),
                        "SYNC", "SYNC", "EXTERNAL", null, null, null), true);
                    prepared = versions.prepare(next, data);
                    files = data.files();
                } else if (!"READY".equals(old.health())) {
                    next = health(old, "READY");
                }
            } catch (ApiException error) {
                code = error.code();
                String status = switch (code) {
                    case "SKILL_SOURCE_MISSING" -> "MISSING";
                    case "SKILL_SOURCE_CHANGED" -> "REPLACED";
                    case "SKILL_NAME_CONFLICT" -> "CONFLICT";
                    case "SKILL_SOURCE_UNREADABLE", "SKILL_WRITE_UNCERTAIN", "SKILL_STORAGE_UNAVAILABLE" -> "UNREADABLE";
                    default -> "INVALID";
                };
                next = status.equals(old.health()) ? old : health(old, status);
                if (old != next || !Objects.equals(row.link().errorCode(), code)) {
                    SafeLog.error(LOG, "关联技能核验失败 skillId=" + old.id() + " errorCode=" + code, error);
                }
            }
            responses.add(map("skillId", old.id(), "status", code != null ? "UNAVAILABLE" : prepared != null ? "UPDATED" : "UNCHANGED",
                "version", next.version(), "errorCode", code));
            if (old != next || !Objects.equals(row.link().errorCode(), code)) {
                batch.add(new Sync(old, next, code, prepared, files));
            }
            if (batch.size() >= 10) {
                sync(batch);
                batch.clear();
            }
        }
        if (!batch.isEmpty()) {
            sync(batch);
        }
        return Map.of("items", responses);
    }

    private static Item health(Item item, String state) {
        return new Item(item.id(), item.scope(), item.agentId(), item.source(), item.name(), item.description(),
            item.version(), item.revision() + 1, item.enabled(), state, item.hasScripts(), System.currentTimeMillis());
    }

    private void sync(List<Sync> batch) {
        var updated = batch.stream().filter(v -> v.storage() != null).toList();
        try {
            tx.executeWithoutResult(status -> {
                jdbc.batchUpdate("""
                    UPDATE skill SET name=?,name_key=?,description=?,version=?,revision=?,health=?,has_scripts=?,updated_at=?
                    WHERE id=? AND revision=? AND health<>'CLEANUP_PENDING'
                    """, batch.stream().map(s -> new Object[]{s.next().name(), key(s.next().name()), s.next().description(),
                    s.next().version(), s.next().revision(), s.next().health(), s.next().hasScripts(), s.next().updatedAt(),
                    s.old().id(), s.old().revision()}).toList());
                jdbc.batchUpdate("UPDATE skill_link SET last_sync_at=?,error_code=? WHERE skill_id=?",
                    batch.stream().map(s -> new Object[]{System.currentTimeMillis(), s.code(), s.old().id()}).toList());
                jdbc.batchUpdate("""
                    INSERT INTO skill_operation(id,action,scope,agent_id,skill_id,name,before_version,after_version,
                        actor,status,error_code,created_at) VALUES(?,'SYNC',?,?,?,?,?,?,'EXTERNAL',?,?,?)
                    """, batch.stream().map(s -> new Object[]{UUID.randomUUID().toString(), s.old().scope(), s.old().agentId(),
                    s.old().id(), s.next().name(), s.old().version(), s.next().version(), s.code() == null ? "APPLIED" : "FAILED",
                    s.code(), System.currentTimeMillis()}).toList());
                if (!updated.isEmpty()) {
                    jdbc.batchUpdate("""
                        INSERT INTO skill_version(skill_id,version,created_at,origin,actor,summary,sha256,storage_id,directory_key)
                        VALUES(?,?,?,'SYNC','EXTERNAL',?,?,?,?)
                        """, updated.stream().map(s -> new Object[]{s.old().id(), s.next().version(), s.next().updatedAt(),
                        "同步外部变化", s.storage().sha256(), s.storage().storageId(), s.storage().directoryKey()}).toList());
                    versions.appendFiles(updated.stream()
                        .flatMap(s -> s.files().stream().map(f -> Map.entry(s.storage(), f))).toList());
                }
            });
        } catch (RuntimeException failure) {
            updated.forEach(s -> versions.discard(s.storage()));
            throw storage(failure);
        }
        updated.forEach(s -> versions.finish(s.storage()));
        batch.forEach(s -> changed(s.next(), "SYNC"));
    }
}
