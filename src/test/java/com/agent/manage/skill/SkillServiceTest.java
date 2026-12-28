package com.agent.manage.skill;

import com.agent.manage.common.ApiException;
import com.agent.manage.common.Events;
import com.agent.manage.config.PlatformProperties;
import com.agent.manage.project.ProjectService;
import com.fasterxml.jackson.databind.JsonNode;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipInputStream;

import static com.agent.manage.skill.SkillVersions.JSON;
import static com.agent.manage.skill.SkillVersions.map;
import static org.junit.jupiter.api.Assertions.*;

class SkillServiceTest {
    @TempDir Path tmp;
    private SkillService skills;
    private PlatformProperties props;
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private HikariDataSource source;

    @BeforeEach
    void setup(TestInfo test) {
        props = new PlatformProperties(tmp.resolve("data"), null, null);
        connect(test.getTags().contains("catalog-restart"));
        tx.executeWithoutResult(status ->
            new ResourceDatabasePopulator(new ClassPathResource("db/schema.sql")).execute(source));
    }

    /** 普通用例使用单连接 SQLite；验证恢复的用例关闭连接池后重开同一个磁盘数据库。 */
    private void connect(boolean file) {
        var config = new HikariConfig();
        config.setJdbcUrl(file ? "jdbc:sqlite:" + tmp.resolve("catalog.db") : "jdbc:sqlite::memory:");
        config.addDataSourceProperty("foreign_keys", "on");
        config.setMaximumPoolSize(1);
        source = new HikariDataSource(config);
        jdbc = new JdbcTemplate(source);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        skills = new SkillService(jdbc, tx, props, new Events());
    }

    private void restart() {
        close();
        connect(true);
        skills.recover();
    }

    @AfterEach
    void close() {
        source.close();
    }

    private static JsonNode tree(Object value) {
        return JSON.valueToTree(value);
    }

    private static String entry(String name, String text) {
        return "---\nname: " + name + "\ndescription: 整理记录\n---\n" + text;
    }

    private static List<Map<String, String>> files(String name, String text) {
        return List.of(Map.of("path", "SKILL.md", "text", entry(name, text)));
    }

    private Map<String, Object> preview(String agent, Object... fields) {
        return skills.previews.preview(agent, tree(map(fields)));
    }

    private JsonNode confirm(String agent, Map<String, Object> draft) {
        return tree(skills.previews.get(agent, (String) draft.get("previewId"), true));
    }

    private String create(String agent, String name) {
        return confirm(agent, preview(agent, "action", "CREATE", "enabled", true, "files", files(name, "初始内容")))
            .get("skillId").asText();
    }

    private List<String> ids(String agent) {
        return skills.effective(agent).stream().map(SkillService.Item::id).toList();
    }

    private static void rejected(String code, org.junit.jupiter.api.function.Executable call) {
        assertEquals(code, assertThrows(ApiException.class, call).code());
    }

    @Test
    void isolatesOwnersShadowsNamesAndKeepsPreferencesAcrossGlobalToggles() {
        String shared = create(null, "Report");
        String own = create("writer", "Ｒｅｐｏｒｔ");
        assertEquals(List.of(own), ids("writer"));
        assertEquals(List.of(shared), ids("designer"));
        rejected("SKILL_NOT_FOUND", () -> skills.detail("designer", own));
        rejected("SKILL_NOT_FOUND", () -> skills.detail(null, own));
        assertTrue(skills.snapshots("designer", Map.of(own, 1)).isEmpty());
        var draft = preview("writer", "action", "SET_ENABLED", "skillId", own, "expectedRevision", 1, "enabled", false);
        assertEquals("Ｒｅｐｏｒｔ", tree(draft).at("/impact/fallbacks/0").asText());
        assertEquals(1, confirm("writer", draft).get("version").asInt());
        assertEquals(List.of(shared), ids("writer"));
        rejected("SKILL_NAME_CONFLICT", () -> create("writer", "report"));
        var preference = tree(Map.of("preference", "DISABLED", "expectedPreference", "FOLLOW"));
        skills.preference("writer", shared, preference);
        rejected("SKILL_REVISION_CONFLICT", () -> skills.preference("writer", shared, preference));
        confirm(null, preview(null, "action", "SET_ENABLED", "skillId", shared, "expectedRevision", 1, "enabled", false));
        assertTrue(ids("designer").isEmpty());
        confirm(null, preview(null, "action", "SET_ENABLED", "skillId", shared, "expectedRevision", 2, "enabled", true));
        assertTrue(ids("writer").isEmpty());
        assertEquals(List.of(shared), ids("designer"));
    }

