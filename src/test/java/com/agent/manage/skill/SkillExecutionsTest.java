package com.agent.manage.skill;

import com.agent.manage.artifact.ArtifactService;
import com.agent.manage.common.ApiException;
import com.agent.manage.common.Events;
import com.agent.manage.config.PlatformProperties;
import com.agent.manage.project.MavenOutput;
import com.agent.manage.project.ProjectService;
import com.agent.manage.project.WindowsSandbox;
import com.agent.manage.task.TaskStore.Task;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 只替代解释器和技能仓库，使用独立 SQLite、真实项目文件、审批范围校验和输出存储。 */
class SkillExecutionsTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SCRIPT = "scripts/run.py";
    private static final String REFERENCE = "references/format.txt";
    private static final String AGENT = "writer";
    private final SkillScriptRunner runner = mock(SkillScriptRunner.class);
    private final SkillService catalog = mock(SkillService.class);
    @TempDir Path temp;
    private Path data;
    private HikariDataSource source;
    private JdbcTemplate jdbc;
    private ProjectService projects;
    private SkillExecutions service;
    private ObjectNode action;

    @BeforeEach
    void setup() {
        data = temp.resolve("isolated-data");
        var properties = new PlatformProperties(data, Path.of("test.exe"), "");
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:sqlite::memory:");
        config.addDataSourceProperty("foreign_keys", "on");
        config.setMaximumPoolSize(1);
        source = new HikariDataSource(config);
        new ResourceDatabasePopulator(new ClassPathResource("db/schema.sql")).execute(source);
        jdbc = new JdbcTemplate(source);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        projects = new ProjectService(jdbc, properties);
        service = new SkillExecutions(jdbc, tx, catalog, runner, projects, new Events(), properties);
        var files = Map.of("SKILL.md", "---\nname: demo\ndescription: format\n---\nrun".getBytes(UTF_8),
            SCRIPT, "print('demo')".getBytes(UTF_8), REFERENCE, "abc".getBytes(UTF_8));
        when(catalog.snapshot(AGENT, "s", 1)).thenReturn(files);
        when(runner.runtime(SCRIPT)).thenReturn(new SkillScriptRunner.Runtime("PYTHON", temp.resolve("py.exe"), "1".repeat(64)));
        jdbc.update("INSERT INTO conversation(id,agent_id,title,created_at) VALUES('c','writer','one',1)");
        jdbc.update("""
            INSERT INTO task(id,agent_id,conversation_id,status,goal,created_at)
            VALUES('t','writer','c','SAVING','test',2),('source','writer','c','COMPLETED','source',1)
            """);
        jdbc.update("INSERT INTO task_skill_context(task_id,agent_id,mode,state,round) VALUES('t','writer','EXPLICIT','LOADED',1)");
        jdbc.update("""
            INSERT INTO task_skill_snapshot(task_id,agent_id,skill_id,scope,name,version,trigger,position,sha256)
            VALUES('t','writer','s','PRIVATE','demo',1,'PICKER',0,?)
            """, SkillValidator.validate(files).digest());
        jdbc.update("""
            INSERT INTO task_skill_usage(task_id,skill_id,round,status,references_json)
            VALUES('t','s',1,'LOADED','["references/format.txt"]')
            """);
        action = JSON.valueToTree(Map.of("skillId", "s", "relativePath", SCRIPT, "args", List.of("--format", "md"),
            "reason", "示例", "inputs", List.of(), "outputs", List.of("weekly.md"), "timeoutSeconds", 30));
    }

    @AfterEach
    void stop() {
        service.shutdown();
        source.close();
    }

    private Task task(String project, String source, String sourceId) {
        return new Task("t", AGENT, "c", "SAVING", null, "test", "", null, 2L, null, null, false, null, null,
            "TEXT", null, null, source, sourceId, project, null, null, null, null, null);
    }

    private Task task() {
        return task(null, "USER", null);
    }

    private void input(String source, String path) {
        action.putArray("inputs").addObject().put("sourceType", source).put("path", path).put("displayName", "copy.txt");
    }

    private Map<String,Object> prepare(Task task) {
        return service.prepare(task, "s", 1, action);
    }

    private String register() {
        var payload = prepare(task());
        String json = JSON.valueToTree(Map.of("kind", "SKILL_SCRIPT", "payload", payload)).toString();
        var bytes = json.getBytes(UTF_8);
        jdbc.update("""
            INSERT INTO approval_request(id,task_id,version,status,delivery_type,file_name,content,size_bytes,sha256,created_at)
            VALUES('ap','t',1,'APPROVED','SKILL_SCRIPT','script',?,?,?,3)
            """, json, bytes.length, ArtifactService.digest(bytes));
        jdbc.update("INSERT INTO skill_approval(approval_id,skill_id,skill_version,round) VALUES('ap','s',1,1)");
        return service.register(task(), "ap", payload);
    }

    @Test
    void bindsProjectBytesRatherThanAcceptingArbitraryPaths() throws Exception {
        Path project = Files.createDirectory(temp.resolve("my-project"));
        Path file = Files.writeString(project.resolve("input.txt"), "one");
        String id = projects.create("project", project.toString()).id();
        var task = task(id, "USER", null);
        input("PROJECT", "input.txt");
        assertThrows(ApiException.class, () -> prepare(task()));
        var draft = prepare(task);
        service.verify(task, draft);
        Files.writeString(file, "two");
        assertEquals("SKILL_APPROVAL_STALE", assertThrows(ApiException.class, () -> service.verify(task, draft)).code());
        input("PROJECT", "../other.txt");
        assertThrows(ApiException.class, () -> prepare(task));
        assertFalse(Files.exists(data.resolve("skills/executions")));
    }

    @Test
    void requiresRecordedReferencesAndRejectsSecretArgsOrHiddenActions() {
        input("REFERENCE", REFERENCE);
        var approved = prepare(task());
        service.verify(task(), approved);
        var changed = new LinkedHashMap<>(approved);
        changed.put("network", true);
        assertThrows(ApiException.class, () -> service.verify(task(), changed));
        when(runner.runtime(SCRIPT)).thenReturn(new SkillScriptRunner.Runtime("PYTHON", temp.resolve("py.exe"), "2".repeat(64)));
        assertThrows(ApiException.class, () -> service.verify(task(), approved));
        jdbc.update("UPDATE task_skill_usage SET references_json='[]' WHERE task_id='t'");
        assertThrows(ApiException.class, () -> prepare(task()));
        action.putArray("inputs");
        action.putArray("args").add("--token").add("dummy");
        assertThrows(ApiException.class, () -> prepare(task()));
        action.putArray("args").add("-Command").add("not executable");
        assertThrows(ApiException.class, () -> prepare(task()));
        action.putArray("args");
        action.putArray("outputs").add("报告.txt").add("报告.TXT");
        assertThrows(ApiException.class, () -> prepare(task()));
        action.putArray("outputs").add("../outside");
        assertThrows(ApiException.class, () -> prepare(task()));
        action.putArray("outputs");
        action.put("network", true);
        assertThrows(ApiException.class, () -> prepare(task()));
    }

    @Test
    void confirmedMaterialIsBoundToTargetAndDigest() {
        String hash = ArtifactService.digest("confirmed".getBytes(UTF_8));
        jdbc.update("""
            INSERT INTO task_handoff(id,source_task_id,target_task_id,content,sha256,delivery_type,created_at,confirmed_at)
            VALUES('h','source','t','confirmed',?,'TEXT',1,2)
            """, hash);
        input("HANDOFF", "");
        assertThrows(ApiException.class, () -> prepare(task()));
        assertThrows(ApiException.class, () -> prepare(task(null, "HANDOFF", "unknown")));
        Task target = task(null, "HANDOFF", "h");
        var payload = prepare(target);
        assertEquals(hash, JSON.valueToTree(payload).at("/inputs/0/sha256").asText());
        jdbc.update("UPDATE task_handoff SET content='changed' WHERE id='h'");
        assertThrows(ApiException.class, () -> service.verify(target, payload));
        jdbc.update("""
            INSERT INTO task_continuation(id,source_task_id,target_task_id,content,sha256,created_at,confirmed_at)
            VALUES('k','source','t','confirmed',?,1,2)
            """, hash);
        input("CONTINUATION", "");
        var next = task(null, "USER", "k");
        service.verify(next, prepare(next));
        input("CONTINUATION", "source");
        assertThrows(ApiException.class, () -> prepare(next));
    }

    @Test
    void verifiesEveryDownloadAndLimitsSubsequentUseToSameTask() throws Exception {
        String id = register();
        Path base = Files.createDirectories(data.resolve("skills/executions/writer").resolve(id));
        Path out = Files.createDirectory(base.resolve("outputs"));
        Path file = Files.writeString(out.resolve("weekly.md"), "result");
        jdbc.update("UPDATE skill_execution SET directory_key=?,status='RUNNING' WHERE id=?", SkillFiles.directoryKey(base), id);
        var outputs = SkillExecutions.collect(base, List.of("weekly.md"));
        String fileId = outputs.getFirst().id();
        var result = new SkillExecutions.Outcome("COMPLETED", null, 0, "ok", outputs, false);
        service.finish("ap", result);
        assertThrows(ApiException.class, () -> service.finish("ap", result));
        assertTrue(service.get(AGENT, id).outputs().getFirst().verified());
        assertEquals("result", new String(service.download(AGENT, id, fileId).content(), UTF_8));
        assertThrows(ApiException.class, () -> service.download("designer", id, fileId));
        input("OUTPUT", fileId);
        var next = prepare(task());
        jdbc.update("UPDATE skill_execution SET task_id='source' WHERE id=?", id);
        assertThrows(ApiException.class, () -> service.verify(task(), next));
        jdbc.update("UPDATE skill_execution SET task_id='t' WHERE id=?", id);
        Files.writeString(file, "forged");
        assertFalse(service.get(AGENT, id).outputs().getFirst().verified());
        assertThrows(ApiException.class, () -> service.download(AGENT, id, fileId));
        assertThrows(ApiException.class, () -> service.verify(task(), next));
        Files.delete(file);
        assertThrows(ApiException.class, () -> service.download(AGENT, id, fileId));
    }

    @Test
    void rejectsUndeclaredMissingLinkedOrSensitiveOutput() throws Exception {
        Path out = Files.createDirectory(temp.resolve("outputs"));
        List<String> expected = List.of("weekly.md");
        assertThrows(ApiException.class, () -> SkillExecutions.collect(temp, expected));
        Path original = Files.writeString(temp.resolve("original.md"), "outside");
        Path target = Files.createLink(out.resolve("weekly.md"), original);
        assertThrows(ApiException.class, () -> SkillExecutions.collect(temp, expected));
        Files.delete(target);
        Files.writeString(target, "password=dummy");
        assertThrows(ApiException.class, () -> SkillExecutions.collect(temp, expected));
        Files.writeString(target, "ok");
        Files.writeString(out.resolve("other.txt"), "extra");
        assertThrows(ApiException.class, () -> SkillExecutions.collect(temp, expected));
        assertEquals("outside", Files.readString(original));
    }

    @Test
    void recoversQueuedCancellationWithoutReplayingAndChecksReviewHash() throws Exception {
        String id = register();
        assertEquals("demo", service.files(AGENT, "ap").name());
        assertThrows(ApiException.class, () -> service.files("designer", "ap"));
        jdbc.update("UPDATE approval_request SET sha256='changed' WHERE id='ap'");
        assertThrows(ApiException.class, () -> service.files(AGENT, "ap"));
        assertThrows(ApiException.class, () -> service.cancel("designer", id));
        assertEquals("CANCELLING", service.cancel(AGENT, id).status());
        service.recover();
        service.recover();
        assertEquals("PENDING_REVIEW", service.get(AGENT, id).status());
        assertThrows(ApiException.class, () -> service.cancel(AGENT, id));
        assertThrows(ApiException.class, () -> service.finish("ap", new SkillExecutions.Outcome("COMPLETED", null, 0, "late")));
        verify(runner, never()).execute(any(), any(), any(), any(), any(), any(), anyInt(), any(), any());
    }

    @Test
    void diagnosticNeverReturnsProbeOutputAndDistinguishesKnownFailures() {
        var denied = new WindowsSandbox.Exit(0xc0000022, false, false);
        assertTrue(SkillScriptRunner.failureReason("PYTHON", denied, new byte[0]).contains("访问被拒绝"));
        var exit = new WindowsSandbox.Exit(-1, false, false);
        String windows = SkillScriptRunner.failureReason("POWERSHELL", exit,
            "sample-marker SOFTWARE\\Microsoft\\PowerShell".getBytes(java.nio.charset.StandardCharsets.UTF_16LE));
        assertTrue(windows.contains("注册表"));
        assertFalse(windows.contains("sample-marker"));
        String shell = SkillScriptRunner.failureReason("SHELL", exit,
            "NtCreateDirectoryObject(sample-marker) 0xC0000022".getBytes(UTF_8));
        assertTrue(shell.contains("MSYS"));
        assertFalse(shell.contains("sample-marker"));
    }

    @Test
    void logRetentionLimitIsIndependentOfShortCommandSummary() {
        var capture = new MavenOutput(temp, line -> {});
        byte[] chunk = ("a".repeat(4095) + "\n").getBytes(UTF_8);
        for (int i = 0; i < 9; i++) {
            capture.append(chunk);
        }
        assertTrue(capture.truncated());
        assertFalse(capture.logTruncated());
        capture.append(("a".repeat(8200) + "\n").getBytes(UTF_8));
        assertTrue(capture.logTruncated());
    }

    @Test
    void logsAreRedactedAcrossChunksAndReadOnUtf8Boundaries() throws Exception {
        String id = register();
        Path base = Files.createDirectories(data.resolve("skills/executions/writer").resolve(id));
        var lines = new StringBuilder();
        var capture = new MavenOutput(base, lines::append);
        capture.append("好好\npass".getBytes(UTF_8));
        capture.append("word=private-marker\n".getBytes(UTF_8));
        capture.finish();
        Files.writeString(base.resolve("execution.log"), lines);
        jdbc.update("UPDATE skill_execution SET directory_key=? WHERE id=?", SkillFiles.directoryKey(base), id);
        assertThrows(ApiException.class, () -> service.logs("designer", id, 0, 4096));
        assertThrows(ApiException.class, () -> service.logs(AGENT, id, 1, 4096));
        var first = service.logs(AGENT, id, 0, 4);
        assertEquals("好", first.text());
        assertEquals(3, first.nextCursor());
        assertTrue(first.hasMore());
        var rest = service.logs(AGENT, id, first.nextCursor(), 4096);
        assertFalse(rest.text().contains("private-marker"));
        assertFalse(rest.hasMore());
    }
}
