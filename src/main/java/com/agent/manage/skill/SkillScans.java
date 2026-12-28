package com.agent.manage.skill;

import com.agent.manage.common.ApiException;
import com.agent.manage.common.SafeLog;
import com.agent.manage.skill.SkillService.Item;
import com.agent.manage.skill.SkillSources.Root;
import com.agent.manage.skill.SkillValidator.FileInfo;
import com.agent.manage.skill.SkillVersions.Stored;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import static com.agent.manage.skill.SkillService.*;
import static com.agent.manage.skill.SkillValidator.*;
import static com.agent.manage.skill.SkillVersions.*;

/** 只保存预览元数据。确认时重新打开选中的目录，不把扫描父目录作为长期授权。 */
final class SkillScans {
    private static final Logger LOG = LoggerFactory.getLogger(SkillScans.class);
    private final SkillService skills;
    private final Map<String, Scan> pending = new HashMap<>();

    SkillScans(SkillService skills) {
        this.skills = skills;
    }

    private record Candidate(Root root, String digest, List<String> aliases, Map<String, Object> view) {}
    private record Scan(String owner, String id, String mode, long expiresAt, Map<String, Candidate> candidates) {
        boolean linked() {
            return "LINK".equals(mode);
        }

        Map<String, Object> view() {
            return map("scanId", id, "mode", mode, "expiresAt", expiresAt,
                "items", candidates.values().stream().map(Candidate::view).toList());
        }
    }

    void expire(long now) {
        pending.values().removeIf(scan -> scan.expiresAt() <= now);
    }

    void invalidate(String owner) {
        pending.values().removeIf(scan -> Objects.equals(scan.owner(), owner));
    }

    private Set<String> names(String owner) {
        return new HashSet<>(skills.jdbc.queryForList("SELECT name_key FROM skill WHERE agent_id IS ?", String.class, owner));
    }

    Map<String, Object> scan(String owner, JsonNode body) {
        skills.agent(owner);
        fields(body, "rootPath", "mode");
        String mode = text(body, "mode");
        if (!Set.of("LINK", "IMPORT").contains(mode)) {
            throw invalid("mode", "仅支持 IMPORT 或 LINK");
        }
        var source = skills.sources.resolve(text(body, "rootPath"));
        var names = names(owner);
        var reserved = "LINK".equals(mode) ? SkillSources.reservations(skills.jdbc, null) : List.<Root>of();
        var byIdentity = new HashMap<String, Candidate>();
        var candidates = new LinkedHashMap<String, Candidate>();
        for (String path : skills.sources.children(source)) {
            String id = UUID.randomUUID().toString();
            var aliases = new ArrayList<String>();
            var view = map("candidateId", id, "inputPath", path, "resolvedPath", null, "aliases", aliases,
                "name", null, "description", null, "fileCount", 0, "sizeBytes", 0, "scripts", List.of(),
                "selectable", false, "conflict", null, "reason", null);
            Root root = null;
            String digest = null;
            try {
                root = skills.sources.resolve(path);
                var prior = byIdentity.get(root.key());
                if (prior != null) {
                    prior.aliases().add(path);
                    continue;
                }
                view.put("resolvedPath", root.path());
                if ("LINK".equals(mode)) {
                    SkillSources.checkLink(reserved, root);
                }
                var data = skills.sources.read(root);
                view.put("name", data.name());
                view.put("description", data.description());
                view.put("fileCount", data.files().size());
                view.put("sizeBytes", data.files().stream().mapToLong(FileInfo::sizeBytes).sum());
                view.put("scripts", data.scripts());
                if (!names.add(key(data.name()))) {
                    throw nameConflict();
                }
                digest = data.digest();
                view.put("selectable", true);
            } catch (ApiException error) {
                view.put("reason", error.code());
                if (error.code().endsWith("_CONFLICT")) {
                    view.put("conflict", error.code());
                }
                SafeLog.error(LOG, "技能候选不适用 candidateId=" + id + " code=" + error.code(), error);
            }
            var candidate = new Candidate(root, digest, aliases, view);
            candidates.put(id, candidate);
            if (root != null) {
                byIdentity.put(root.key(), candidate);
            }
        }
        long now = System.currentTimeMillis();
        expire(now);
        var scan = new Scan(owner, UUID.randomUUID().toString(), mode, now + 300000, candidates);
        pending.put(scan.id(), scan);
        return scan.view();
    }

