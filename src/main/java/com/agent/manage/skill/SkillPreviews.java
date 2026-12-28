package com.agent.manage.skill;

import com.agent.manage.common.ApiException;
import com.agent.manage.common.SafeLog;
import com.agent.manage.skill.SkillService.Item;
import com.agent.manage.skill.SkillService.Write;
import com.agent.manage.skill.SkillSources.Link;
import com.agent.manage.skill.SkillSources.Root;
import com.agent.manage.skill.SkillValidator.Bundle;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import static com.agent.manage.skill.SkillService.*;
import static com.agent.manage.skill.SkillValidator.*;
import static com.agent.manage.skill.SkillVersions.*;

/** 预览只保留在内存。确认仅根据已展示的动作重算，收据与版本在同一事务提交。 */
final class SkillPreviews {
    private static final Logger LOG = LoggerFactory.getLogger(SkillPreviews.class);
    private final SkillService skills;
    private final Map<String, Pending> drafts = new HashMap<>();

    SkillPreviews(SkillService skills) {
        this.skills = skills;
    }

    record Draft(Write write, Bundle before, boolean writeBack, Map<String, Object> view, List<String> affected) {}
    private record Pending(String owner, long expiresAt, JsonNode request, Map<String, Object> view,
                           Root root, List<String> affected) {}

    void expire(long now) {
        drafts.values().removeIf(draft -> draft.expiresAt() <= now);
    }

    void invalidate(String agent, String skillId) {
        drafts.values().removeIf(p -> skillId != null
            ? skillId.equals(p.request().path("skillId").asText(null))
            : Objects.equals(p.owner(), agent) || Objects.equals(p.request().path("targetAgentId").asText(null), agent));
    }

    private static String receipt(String owner, String id) {
        return "P:" + (owner == null ? "" : owner) + ":" + id;
    }

    Map<String, Object> preview(String owner, JsonNode request) {
        expire(System.currentTimeMillis());
        String id = UUID.randomUUID().toString();
        long expires = System.currentTimeMillis() + 300000;
        var draft = assemble(owner, request, id, expires, false);
        drafts.put(id, new Pending(owner, expires, request, draft.view(), draft.write().link(), draft.affected()));
        return draft.view();
    }

    Map<String, Object> get(String owner, String id, boolean confirm) {
        skills.agent(owner);
        expire(System.currentTimeMillis());
        var pending = drafts.get(id);
        if (pending != null && !Objects.equals(owner, pending.owner())) {
            throw missing();
        }
        if (pending == null) {
            return skills.receipt(receipt(owner, id));
        }
        if (!confirm) {
            return pending.view();
        }
        drafts.remove(id);
        try {
            var fresh = assemble(owner, pending.request(), id, pending.expiresAt(), false);
            if (!fresh.view().equals(pending.view()) || !fresh.affected().equals(pending.affected())
                || !Objects.equals(fresh.write().link(), pending.root())
                || pending.expiresAt() <= System.currentTimeMillis()) {
                throw SkillFiles.changed();
            }
            return apply(fresh, null);
        } catch (ApiException error) {
            String status = "SKILL_WRITE_UNCERTAIN".equals(error.code()) ? "PENDING_REVIEW" : "FAILED";
            skills.audit(receipt(owner, id), text(pending.request(), "action"), owner, null,
                null, "USER", status, error.code(), null);
            SafeLog.error(LOG, "技能预览确认失败 code=" + error.code(), error);
            throw error;
        }
    }

    Draft suggestion(String agent, JsonNode request) {
        if (agent == null || !skills.agent(agent)) {
            throw stale();
        }
        fields(request, "action", "skillId", "baseVersion", "enabled", "files", "reason", "impact");
        String action = text(request, "action");
        if (!Set.of("CREATE", "EDIT").contains(action) || "CREATE".equals(action)
            && (request.hasNonNull("skillId") || request.hasNonNull("baseVersion"))) {
            throw new ApiException(403, "SKILL_ACTION_DENIED", "仅可申请新建或编辑本角色的专属技能");
        }
        return assemble(agent, request, null, 0L, true);
    }

    private static void validateFields(String action, JsonNode request) {
        switch (action) {
            case "CREATE" -> fields(request, "action", "files", "enabled");
            case "EDIT" -> fields(request, "action", "skillId", "expectedRevision", "baseVersion", "files");
            case "SET_ENABLED" -> fields(request, "action", "skillId", "expectedRevision", "enabled");
            case "RESTORE" -> fields(request, "action", "skillId", "expectedRevision", "fromVersion");
            case "COPY", "PUBLISH" -> fields(request, "action", "skillId", "expectedRevision", "fromVersion",
                "targetScope", "targetAgentId", "targetName", "enabled");
            case "RELINK" -> fields(request, "action", "skillId", "expectedRevision", "rootPath");
            default -> throw invalid("action", "不支持该操作");
        }
    }

