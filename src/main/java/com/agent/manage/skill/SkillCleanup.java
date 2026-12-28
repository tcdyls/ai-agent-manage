package com.agent.manage.skill;

import com.agent.manage.common.ApiException;
import com.agent.manage.common.Events;
import com.agent.manage.common.SafeLog;
import com.agent.manage.config.PlatformProperties;
import com.fasterxml.jackson.annotation.JsonIgnore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.DataClassRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static com.agent.manage.skill.SkillVersions.map;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** 没有持久化的受管目录身份，不得删除。中断后只接受对同一清单的人工重试。 */
@Service
public class SkillCleanup {
    private static final Logger LOG = LoggerFactory.getLogger(SkillCleanup.class);
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final Events events;
    private final Path root;
    private final SkillService catalog;
    private final Map<String,Preview> previews = new ConcurrentHashMap<>();

    public SkillCleanup(JdbcTemplate jdbc, TransactionTemplate tx, Events events, PlatformProperties properties,
                        SkillService catalog) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.events = events;
        this.root = properties.dataDir().toAbsolutePath().normalize().resolve("skills");
        this.catalog = catalog;
    }

    public record Entry(String id, String name, int version, String source, String mode, int versionCount,
                        String externalPath, int revision, String health, @JsonIgnore String rootKey) {}
    public record Owner(List<Entry> privateSkills, List<String> preferences, List<String> executions,
                        long usedCount, long approvalCount) {
        public boolean needsReview() {
            return !privateSkills.isEmpty() || !preferences.isEmpty() || !executions.isEmpty()
                || usedCount > 0 || approvalCount > 0;
        }
    }
    private static final String ENTRIES = """
        SELECT s.id,s.name,s.version,s.source,CASE WHEN s.source='LINKED' THEN 'UNLINK' ELSE 'DELETE_MANAGED' END AS mode,
            (SELECT count(*) FROM skill_version v WHERE v.skill_id=s.id) AS version_count,
            l.root_path AS external_path,s.revision,s.health,l.root_key
        FROM skill s LEFT JOIN skill_link l ON s.id=l.skill_id WHERE s.agent_id IS ?
        """;

    /** 数量相同也核对各对象的 ID 和修订号，避免旧确认删除新内容。 */
    public static Owner owner(JdbcTemplate jdbc, String agent) {
        var entries = jdbc.query(ENTRIES + " ORDER BY s.id", new DataClassRowMapper<>(Entry.class), agent);
        var preferences = jdbc.queryForList("""
            SELECT skill_id || ':' || preference || ':' || updated_at FROM skill_preference WHERE agent_id=? ORDER BY skill_id
            """, String.class, agent);
        var runs = jdbc.queryForList("SELECT id FROM skill_execution WHERE agent_id=? ORDER BY id", String.class, agent);
        return jdbc.queryForObject("""
            SELECT (SELECT count(*) FROM task_skill_context WHERE agent_id=? AND state IN ('LOADED','FAILED')),
                   (SELECT count(*) FROM task t JOIN approval_request r ON r.task_id=t.id
                    WHERE t.agent_id=? AND r.delivery_type IN ('SKILL_CHANGE','SKILL_SCRIPT'))
            """, (rs,n) -> new Owner(entries, preferences, runs, rs.getLong(1), rs.getLong(2)), agent, agent);
    }

    private record Preview(String owner, Entry entry, List<String> active, List<String> affected,
                           List<String> fallbacks, long expiresAt) {
        String impact() {
            return "UNLINK".equals(entry.mode()) ? "解除关联，清理平台快照并保留外部原件" : "删除技能及其托管历史";
        }
    }

    private Preview scope(String agent, String id, long expiresAt) {
        var entry = jdbc.query(ENTRIES + " AND s.id=? AND s.health<>'CLEANUP_PENDING' AND (s.agent_id IS NULL"
            + " OR EXISTS(SELECT 1 FROM agent WHERE id=s.agent_id AND deleted_at IS NULL))",
            new DataClassRowMapper<>(Entry.class), agent, id).stream().findFirst().orElseThrow(SkillCleanup::missing);
        var active = jdbc.queryForList("""
            SELECT id FROM task WHERE id IN (
                SELECT task_id FROM task_skill_snapshot WHERE skill_id=?
                UNION SELECT r.task_id FROM skill_approval k JOIN approval_request r ON r.id=k.approval_id
                    WHERE k.skill_id=? AND r.status IN ('PENDING','APPROVED')
            ) AND status IN ('QUEUED','RUNNING','INTERRUPTING','WAITING_APPROVAL','SAVING','PENDING_REVIEW')
            ORDER BY id
            """, String.class, id, id);
        var affected = agent != null ? List.of(agent) : jdbc.queryForList("""
            SELECT a.id FROM agent a JOIN skill s ON s.id=? WHERE a.deleted_at IS NULL AND
            (EXISTS(SELECT 1 FROM skill_preference p WHERE p.agent_id=a.id AND p.skill_id=s.id)
            OR (s.enabled=1 AND NOT EXISTS(SELECT 1 FROM skill x WHERE x.agent_id=a.id AND x.name_key=s.name_key AND x.enabled=1)))
            ORDER BY a.id
            """, String.class, id);
        var fallbacks = agent == null ? List.<String>of() : jdbc.queryForList("""
            SELECT p.id FROM skill s JOIN skill p ON p.agent_id IS NULL AND p.name_key=s.name_key
            WHERE s.id=? AND s.enabled=1 AND p.enabled=1 AND p.health='READY'
            AND NOT EXISTS(SELECT 1 FROM skill_preference WHERE agent_id=s.agent_id AND skill_id=p.id AND preference='DISABLED')
            """, String.class, id);
        return new Preview(agent, entry, active, affected, fallbacks, expiresAt);
    }

    public Map<String,Object> preview(String agent, String id) {
        synchronized (catalog) {
            long now = System.currentTimeMillis();
            var value = tx.execute(status -> scope(agent, id, now + 300000));
            previews.values().removeIf(p -> p.expiresAt() <= now || p.entry().id().equals(id));
            String token = UUID.randomUUID().toString();
            previews.put(token, value);
            var entry = value.entry();
            return map("deletionToken", token, "expiresAt", value.expiresAt(), "skillId", id,
                "name", entry.name(), "version", entry.version(), "source", entry.source(), "revision", entry.revision(),
                "mode", entry.mode(), "versionCount", entry.versionCount(), "affectedAgents", value.affected().size(),
                "fallbacks", value.fallbacks(), "activeTaskIds", value.active(), "externalPath", entry.externalPath(),
                "impact", value.impact());
        }
    }

    public void delete(String owner, String id, String token) {
        synchronized (catalog) {
            Preview original = previews.get(token);
            if (original == null || !original.entry().id().equals(id) || !Objects.equals(original.owner(), owner)
                || !previews.remove(token, original) || original.expiresAt() <= System.currentTimeMillis()) {
                throw new ApiException(409, "DELETION_PREVIEW_INVALID", "请重新预览本次删除");
            }
            String cleanup = tx.execute(status -> {
                var current = scope(owner, id, original.expiresAt());
                if (!current.active().isEmpty()) {
                    throw new ApiException(409, "ACTIVE_TASKS", "请先处理依赖此技能的任务",
                        Map.of("activeTaskIds", current.active()));
                }
                if (!original.equals(current)) {
                    throw new ApiException(409, "DELETION_SCOPE_CHANGED", "删除范围已变化，请重新核对");
                }
                return stage(owner, id, current.impact());
            });
            events.send("skill.changed", map("scope", owner == null ? "PUBLIC" : "PRIVATE", "agentId", owner,
                "skillId", id, "revision", original.entry().revision() + 1, "action", original.entry().mode()));
            complete(cleanup, owner);
        }
    }

    /** 与角色逻辑删除或单技能停用同事务。树根完全由服务端固定，不接受外部来源路径。 */
    public String stage(String agent, String skill, String impact) {
        String id = UUID.randomUUID().toString();
        long now = System.currentTimeMillis();
        if (agent != null && skill == null && jdbc.queryForObject("""
            SELECT count(*) FROM skill_cleanup WHERE agent_id=? AND status<>'COMPLETED'
            """, Integer.class, agent) > 0) {
            throw new ApiException(409, "DELETION_SCOPE_CHANGED", "请先完成该角色已有的技能清理");
        }
        jdbc.update("""
            INSERT INTO skill_cleanup(id,agent_id,skill_id,status,impact,created_at,updated_at)
            VALUES(?,?,?,'PENDING',?,?,?)
            """, id, agent, skill, impact, now, now);
        jdbc.update("""
            INSERT INTO skill_cleanup_item(cleanup_id,skill_id,storage_id,directory_key)
            SELECT ?,s.id,v.storage_id,v.directory_key FROM skill s JOIN skill_version v ON s.id=v.skill_id
            WHERE s.agent_id IS ? AND (? IS NULL OR s.id=?)
            """, id, agent, skill, skill);
        if (skill == null) {
            jdbc.update("""
                INSERT INTO skill_cleanup_item(cleanup_id,storage_id,directory_key)
                SELECT ?,id,directory_key FROM skill_execution WHERE agent_id=?
                """, id, agent);
        }
        jdbc.update("""
            UPDATE skill SET health='CLEANUP_PENDING',revision=revision+1,updated_at=?
            WHERE agent_id IS ? AND (? IS NULL OR id=?)
            """, now, agent, skill, skill);
        return id;
    }

    private record Job(String id, String agentId, String skillId, String status, String impact, long remainingItems) {}
    private record Unit(String skillId, String storageId, String directoryKey, String sha256) {}
    private static final String JOBS = """
        SELECT c.id,c.agent_id,c.skill_id,c.status,c.impact,
            (SELECT count(*) FROM skill_cleanup_item i WHERE i.cleanup_id=c.id AND i.completed=0) AS remaining_items
        FROM skill_cleanup c
        """;

    public Object list(String status) {
        if (!Set.of("PENDING","PENDING_REVIEW","COMPLETED").contains(status)) {
            throw new ApiException(400, "INVALID_SKILL", "请选择有效清理状态");
        }
        return Map.of("items", jdbc.query(JOBS + " WHERE c.status=? ORDER BY c.updated_at DESC,c.id",
            new DataClassRowMapper<>(Job.class), status));
    }

    public Job get(String id, String agent) {
        return jdbc.query(JOBS + " WHERE c.id=? AND c.agent_id IS ?", new DataClassRowMapper<>(Job.class), id, agent)
            .stream().findFirst().orElseThrow(SkillCleanup::missing);
    }

    private static ApiException missing() {
        return new ApiException(404, "SKILL_NOT_FOUND", "技能或清理记录不存在");
    }

    /** 已完成项不重放。身份异常进入人工核对，锁占用等可恢复错误保持待重试。 */
    public Object complete(String id, String agent) {
        synchronized (catalog) {
            Job job = get(id, agent);
            if ("COMPLETED".equals(job.status())) {
                return job;
            }
            catalog.invalidateDeleted(agent, job.skillId());
            var outputs = new HashMap<String,List<String>>();
            jdbc.query("""
                SELECT o.execution_id,o.name FROM skill_cleanup_item i JOIN skill_execution_output o
                    ON i.storage_id=o.execution_id WHERE i.cleanup_id=? AND i.skill_id IS NULL AND i.completed=0
                """, rs -> {
                outputs.computeIfAbsent(rs.getString(1), k -> new ArrayList<>()).add(rs.getString(2));
            }, id);
            var units = jdbc.query("""
                SELECT i.skill_id,i.storage_id,i.directory_key,v.sha256 FROM skill_cleanup_item i
                LEFT JOIN skill_version v ON v.storage_id=i.storage_id AND v.skill_id=i.skill_id
                WHERE i.cleanup_id=? AND i.completed=0
                """, new DataClassRowMapper<>(Unit.class), id);
            boolean review = false;
            var done = new ArrayList<Unit>();
            var parents = new HashSet<Path>();
            // 上次已清掉某项全部版本但同批其他项失败时，重试仍须检查该项空目录。
            var previous = jdbc.query("""
                SELECT skill_id,storage_id,directory_key,NULL AS sha256 FROM skill_cleanup_item
                WHERE cleanup_id=? AND completed=1
                """, new DataClassRowMapper<>(Unit.class), id);
            previous.forEach(unit -> parents.add(managed(agent, unit).getParent()));
            for (var unit : units) {
                try {
                    Path dir = managed(agent, unit);
                    if (!Files.notExists(dir, NOFOLLOW_LINKS)) {
                        if (unit.directoryKey() == null) {
                            throw SkillFiles.changed();
                        }
                        if (unit.skillId() != null) {
                            SkillFiles.eraseVersion(dir, unit.directoryKey(), unit.sha256());
                        } else {
                            var files = new HashSet<String>();
                            files.add("execution.log");
                            outputs.getOrDefault(unit.storageId(), List.of()).forEach(name -> files.add("outputs/" + name));
                            SkillFiles.eraseChecked(dir, unit.directoryKey(), files, Set.of("outputs"));
                        }
                    }
                    parents.add(dir.getParent());
                    done.add(unit);
                } catch (ApiException | IOException failure) {
                    review |= failure instanceof ApiException;
                    SafeLog.error(LOG, "受管目录清理未完成 cleanupId=" + id, failure);
                }
            }
            String state = done.size() == units.size() ? "COMPLETED" : review ? "PENDING_REVIEW" : "PENDING";
            try {
                if ("COMPLETED".equals(state)) {
                    for (var parent : parents) {
                        removeEmpty(parent);
                    }
                    if (agent != null && job.skillId() == null) {
                        removeEmpty(root.resolve("private").resolve(agent));
                        removeEmpty(root.resolve("executions").resolve(agent));
                    }
                }
            } catch (IOException | ApiException error) {
                SafeLog.error(LOG, "托管父目录待核对 cleanupId=" + id, error);
                state = error instanceof ApiException ? "PENDING_REVIEW" : "PENDING";
                // 保留清单以便下次继续检查空目录，不扩大删除范围。
                done.clear();
            }
            String status = state;
            tx.executeWithoutResult(t -> {
                if (!done.isEmpty()) {
                    jdbc.batchUpdate("UPDATE skill_cleanup_item SET completed=1 WHERE cleanup_id=? AND storage_id=?",
                        done, 100, (stmt, unit) -> {
                            stmt.setString(1, id);
                            stmt.setString(2, unit.storageId());
                        });
                }
                if ("COMPLETED".equals(status)) {
                    purge(job);
                }
                jdbc.update("UPDATE skill_cleanup SET status=?,updated_at=? WHERE id=?", status, System.currentTimeMillis(), id);
            });
            events.send("skill.cleanup.changed", Map.of("cleanupId", id, "status", status));
            LOG.info("技能清理结束 cleanupId={} status={} count={}", id, status, done.size());
            if (!"COMPLETED".equals(status)) {
                throw new ApiException(503, "SKILL_CLEANUP_PENDING", "清理未完成，请核对原清单后重试",
                    Map.of("cleanupId", id, "status", status));
            }
            return get(id, agent);
        }
    }

    private Path managed(String agent, Unit unit) {
        if (unit.skillId() != null) {
            return new SkillVersions(jdbc, root).location(agent, unit.skillId(), unit.storageId());
        }
        if (agent == null || !agent.matches("[a-zA-Z0-9_-]+") || !unit.storageId().matches("[a-f0-9-]{36}")) {
            throw SkillFiles.changed();
        }
        return root.resolve("executions").resolve(agent).resolve(unit.storageId());
    }

    /** 只删除核验过的空目录，出现预览外的任何对象都不得递归扩大清理。 */
    private void removeEmpty(Path dir) throws IOException {
        if (!dir.normalize().equals(dir) || !dir.startsWith(root) || dir.getNameCount() < root.getNameCount() + 2) {
            throw SkillFiles.changed();
        }
        SkillFiles.removeEmpty(dir);
    }

    /** 已确认的独立副本和原有聊天不随来源清理。审批仅保留摘要和结果，不再提供被删正文。 */
    private void purge(Job job) {
        String agent = job.agentId();
        String skill = job.skillId();
        String redacted = "{\"payload\":{},\"action\":{}}";
        if (skill == null) {
            jdbc.update("""
                UPDATE approval_request SET content=? WHERE task_id IN (SELECT id FROM task WHERE agent_id=?)
                AND delivery_type IN ('SKILL_SCRIPT','SKILL_CHANGE')
                """, redacted, agent);
            jdbc.update("""
                DELETE FROM skill_approval WHERE approval_id IN (
                SELECT r.id FROM approval_request r JOIN task t ON t.id=r.task_id WHERE t.agent_id=?)
                """, agent);
            jdbc.update("DELETE FROM skill_execution WHERE agent_id=?", agent);
            jdbc.update("DELETE FROM task_skill_context WHERE agent_id=?", agent);
            jdbc.update("DELETE FROM skill_thread WHERE conversation_id IN (SELECT id FROM conversation WHERE agent_id=?)", agent);
            jdbc.update("DELETE FROM skill_preference WHERE agent_id=?", agent);
            jdbc.update("DELETE FROM skill_operation WHERE agent_id=?", agent);
            jdbc.update("DELETE FROM skill WHERE agent_id=? AND health='CLEANUP_PENDING'", agent);
        } else {
            jdbc.update("""
                UPDATE approval_request SET content=? WHERE id IN
                (SELECT approval_id FROM skill_approval WHERE skill_id=?)
                """, redacted, skill);
            jdbc.update("UPDATE skill_operation SET details=NULL WHERE skill_id=? AND preview_id NOT LIKE 'S:%'", skill);
            jdbc.update("""
                INSERT INTO skill_operation(id,action,scope,agent_id,skill_id,name,before_version,actor,status,created_at)
                SELECT ?,CASE WHEN source='LINKED' THEN 'UNLINK' ELSE 'DELETE' END,scope,agent_id,id,name,version,'USER',
                       'COMPLETED',? FROM skill WHERE id=? AND agent_id IS ?
                """, job.id(), System.currentTimeMillis(), skill, agent);
            jdbc.update("DELETE FROM skill WHERE id=? AND agent_id IS ? AND health='CLEANUP_PENDING'", skill, agent);
        }
        jdbc.update("DELETE FROM skill_cleanup_item WHERE cleanup_id=?", job.id());
    }
}