    @Test
    @Tag("catalog-restart")
    void previewVersionConflictRestartReplayAndFrozenSnapshot() {
        String own = create("writer", "周报");
        var old = preview("writer", "action", "EDIT", "skillId", own, "expectedRevision", 1, "baseVersion", 1,
            "files", files("周报", "窗口一"));
        var newer = preview("writer", "action", "EDIT", "skillId", own, "expectedRevision", 1, "baseVersion", 1,
            "files", files("周报", "窗口二"));
        rejected("SKILL_NOT_FOUND", () -> confirm("designer", old));
        JsonNode ack = confirm("writer", newer);
        assertEquals(2, ack.get("version").asInt());
        rejected("SKILL_REVISION_CONFLICT", () -> confirm("writer", old));
        var unsaved = preview("writer", "action", "RESTORE", "skillId", own, "expectedRevision", 2, "fromVersion", 1);
        restart();
        assertEquals(ack, confirm("writer", newer));
        rejected("SKILL_PREVIEW_EXPIRED", () -> confirm("writer", unsaved));
        assertArrayEquals(entry("周报", "初始内容").getBytes(java.nio.charset.StandardCharsets.UTF_8),
            skills.snapshot("writer", own, 1).get("SKILL.md"));
        assertEquals(3, confirm("writer", preview("writer", "action", "RESTORE", "skillId", own,
            "expectedRevision", 2, "fromVersion", 1)).get("version").asInt());
        assertEquals(1, skills.versions.detail(skills.item("writer", own), 3).get("restoredFrom"));
        assertEquals(3, skills.versions.list(skills.item("writer", own), 1, 1).get("total"));
    }

    @Test
    void copyPublishRestoreAndZipDoNotShareVersionPointers() throws IOException {
        var created = confirm(null, preview(null, "action", "CREATE", "enabled", true, "files", List.of(
            map("path", "SKILL.md", "text", entry("周报", "参考 references/格式.md。")),
            map("path", "references/格式.md", "text", "结论"),
            map("path", "assets/example.png", "base64", "AAEA"))));
        String shared = created.get("skillId").asText();
        String own = confirm(null, preview(null, "action", "COPY", "skillId", shared, "expectedRevision", 1,
            "fromVersion", 1, "targetScope", "PRIVATE", "targetAgentId", "writer", "targetName", "周报",
            "enabled", true)).get("skillId").asText();
        String published = confirm("writer", preview("writer", "action", "PUBLISH", "skillId", own, "expectedRevision", 1,
            "fromVersion", 1, "targetScope", "PUBLIC", "targetAgentId", null, "targetName", "月报",
            "enabled", true)).get("skillId").asText();
        assertEquals("月报", skills.item(null, published).name());
        String other = confirm("writer", preview("writer", "action", "COPY", "skillId", own, "expectedRevision", 1,
            "fromVersion", 1, "targetScope", "PRIVATE", "targetAgentId", "designer", "targetName", "图示",
            "enabled", false)).get("skillId").asText();
        rejected("SKILL_NOT_FOUND", () -> skills.item("writer", other));
        var edit = preview("writer", "action", "EDIT", "skillId", own, "expectedRevision", 1, "baseVersion", 1, "files",
            List.of(map("path", "SKILL.md", "keepPath", "SKILL.md"), map("path", "references/格式.md", "text", "修改")));
        assertTrue(tree(edit).at("/changes/0/binary").asBoolean());
        assertEquals("DELETE", tree(edit).at("/changes/0/changeType").asText());
        confirm("writer", edit);
        assertFalse(skills.snapshot("writer", own, 2).containsKey("assets/example.png"));
        var original = skills.versions.load(skills.item(null, published), 1);
        try (var zip = new ZipInputStream(new ByteArrayInputStream(SkillVersions.zip(original)))) {
            var names = new HashSet<String>();
            for (var file = zip.getNextEntry(); file != null; file = zip.getNextEntry()) {
                names.add(file.getName());
                assertArrayEquals(original.bytes().get(file.getName()), zip.readAllBytes());
            }
            assertEquals(original.bytes().keySet(), names);
        }
    }