    private Draft assemble(String owner, JsonNode request, String id, long expires, boolean proposal) {
        String action = text(request, "action");
        if (!proposal) {
            validateFields(action, request);
        }
        skills.agent(owner);
        boolean copy = "COPY".equals(action) || "PUBLISH".equals(action);
        Item source = "CREATE".equals(action) ? null : skills.item(owner, text(request, "skillId"));
        if (source != null && !proposal && number(request, "expectedRevision") != source.revision()) {
            throw new ApiException(409, "SKILL_REVISION_CONFLICT", "技能已变化，请刷新并比较",
                Map.of("skillId", source.id(), "expectedRevision", number(request, "expectedRevision"),
                    "actualRevision", source.revision(), "actualVersion", source.version()));
        }
        if ("EDIT".equals(action) && (number(request, "baseVersion") != source.version() ||
            proposal && request.hasNonNull("enabled") && bool(request, "enabled") != source.enabled())) {
            throw new ApiException(409, "SKILL_REVISION_CONFLICT", "请重新核对基准版本及启用状态");
        }
        String targetOwner = owner;
        Integer prior = null;
        if (copy || "RESTORE".equals(action)) {
            prior = number(request, "fromVersion");
        }
        if (copy) {
            targetOwner = "COPY".equals(action) ? text(request, "targetAgentId") : null;
            if (Objects.equals(owner, targetOwner) || !scope(targetOwner).equals(text(request, "targetScope"))
                || (targetOwner == null && !request.path("targetAgentId").isNull())) {
                throw invalid("targetScope", "复制需指定其他专属空间，发布需从专属空间到公共空间");
            }
            skills.agent(targetOwner);
        }
        Item current = copy ? null : source;
        boolean toggle = "SET_ENABLED".equals(action);
        boolean enabled = current == null || toggle ? bool(request, "enabled") : current.enabled();
        if (toggle && current.enabled() == enabled) {
            throw invalid("enabled", "开关未变化");
        }
        Link link = source != null && "LINKED".equals(source.source()) ? skills.link(source.id()) : null;
        Root root = link == null || copy ? null : link.root();
        Bundle base = current == null || toggle ? null : skills.versions.load(current, current.version());
        boolean writeBack = root != null && ("EDIT".equals(action) || "RESTORE".equals(action));
        if (writeBack && ("SKILL_WRITE_UNCERTAIN".equals(link.errorCode())
            || !skills.sources.read(root).digest().equals(base.digest()))) {
            throw SkillFiles.changed();
        }
        Bundle next;
        switch (action) {
            case "CREATE", "EDIT" -> next = request(request.path("files"), base, proposal);
            case "COPY", "PUBLISH" -> {
                next = rename(skills.versions.load(source, prior), text(request, "targetName"));
                checkSharing(next);
            }
            case "RESTORE" -> next = skills.versions.load(source, prior);
            case "RELINK" -> {
                if (link == null) {
                    throw invalid("rootPath", "仅关联技能可以重新关联");
                }
                root = skills.sources.resolve(text(request, "rootPath"));
                SkillSources.checkLink(SkillSources.reservations(skills.jdbc, current.id()), root);
                next = skills.sources.read(root);
                if (root.equals(link.root()) && "READY".equals(current.health()) && next.digest().equals(base.digest())) {
                    throw invalid("rootPath", "目录和内容均未变化");
                }
            }
            case "SET_ENABLED" -> next = null;
            default -> throw invalid("action", "不支持该操作");
        }
        String name = toggle ? current.name() : next.name();
        skills.unique(targetOwner, name, current == null ? null : current.id());
        String origin = proposal ? "APPROVED" : "EDIT".equals(action) ? "SAVE" : action;
        var changes = diff(base, next);
        if (changes.isEmpty() && !toggle && !"RELINK".equals(action)) {
            throw invalid("files", "内容没有变化，无需保存");
        }
        if (proposal && changes.stream().anyMatch(c -> Boolean.TRUE.equals(c.get("binary")))) {
            throw new ApiException(403, "SKILL_ACTION_DENIED", "二进制文件变更需由用户在编辑器完成");
        }
        String type = current != null ? current.source() : copy ? "COPIED" : "CREATED";
        var write = new Write(targetOwner, current, type, enabled, next, root, action, origin, proposal ? "AGENT" : "USER",
            "RESTORE".equals(action) ? prior : null, null, proposal ? null : receipt(owner, id));
        var affected = new java.util.ArrayList<String>();
        var impact = impact(targetOwner, current, name, enabled, writeBack, affected);
        impact.put("scripts", next == null ? skills.versions.files(current, current.version()).stream()
            .filter(file -> "SCRIPT".equals(file.kind())).map(FileInfo::path).toList() : next.scripts());
        String external = root == null ? null : root.path();
        Map<String, Object> view;
        if (proposal) {
            view = map("action", action, "skillId", current == null ? null : current.id(), "scope", "PRIVATE",
                "baseVersion", current == null ? null : current.version(), "name", name, "enabled", enabled, "source", type,
                "reason", text(request, "reason"), "impact", text(request, "impact"), "effects", impact,
                "writeBack", writeBack, "externalPath", external, "changes", changes,
                "revision", current == null ? null : current.revision(), "rootKey", root == null ? null : root.key(),
                "sha256", next.digest(), "baseSha256", base == null ? null : base.digest());
        } else {
            var from = source == null ? null : map("scope", source.scope(), "agentId", owner, "skillId", source.id(),
                "name", source.name(), "version", prior == null ? source.version() : prior, "revision", source.revision(),
                "externalPath", link == null ? null : link.rootPath());
            var target = map("scope", scope(targetOwner), "agentId", targetOwner, "skillId", current == null ? null : current.id(),
                "name", name, "enabled", enabled, "externalPath", external, "source", type,
                "version", current == null ? 1 : current.version() + (changes.isEmpty() ? 0 : 1));
            view = map("previewId", id, "action", action, "status", "PREVIEW", "expiresAt", expires,
                "source", from, "target", target, "changes", changes, "impact", impact, "blockingErrors", List.of(),
                "warnings", writeBack ? List.of("确认后将写回已关联的本地原件") : List.of());
        }
        return new Draft(write, base, writeBack, view, affected);
    }