    private Scan lookup(String owner, String id) {
        skills.agent(owner);
        expire(System.currentTimeMillis());
        Scan scan = pending.get(id);
        if (scan != null && !Objects.equals(scan.owner(), owner)) {
            throw missing();
        }
        return scan;
    }

    Map<String, Object> get(String owner, String id) {
        var scan = lookup(owner, id);
        return scan == null ? receipt(owner, id) : scan.view();
    }

    private static String prefix(String owner, String id) {
        return "S:" + (owner == null ? "" : owner) + ":" + id + ":";
    }

    /** 每项收据与技能版本一起提交。即使批次间断电也可以找回已提交的结果。 */
    private Map<String, Object> receipt(String owner, String id) {
        if (!id.matches("[a-f0-9-]{36}")) {
            throw expired();
        }
        String prefix = prefix(owner, id);
        var items = skills.jdbc.query("""
            SELECT action,details,skill_id,status,error_code FROM skill_operation
            WHERE preview_id>=? AND preview_id<? AND agent_id IS ? ORDER BY preview_id
            """, (row, n) -> {
            try {
                var detail = JSON.readTree(row.getString("details"));
                return map("candidateId", detail.get("candidateId").asText(), "status", row.getString("status"),
                    "skillId", row.getString("skill_id"), "errorCode", row.getString("error_code"),
                    "mode", row.getString("action"), "expiresAt", detail.get("expiresAt").asLong());
            } catch (java.io.IOException error) {
                throw storage(error);
            }
        }, prefix, prefix + "~", owner);
        if (items.isEmpty()) {
            throw expired();
        }
        var result = map("scanId", id, "mode", items.getFirst().get("mode"), "expiresAt", items.getFirst().get("expiresAt"),
            "items", items);
        items.forEach(item -> {
            item.remove("expiresAt");
            item.remove("mode");
        });
        return result;
    }

    private record Selected(String id, Candidate candidate, boolean enabled, int position) {}
    private record Install(Selected selected, Item item, Stored stored, List<FileInfo> files, String error) {}

    Map<String, Object> confirm(String owner, String id, JsonNode body) {
        fields(body, "selections");
        JsonNode list = body.path("selections");
        if (!list.isArray() || list.isEmpty()) {
            throw invalid("selections", "请选择合法候选");
        }
        limit("selections", list.size(), 100);
        var scan = lookup(owner, id);
        Set<String> keys = new HashSet<>();
        List<Selected> selected = new ArrayList<>();
        for (var pick : list) {
            fields(pick, "candidateId", "enabled");
            String key = text(pick, "candidateId");
            boolean enabled = bool(pick, "enabled");
            if (!keys.add(key)) {
                throw invalid("candidateId", "不能重复选择");
            }
            if (scan != null) {
                Candidate candidate = scan.candidates().get(key);
                if (candidate == null || candidate.digest() == null) {
                    throw invalid("candidateId", "候选不存在或不可选");
                }
                selected.add(new Selected(key, candidate, enabled, selected.size()));
            }
        }
        if (scan == null) {
            return receipt(owner, id);
        }
        pending.remove(id);
        var reserved = scan.linked() ? SkillSources.reservations(skills.jdbc, null) : new ArrayList<Root>();
        var names = names(owner);
        List<Install> batch = new ArrayList<>();
        for (var pick : selected) {
            try {
                var candidate = pick.candidate();
                var root = candidate.root();
                if (scan.linked()) {
                    SkillSources.checkLink(reserved, root);
                }
                var data = skills.sources.read(root);
                if (!data.digest().equals(candidate.digest())) {
                    throw SkillFiles.changed();
                }
                if (names.contains(key(data.name()))) {
                    throw nameConflict();
                }
                var item = new Item(UUID.randomUUID().toString(), scope(owner), owner, scan.linked() ? "LINKED" : "IMPORTED",
                    data.name(), data.description(), 1, 1, pick.enabled(), "READY", !data.scripts().isEmpty(), System.currentTimeMillis());
                var stored = skills.versions.prepare(item, data);
                batch.add(new Install(pick, item, stored, data.files(), null));
                names.add(key(data.name()));
                if (scan.linked()) {
                    reserved.add(root);
                }
            } catch (ApiException error) {
                SafeLog.error(LOG, "技能接入失败 candidateId=" + pick.id() + " code=" + error.code(), error);
                batch.add(new Install(pick, null, null, List.of(), error.code()));
            }
            if (batch.size() >= 10) {
                install(scan, batch);
                batch.clear();
            }
        }
        if (!batch.isEmpty()) {
            install(scan, batch);
        }
        return receipt(owner, id);
    }

