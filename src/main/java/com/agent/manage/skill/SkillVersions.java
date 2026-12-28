package com.agent.manage.skill;

import com.agent.manage.common.ApiException;
import com.agent.manage.common.SafeLog;
import com.agent.manage.skill.SkillService.Item;
import com.agent.manage.skill.SkillValidator.Bundle;
import com.agent.manage.skill.SkillValidator.FileInfo;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.DataClassRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** 版本只追加。查询用角色和空间限定，任务从已冻结的版本读取，不依赖当前开关或外部原件。 */
final class SkillVersions {
    private static final Logger LOG = LoggerFactory.getLogger(SkillVersions.class);
    static final ObjectMapper JSON = new ObjectMapper();
    private final JdbcTemplate jdbc;
    private final Path root;

    SkillVersions(JdbcTemplate jdbc, Path root) {
        this.jdbc = jdbc;
        this.root = root;
    }

    static Map<String, Object> map(Object... values) {
        var result = new LinkedHashMap<String, Object>();
        for (int i = 0; i < values.length; i += 2) {
            result.put((String) values[i], values[i + 1]);
        }
        return result;
    }

    static String json(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (IOException error) {
            throw storage(error);
        }
    }

    static ApiException storage(Throwable failure) {
        var error = new ApiException(503, "SKILL_STORAGE_UNAVAILABLE", "无法核验技能存储，请检查磁盘和权限");
        error.initCause(failure);
        return error;
    }

    static ApiException versionMissing() {
        return new ApiException(404, "SKILL_VERSION_NOT_FOUND", "技能版本不存在");
    }

    static void page(int page, int size) {
        if (page < 1 || size < 1 || size > 100) {
            throw SkillValidator.invalid("page", "页码应从 1 开始，每页 1–100 条");
        }
    }

    static Map<String, Object> page(List<?> rows, int page, int size) {
        page(page, size);
        int start = (int) Math.min(rows.size(), (long) (page - 1) * size);
        return map("items", rows.subList(start, Math.min(start + size, rows.size())),
            "page", page, "pageSize", size, "total", rows.size());
    }

    record Version(int version, long createdAt, String origin, String actor, String summary, String taskId, Integer restoredFrom) {}
    record Stored(String skillId, String agentId, int version, String storageId, String directoryKey, String sha256) {}
    record Audit(long createdAt, String action, String actor, String skillId, String name,
                 Integer beforeVersion, Integer afterVersion, String status) {}

    Path location(String owner, String id, String storage) {
        Path path = owner == null ? root.resolve("public") : root.resolve("private").resolve(owner);
        var result = path.resolve(id).resolve(storage);
        if (!result.normalize().equals(result) || !result.startsWith(root) || !storage.matches("[0-9a-f-]{36}")
            || !id.matches("[0-9a-f-]{36}") || (owner != null && !owner.matches("[a-zA-Z0-9_-]+"))) {
            throw SkillValidator.badPath();
        }
        return result;
    }

    private static final String SELECT = """
        SELECT v.skill_id,s.agent_id,v.version,v.storage_id,v.directory_key,v.sha256
        FROM skill s JOIN skill_version v ON s.id=v.skill_id
        WHERE s.health<>'CLEANUP_PENDING'
        """;

    /** 一次取回最多五个已冻结版本的位置，避免按技能逐条查库。失败的版本不进入成功集合。 */
    Map<String, Map<String, byte[]>> snapshots(String agent, Map<String, Integer> versions) {
        if (versions.isEmpty()) {
            return Map.of();
        }
        SkillValidator.limit("任务技能", versions.size(), 5);
        var args = new ArrayList<Object>();
        args.add(agent);
        versions.forEach((id, v) -> {
            args.add(id);
            args.add(v);
        });
        String pairs = String.join(",", Collections.nCopies(versions.size(), "(?,?)"));
        var selected = jdbc.query(SELECT + """
            AND (s.agent_id IS NULL OR s.agent_id=?)
            AND (v.skill_id,v.version) IN (
            """ + pairs + ")", new DataClassRowMapper<>(Stored.class), args.toArray());
        var result = new HashMap<String, Map<String, byte[]>>();
        for (var record : selected) {
            try {
                result.put(record.skillId(), load(record).bytes());
            } catch (ApiException failure) {
                SafeLog.error(LOG, "无法读取冻结技能 skillId=" + record.skillId(), failure);
            }
        }
        return result;
    }

    Bundle load(Item item, int version) {
        Stored record = jdbc.query(SELECT + " AND s.id=? AND s.agent_id IS ? AND v.version=?",
            new DataClassRowMapper<>(Stored.class), item.id(), item.agentId(), version)
            .stream().findFirst().orElseThrow(SkillVersions::versionMissing);
        return load(record);
    }

    private Bundle load(Stored storage) {
        Path folder = location(storage.agentId(), storage.skillId(), storage.storageId());
        try (var guard = new SkillFiles()) {
            Bundle bundle = guard.load(folder, storage.directoryKey());
            if (!bundle.digest().equals(storage.sha256())) {
                throw new IOException("技能存档摘要不符");
            }
            return bundle;
        } catch (IOException | RuntimeException error) {
            throw storage(error);
        }
    }