    /** 对公共变更用集合查询计算实际影响。专属变更仅披露本角色将覆盖或恢复的公共项。 */
    private Map<String, Object> impact(String owner, Item prior, String name, boolean enabled, boolean external,
                                      List<String> affected) {
        var before = prior == null ? null : prior.name();
        List<String> overrides = List.of(), fallbacks = List.of();
        if (owner == null) {
            String id = prior == null ? null : prior.id();
            // 未公开的角色清单同时用于确认校验，避免影响人数不变但实际目标已换人。
            affected.addAll(skills.jdbc.queryForList("""
                SELECT a.id FROM agent a WHERE a.deleted_at IS NULL AND a.enabled=1
                AND NOT EXISTS(SELECT 1 FROM skill_preference p WHERE p.skill_id=? AND p.agent_id=a.id AND p.preference='DISABLED')
                AND NOT EXISTS(SELECT 1 FROM skill s WHERE s.agent_id=a.id AND s.enabled=1 AND s.name_key=?)
                ORDER BY a.id
                """, String.class, id, key(name)));
        } else {
            affected.add(owner);
            var names = skills.jdbc.queryForList("""
                SELECT s.name_key FROM skill s WHERE s.agent_id IS NULL AND s.name_key IN (?,?)
                AND s.enabled=1 AND s.health='READY' AND NOT EXISTS (
                    SELECT 1 FROM skill_preference p WHERE p.agent_id=? AND p.skill_id=s.id AND p.preference='DISABLED')
                """, String.class, key(name), before == null ? "" : key(before), owner);
            if (enabled && names.contains(key(name))) {
                overrides = List.of(name);
            }
            if (before != null && prior.enabled() && (!enabled || !key(before).equals(key(name))) && names.contains(key(before))) {
                fallbacks = List.of(before);
            }
        }
        return map("affectedAgents", affected.size(), "overrides", overrides, "fallbacks", fallbacks, "writeBack", external);
    }

    Map<String, Object> apply(Draft draft, String taskId) {
        Write op = draft.write();
        if ("SET_ENABLED".equals(op.action())) {
            return skills.toggle(op.current(), op.enabled(), op.preview());
        }
        if (taskId != null) {
            op = new Write(op.owner(), op.current(), op.source(), op.enabled(), op.bundle(), op.link(),
                op.action(), op.origin(), op.actor(), op.restored(), taskId, null);
        }
        return skills.commit(op, draft.before(), draft.writeBack());
    }
}