    private static void make(Path path, String name, String text) throws IOException {
        Files.createDirectories(path);
        Files.writeString(path.resolve("SKILL.md"), entry(name, text));
    }

    private JsonNode scan(String owner, Path path, String mode) {
        return tree(skills.scans.scan(owner, tree(map("mode", mode, "rootPath", path.toString()))));
    }

    private JsonNode install(String owner, JsonNode scan) {
        var picks = new java.util.ArrayList<Map<String, Object>>();
        scan.get("items").forEach(i -> {
            if (i.get("selectable").asBoolean()) {
                picks.add(map("candidateId", i.get("candidateId").asText(), "enabled", true));
            }
        });
        return tree(skills.scans.confirm(owner, scan.get("scanId").asText(), tree(Map.of("selections", picks))));
    }

    @Test
    @Tag("catalog-restart")
    void importsOnlyValidUnchangedSelectionsAndKeepsOriginalsIndependent() throws IOException {
        var path = tmp.resolve("incoming");
        make(path.resolve("a"), "一", "原件");
        make(path.resolve("b"), "二", "原件");
        make(path.resolve("c"), "三", "原件");
        Files.writeString(path.resolve("c/.env"), "sample");
        var scan = scan("writer", path, "IMPORT");
        assertFalse(scan.at("/items/2/selectable").asBoolean());
        make(path.resolve("b"), "二", "扫描后已变更");
        var receipt = install("writer", scan);
        assertEquals("APPLIED", receipt.at("/items/0/status").asText());
        assertEquals("FAILED", receipt.at("/items/1/status").asText());
        restart();
        assertEquals(receipt, install("writer", scan));
        make(path.resolve("a"), "一", "外部变化");
        skills.refreshVisible("writer");
        assertEquals(1, ids("writer").size());
        assertEquals(1, skills.item("writer", ids("writer").getFirst()).version());
    }

    @Test
    void linkSyncMissingReplacementAndExplicitRelinkNeverSilentlyFallBack() throws IOException {
        String shared = create(null, "总结");
        var root = tmp.resolve("linked");
        make(root, "总结", "版本一");
        String id = install("writer", scan("writer", root, "LINK")).at("/items/0/skillId").asText();
        assertNotEquals(shared, id);
        assertFalse(scan("designer", root, "LINK").at("/items/0/selectable").asBoolean());
        make(root, "总结", "版本二");
        skills.refreshVisible("writer");
        skills.refreshVisible("writer");
        assertEquals(2, skills.item("writer", id).version());
        var edit = preview("writer", "action", "EDIT", "skillId", id, "expectedRevision", 2, "baseVersion", 2,
            "files", files("总结", "版本三"));
        assertTrue(tree(edit).at("/impact/writeBack").asBoolean());
        confirm("writer", edit);
        assertEquals(entry("总结", "版本三"), Files.readString(root.resolve("SKILL.md")));
        skills.refreshVisible("writer");
        assertEquals(3, skills.item("writer", id).version());
        Files.move(root, tmp.resolve("moved"));
        skills.refreshVisible("writer");
        assertEquals("MISSING", skills.item("writer", id).health());
        assertTrue(ids("writer").isEmpty());
        make(root, "总结", "替换原目录");
        skills.refreshVisible("writer");
        assertEquals("REPLACED", skills.item("writer", id).health());
        assertTrue(ids("writer").isEmpty());
        confirm("writer", preview("writer", "action", "RELINK", "skillId", id, "expectedRevision", 5, "rootPath", root.toString()));
        assertEquals(List.of(id), ids("writer"));
        assertEquals(4, skills.item("writer", id).version());
        assertEquals(entry("总结", "版本三"), Files.readString(tmp.resolve("moved/SKILL.md")));
    }