    Stored prepare(Item item, Bundle bundle) {
        String storageId = UUID.randomUUID().toString();
        Path dir = location(item.agentId(), item.id(), storageId);
        Stored record = null;
        try (var guard = new SkillFiles()) {
            guard.directory(dir.getParent(), true);
            Files.createDirectory(dir);
            record = new Stored(item.id(), item.agentId(), item.version(), storageId, SkillFiles.directoryKey(dir), bundle.digest());
            // 写入正文前持久化恢复依据。崩溃后只处理有明确身份的目录，绝不扫描并递归删除未知目录。
            Path staging = root.resolve("staging");
            guard.directory(staging, true);
            SkillFiles.create(staging.resolve(storageId), JSON.writeValueAsBytes(record));
            SkillFiles.publish(dir, record.directoryKey(), bundle);
            return record;
        } catch (IOException | RuntimeException failure) {
            if (record != null) {
                discard(record);
            }
            throw storage(failure);
        }
    }

    void finish(Stored stored) {
        Path staging = root.resolve("staging");
        try (var guard = new SkillFiles()) {
            guard.directory(staging, false);
            var current = JSON.readValue(SkillFiles.read(staging, stored.storageId()), Stored.class);
            if (!stored.equals(current)) {
                throw SkillFiles.changed();
            }
            Files.delete(staging.resolve(stored.storageId()));
        } catch (IOException | RuntimeException error) {
            SafeLog.error(LOG, "待复核版本标记 storageId=" + stored.storageId(), error);
        }
    }

    void discard(Stored stored) {
        try {
            Path folder = location(stored.agentId(), stored.skillId(), stored.storageId());
            SkillFiles.eraseVersion(folder, stored.directoryKey(), stored.sha256());
            if (stored.version() == 1) {
                SkillFiles.removeEmpty(folder.getParent());
            }
            finish(stored);
        } catch (IOException | RuntimeException error) {
            SafeLog.error(LOG, "未提交的技能副本需核对 storageId=" + stored.storageId(), error);
        }
    }