    /** 每批只持有元数据和已验证快照的位置，目录扫描或写盘失败不影响同批其他合法项。 */
    private void install(Scan scan, List<Install> batch) {
        var ok = batch.stream().filter(i -> i.error() == null).toList();
        var prefix = prefix(scan.owner(), scan.id());
        try {
            skills.tx.executeWithoutResult(tx -> {
                if (!ok.isEmpty()) {
                    append(scan, ok);
                }
                skills.jdbc.batchUpdate("""
                    INSERT INTO skill_operation(id,preview_id,action,scope,agent_id,skill_id,name,after_version,actor,
                        status,error_code,created_at,details) VALUES(?,?,?,?,?,?,?,?,'USER',?,?,?,?)
                    """, batch.stream().map(i -> new Object[]{UUID.randomUUID().toString(), prefix + (100 + i.selected().position()),
                    scan.mode(), scope(scan.owner()), scan.owner(), i.item() == null ? null : i.item().id(),
                    i.selected().candidate().view().get("name"), i.item() == null ? null : 1,
                    i.error() == null ? "APPLIED" : "FAILED", i.error(), System.currentTimeMillis(),
                    json(Map.of("candidateId", i.selected().id(), "expiresAt", scan.expiresAt()))}).toList());
            });
        } catch (RuntimeException error) {
            ok.forEach(i -> skills.versions.discard(i.stored()));
            throw storage(error);
        }
        ok.forEach(i -> skills.versions.finish(i.stored()));
        ok.forEach(i -> skills.changed(i.item(), scan.mode()));
    }

    private void append(Scan scan, List<Install> ok) {
        skills.jdbc.batchUpdate("""
            INSERT INTO skill(id,scope,agent_id,source,name,name_key,description,version,revision,enabled,health,
                has_scripts,created_at,updated_at) VALUES(?,?,?,?,?,?,?,1,1,?,'READY',?,?,?)
            """, ok.stream().map(Install::item).map(item -> new Object[]{item.id(), item.scope(), item.agentId(),
            item.source(), item.name(), key(item.name()), item.description(), item.enabled(), item.hasScripts(),
            item.updatedAt(), item.updatedAt()}).toList());
        skills.jdbc.batchUpdate("""
            INSERT INTO skill_version(skill_id,version,created_at,origin,actor,summary,sha256,storage_id,directory_key)
            VALUES(?,1,?,?,'USER',?,?,?,?)
            """, ok.stream().map(i -> new Object[]{i.item().id(), i.item().updatedAt(), scan.mode(),
            scan.mode() + " " + i.item().name(), i.stored().sha256(), i.stored().storageId(), i.stored().directoryKey()}).toList());
        skills.versions.appendFiles(ok.stream()
            .flatMap(i -> i.files().stream().map(file -> Map.entry(i.stored(), file))).toList());
        if (scan.linked()) {
            skills.jdbc.batchUpdate("""
                INSERT INTO skill_link(skill_id,root_path,root_key,input_path,last_sync_at) VALUES(?,?,?,?,?)
                """, ok.stream().map(i -> {
                var root = i.selected().candidate().root();
                return new Object[]{i.item().id(), root.path(), root.key(), root.input(), i.item().updatedAt()};
            }).toList());
        }
    }
}