    @Test
    void projectAndLinkRootsAreMutuallyExclusiveInBothDirections() throws IOException {
        var project = new ProjectService(jdbc, props);
        var base = tmp.resolve("workspace");
        var folder = base.resolve("linked");
        make(folder, "示例", "独立目录");
        Files.createDirectories(folder.resolve("sub"));
        install(null, scan(null, folder, "LINK"));
        rejected("SKILL_ROOT_CONFLICT", () -> project.create("父", base.toString()));
        rejected("SKILL_ROOT_CONFLICT", () -> project.create("子", folder.resolve("sub").toString()));
        var other = tmp.resolve("other");
        make(other.resolve("skill"), "另一个", "项目内");
        project.create("项目", other.toString());
        var conflict = scan("writer", other.resolve("skill"), "LINK");
        assertEquals("SKILL_ROOT_CONFLICT", conflict.at("/items/0/reason").asText());
        assertTrue(scan("writer", other.resolve("skill"), "IMPORT").at("/items/0/selectable").asBoolean());
    }

    @Test
    void aliasesDeduplicateButInteriorRedirectsAreDenied() throws Exception {
        Path parent = Files.createDirectories(tmp.resolve("test"));
        Path real = parent.resolve("real"), alias = parent.resolve("alias");
        make(real, "目录别名", "示例");
        if (com.sun.jna.Platform.isWindows()) {
            // 固定参数，操作范围只有本测试的临时目录。
            var link = new ProcessBuilder("cmd.exe", "/d", "/c", "mklink", "/J", "alias", "real")
                .directory(parent.toFile()).start();
            assertEquals(0, link.waitFor());
        } else {
            Files.createSymbolicLink(alias, real);
        }
        try {
            var candidate = scan("writer", parent, "LINK");
            assertEquals(1, candidate.get("items").size());
            assertEquals(1, candidate.at("/items/0/aliases").size());
            assertTrue(candidate.at("/items/0/selectable").asBoolean());
            assertEquals(real.toRealPath(), Path.of(candidate.at("/items/0/resolvedPath").asText()));
            make(parent, "容器", "子目录不能是链接");
            assertFalse(scan("writer", parent, "IMPORT").at("/items/0/selectable").asBoolean());
        } finally {
            Files.deleteIfExists(alias);
        }
    }

    @Test
    @Tag("catalog-restart")
    void restartChecksUncommittedVersionsAndBlocksUncertainExternalWrites() throws IOException {
        var path = tmp.resolve("external");
        make(path, "中断测试", "保留原件");
        String id = install("writer", scan("writer", path, "LINK")).at("/items/0/skillId").asText();
        var before = skills.item("writer", id);
        var target = new SkillService.Item(id, "PRIVATE", "writer", "LINKED", before.name(), before.description(),
            2, 2, true, "READY", false, System.currentTimeMillis());
        var stage = skills.versions.prepare(target, skills.versions.load(before, 1));
        var folder = skills.versions.location("writer", id, stage.storageId());
        assertTrue(Files.exists(folder));
        jdbc.update("UPDATE skill_link SET error_code='SKILL_WRITE_UNCERTAIN' WHERE skill_id=?", id);
        restart();
        assertFalse(Files.exists(folder));
        assertEquals("UNREADABLE", skills.item("writer", id).health());
        skills.refreshVisible("writer");
        assertTrue(ids("writer").isEmpty());
        assertEquals(entry("中断测试", "保留原件"), Files.readString(path.resolve("SKILL.md")));
    }

    @Test
    void linkedWriteBackDoesNotOverwriteConcurrentEditsAndCanRenameFiles() throws IOException {
        var path = tmp.resolve("write-back");
        make(path, "回写", "正文");
        Files.writeString(path.resolve("example.txt"), "内容");
        String id = install("writer", scan("writer", path, "LINK")).at("/items/0/skillId").asText();
        var edit = List.of(map("path", "SKILL.md", "keepPath", "SKILL.md"),
            map("path", "Example.txt", "keepPath", "example.txt"),
            map("path", "references/说明.txt", "text", "新材料"));
        var blocked = preview("writer", "action", "EDIT", "skillId", id, "expectedRevision", 1, "baseVersion", 1, "files", edit);
        Files.writeString(path.resolve("example.txt"), "他人修改");
        rejected("SKILL_SOURCE_CHANGED", () -> confirm("writer", blocked));
        assertEquals("他人修改", Files.readString(path.resolve("example.txt")));
        assertFalse(Files.exists(path.resolve("references")));
        skills.refreshVisible("writer");
        var fresh = preview("writer", "action", "EDIT", "skillId", id, "expectedRevision", 2, "baseVersion", 2, "files", edit);
        assertEquals(3, confirm("writer", fresh).get("version").asInt());
        assertEquals("他人修改", Files.readString(path.resolve("Example.txt")));
        assertEquals("新材料", Files.readString(path.resolve("references/说明.txt")));
        assertTrue(skills.snapshot("writer", id, 3).containsKey("Example.txt"));
        skills.refreshVisible("writer");
        assertEquals(3, skills.item("writer", id).version());
    }