    /** 单实例启动恢复。已提交版本只移除标记，未提交目录必须同时核对目录身份和整包摘要。 */
    void recover() {
        Path staging = root.resolve("staging");
        if (Files.notExists(staging, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try (var guard = new SkillFiles()) {
            guard.directory(staging, false);
            try (var entries = Files.newDirectoryStream(staging)) {
                var markers = new ArrayList<Stored>();
                for (var marker : entries) {
                    String id = marker.getFileName().toString();
                    try {
                        if (!id.matches("[a-f0-9-]{36}")) {
                            throw SkillFiles.changed();
                        }
                        var value = JSON.readValue(SkillFiles.read(staging, id), Stored.class);
                        if (!id.equals(value.storageId())) {
                            throw SkillFiles.changed();
                        }
                        markers.add(value);
                    } catch (IOException | RuntimeException error) {
                        SafeLog.error(LOG, "中断版本登记异常，待人工核对", error);
                    }
                    if (markers.size() >= 100) {
                        recover(markers);
                        markers.clear();
                    }
                }
                if (!markers.isEmpty()) {
                    recover(markers);
                }
            }
        } catch (IOException | RuntimeException error) {
            SafeLog.error(LOG, "版本登记目录待核对", error);
        }
    }

    private void recover(List<Stored> markers) {
        String args = String.join(",", Collections.nCopies(markers.size(), "?"));
        var live = jdbc.queryForList("SELECT storage_id FROM skill_version WHERE storage_id IN (" + args + ")",
            String.class, markers.stream().map(Stored::storageId).toArray());
        for (var entry : markers) {
            try {
                Path dir = location(entry.agentId(), entry.skillId(), entry.storageId());
                if (live.contains(entry.storageId()) || Files.notExists(dir, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    finish(entry);
                } else {
                    discard(entry);
                }
            } catch (RuntimeException error) {
                SafeLog.error(LOG, "版本身份或内容异常，待人工核对 storageId=" + entry.storageId(), error);
            }
        }
    }

    /** 在版本指针和收据同一事务内批量登记文件，数据库中不保存文件原文。 */
    void append(Stored record, Bundle data, String origin, String actor, String taskId, Integer restoredFrom) {
        jdbc.update("""
            INSERT INTO skill_version(skill_id,version,created_at,origin,actor,summary,task_id,restored_from,sha256,
                storage_id,directory_key) VALUES(?,?,?,?,?,?,?,?,?,?,?)
            """, record.skillId(), record.version(), System.currentTimeMillis(), origin, actor, origin + " " + data.name(),
            taskId, restoredFrom, record.sha256(), record.storageId(), record.directoryKey());
        appendFiles(data.files().stream().map(file -> Map.entry(record, file)).toList());
    }

    void appendFiles(List<Map.Entry<Stored, FileInfo>> files) {
        jdbc.batchUpdate("""
            INSERT INTO skill_version_file(skill_id,version,path,kind,size_bytes,sha256,editable,media_type)
            VALUES(?,?,?,?,?,?,?,?)
            """, files, 50, (stmt, row) -> {
            var file = row.getValue();
            stmt.setString(1, row.getKey().skillId());
            stmt.setInt(2, row.getKey().version());
            stmt.setString(3, file.path());
            stmt.setString(4, file.kind());
            stmt.setLong(5, file.sizeBytes());
            stmt.setString(6, file.sha256());
            stmt.setBoolean(7, file.editable());
            stmt.setString(8, file.mediaType());
        });
    }

    List<FileInfo> files(Item item, int version) {
        List<FileInfo> files = jdbc.query("""
            SELECT path,kind,size_bytes,sha256,editable,media_type FROM skill_version_file
            WHERE skill_id=? AND version=? ORDER BY path
            """, new DataClassRowMapper<>(FileInfo.class), item.id(), version);
        if (files.isEmpty()) {
            throw versionMissing();
        }
        return files;
    }

    private static final String VERSIONS = """
        SELECT version,created_at,origin,actor,summary,task_id,restored_from FROM skill_version WHERE skill_id=?
        """;

    Map<String, Object> detail(Item item, int version) {
        Version meta = jdbc.query(VERSIONS + " AND version=?", new DataClassRowMapper<>(Version.class), item.id(), version)
            .stream().findFirst().orElseThrow(SkillVersions::versionMissing);
        var result = map("version", meta.version(), "createdAt", meta.createdAt(), "origin", meta.origin(),
            "actor", meta.actor(), "summary", meta.summary(), "taskId", meta.taskId(), "restoredFrom", meta.restoredFrom());
        result.put("files", files(item, version));
        return result;
    }

    Map<String, Object> list(Item item, int page, int size) {
        page(page, size);
        long top = item.version() - (long) (page - 1) * size;
        List<Version> rows = top <= 0 ? List.of() : jdbc.query(VERSIONS + " AND version<=? ORDER BY version DESC LIMIT ?",
            new DataClassRowMapper<>(Version.class), item.id(), top, size);
        return map("items", rows, "page", page, "pageSize", size, "total", item.version());
    }

    Map<String, Object> history(String owner, String skillId, int page, int size) {
        page(page, size);
        String where = " FROM skill_operation WHERE agent_id IS ?" + (skillId == null ? "" : " AND skill_id=?");
        Object[] args = skillId == null ? new Object[]{owner} : new Object[]{owner, skillId};
        long total = jdbc.queryForObject("SELECT count(*)" + where, Long.class, args);
        if (skillId != null && total == 0) {
            throw SkillService.missing();
        }
        long start = (long) (page - 1) * size;
        // 历史只取覆盖索引上的 ID 再查行，避免大页回表读取收据和正文。
        List<Audit> items = start >= total ? List.of() : jdbc.query("""
            SELECT created_at,action,actor,skill_id,name,before_version,after_version,status
            FROM skill_operation WHERE id IN (SELECT id
            """ + where + " ORDER BY created_at DESC,id LIMIT " + size + " OFFSET " + start + ") ORDER BY created_at DESC,id",
            new DataClassRowMapper<>(Audit.class), args);
        return map("items", items, "page", page, "pageSize", size, "total", total);
    }

    static List<Map<String, Object>> diff(Bundle before, Bundle after) {
        if (after == null) {
            return List.of();
        }
        Map<String, FileInfo> left = new HashMap<>(), right = new HashMap<>();
        if (before != null) {
            before.files().forEach(file -> left.put(file.path(), file));
        }
        after.files().forEach(file -> right.put(file.path(), file));
        var paths = new TreeSet<>(left.keySet());
        paths.addAll(right.keySet());
        var result = new ArrayList<Map<String, Object>>();
        for (String path : paths) {
            FileInfo a = left.get(path), b = right.get(path);
            if (a != null && b != null && a.sha256().equals(b.sha256())) {
                continue;
            }
            boolean binary = (a != null && !a.editable()) || (b != null && !b.editable());
            result.add(map("path", path, "changeType", a == null ? "ADD" : b == null ? "DELETE" : "UPDATE",
                "before", binary || a == null ? null : new String(before.bytes().get(path), StandardCharsets.UTF_8),
                "after", binary || b == null ? null : new String(after.bytes().get(path), StandardCharsets.UTF_8),
                "beforeSha256", a == null ? null : a.sha256(), "afterSha256", b == null ? null : b.sha256(),
                "beforeBytes", a == null ? null : (int) a.sizeBytes(), "afterBytes", b == null ? null : (int) b.sizeBytes(),
                "binary", binary));
        }
        return result;
    }

    static byte[] zip(Bundle bundle) {
        SkillValidator.checkSharing(bundle);
        try (var output = new ByteArrayOutputStream()) {
            try (var zip = new ZipOutputStream(output, StandardCharsets.UTF_8)) {
                for (var file : bundle.bytes().entrySet()) {
                    zip.putNextEntry(new ZipEntry(file.getKey()));
                    zip.write(file.getValue());
                    zip.closeEntry();
                }
            }
            return output.toByteArray();
        } catch (IOException error) {
            throw storage(error);
        }
    }
}