    @Test
    void publicPreviewChecksAffectedIdentitiesEvenIfCountStaysTheSame() {
        String id = create(null, "总开关");
        var disable = tree(map("preference", "DISABLED", "expectedPreference", "FOLLOW"));
        skills.preference("writer", id, disable);
        var change = preview(null, "action", "SET_ENABLED", "skillId", id, "enabled", false, "expectedRevision", 1);
        assertEquals(1, tree(change).at("/impact/affectedAgents").asInt());
        skills.preference("writer", id, tree(map("preference", "FOLLOW", "expectedPreference", "DISABLED")));
        skills.preference("designer", id, disable);
        rejected("SKILL_SOURCE_CHANGED", () -> confirm(null, change));
        assertTrue(skills.item(null, id).enabled());
    }

    @Test
    void cleanupRejectsUnknownFilesBeforeDeletingAnythingAndAcceptsMissingOutputs() throws IOException {
        Path root = tmp.resolve("managed/execution");
        Files.createDirectories(root.resolve("outputs"));
        Path log = Files.writeString(root.resolve("execution.log"), "日志");
        Path result = Files.writeString(root.resolve("outputs/ok.txt"), "结果");
        Path extra = Files.writeString(root.resolve("outputs/other.txt"), "额外内容");
        String key = SkillFiles.directoryKey(root);
        var files = java.util.Set.of("execution.log", "outputs/ok.txt", "outputs/missing.txt");
        var dirs = java.util.Set.of("outputs");
        rejected("SKILL_SOURCE_CHANGED", () -> SkillFiles.eraseChecked(root, key, files, dirs));
        assertTrue(Files.exists(log) && Files.exists(result) && Files.exists(extra));
        Files.delete(extra);
        rejected("SKILL_SOURCE_CHANGED", () -> SkillFiles.removeEmpty(root.getParent()));
        if (com.sun.jna.Platform.isWindows()) {
            try (var lock = new SkillFiles()) {
                lock.pin(result, false);
                assertThrows(IOException.class, () -> SkillFiles.eraseChecked(root, key, files, dirs));
                assertTrue(Files.exists(log) && Files.exists(result));
            }
        }
        SkillFiles.eraseChecked(root, key, files, dirs);
        SkillFiles.removeEmpty(root.getParent());
        assertFalse(Files.exists(root.getParent()));
    }

    @Test
    void rejectsTraversalDuplicateWindowsNamesHardLinksAndOutdatedSuggestions() throws IOException {
        for (String path : List.of("../x", "C:/x", "a\\b", "a/", "NUL.txt", "x:stream", "file.", ".ssh/x", ".env")) {
            assertThrows(ApiException.class, () -> SkillValidator.path(path), path);
        }
        rejected("INVALID_SKILL", () -> preview(null, "action", "CREATE", "enabled", true, "files", List.of(
            map("path", "SKILL.md", "text", entry("名称", "正文")), map("path", "A/B.txt", "text", "a"),
            map("path", "a/b.TXT", "text", "b"))));
        rejected("INVALID_SKILL", () -> preview(null, "action", "CREATE", "enabled", true,
            "files", files("错误引用", "参考 ../outside.md")));
        var path = tmp.resolve("bad");
        make(path, "示例", "测试硬链接");
        Files.createLink(path.resolve("other.txt"), path.resolve("SKILL.md"));
        assertFalse(scan(null, path, "IMPORT").at("/items/0/selectable").asBoolean());
        var action = map("action", "CREATE", "files", files("提议", "仅供核对"), "reason", "多次重复",
            "impact", "本角色", "enabled", true);
        var proposal = skills.suggest("writer", action);
        assertTrue(ids("writer").isEmpty());
        action.put("files", files("提议", "未批准修改"));
        rejected("SKILL_APPROVAL_STALE", () -> skills.saveSuggestion("writer", "t", action, proposal));
        assertTrue(ids("writer").isEmpty());
    }
}
