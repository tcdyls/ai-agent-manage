package com.agent.manage.skill;

import com.agent.manage.approval.ApprovalService;
import com.agent.manage.auth.AuthService;
import com.agent.manage.codex.CodexEngine;
import com.agent.manage.common.ApiException;
import com.agent.manage.common.Events;
import com.agent.manage.config.PlatformProperties;
import com.agent.manage.model.ModelService;
import com.agent.manage.notification.NotificationService;
import com.agent.manage.task.TaskStore;
import com.agent.manage.task.TaskStore.Task;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 使用临时 SQLite 与真实托管版本。模型输出和审批服务受控，脚本不在此测试中执行。 */
class TaskSkillsTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final AuthService.Lease LEASE = new AuthService.Lease("test-only", 1);
    private final CodexEngine engine = mock(CodexEngine.class);
    private final SkillApprovals approvals = mock(SkillApprovals.class);
    private TaskSkills skills;
    private TaskStore tasks;
    private JdbcTemplate jdbc;
    private SkillPreviews previews;
    private TransactionTemplate tx;
    private HikariDataSource source;

    @BeforeEach
    void setup(@TempDir Path temp) {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:sqlite::memory:");
        config.addDataSourceProperty("foreign_keys", "on");
        config.setMaximumPoolSize(1);
        source = new HikariDataSource(config);
        new ResourceDatabasePopulator(new ClassPathResource("db/schema.sql")).execute(source);
        jdbc = new JdbcTemplate(source);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        var events = new Events();
        var catalog = new SkillService(jdbc, tx, new PlatformProperties(temp, Path.of("codex.exe"), ""), events);
        previews = new SkillPreviews(catalog);
        skills = new TaskSkills(jdbc, tx, catalog, engine, approvals, events);
        tasks = new TaskStore(jdbc, mock(ApprovalService.class), mock(NotificationService.class));
        jdbc.update("INSERT INTO conversation(id,agent_id,title,created_at) VALUES('c','writer','样例',1)");
    }

    @AfterEach
    void close() {
        source.close();
    }

    private List<?> files(String name, String body) {
        return List.of(Map.of("path", "SKILL.md", "text", "---\nname: " + name + "\ndescription: 仅用于周报\n---\n" + body),
            Map.of("path", "references/示例.md", "text", "REFERENCE-" + body),
            Map.of("path", "assets/raw.txt", "text", "ASSET-NEVER"),
            Map.of("path", "scripts/hello.py", "text", "print('SCRIPT-NEVER')"));
    }

    private String save(String owner, Map<String, ?> request) {
        var draft = previews.preview(owner, JSON.valueToTree(request));
        return (String) previews.get(owner, (String) draft.get("previewId"), true).get("skillId");
    }

    private String create(String owner, String name, String body) {
        return save(owner, Map.of("action", "CREATE", "files", files(name, body), "enabled", true));
    }

    private void edit(String id, int base, String body) {
        save("writer", Map.of("action", "EDIT", "skillId", id, "baseVersion", base,
            "expectedRevision", base, "files", files("周报", body)));
    }

    private Task task(String goal, SkillResolver.Selection selection) {
        return tx.execute(s -> {
            Task task = tasks.enqueueDerived("writer", "c", goal, "TEXT", null, "USER", null,
                new ModelService.Selection("alpha", "medium", "PLATFORM", "MODEL_DEFAULT"));
            skills.recordSubmission(task, selection);
            assertTrue(tasks.claim(task));
            tasks.bind(task, "thread");
            jdbc.update("INSERT OR IGNORE INTO skill_thread(conversation_id,thread_id) VALUES('c','thread')");
            return task;
        });
    }

    private JsonNode tool(String name, Map<String, ?> args) {
        return JSON.valueToTree(Map.of("namespace", "platform_skills", "tool", name, "arguments", args));
    }

    private JsonNode history(Task task) {
        return JSON.valueToTree(skills.history(task));
    }

    @Test
    void freezesAfterQueueUpdatesThenKeepsVersionAcrossContinuationAndDeletion() throws Exception {
        String id = create("writer", "周报", "BODY-1");
        String foreign = create("designer", "周报", "OTHER-ROLE");
        var selection = new SkillResolver.Selection("EXPLICIT", List.of(id),
            List.of(new SkillResolver.Expected(id, "周报", 1)));
        Task task = task("$周报 汇总", selection);
        edit(id, 1, "BODY-2");
        SkillTurn first = skills.prepare(task, LEASE, task.goal(), null);
        assertTrue(first.context().contains("BODY-2"));
        assertFalse(first.context().contains("REFERENCE-"));
        assertFalse(first.context().contains("SCRIPT-NEVER"));
        assertFalse(first.context().contains("OTHER-ROLE"));
        assertTrue(history(task).path("items").isEmpty());
        first.started();
        first.started();
        edit(id, 2, "BODY-3");
        String path = "references/示例.md";
        for (String invalid : List.of("../SKILL.md", "references/../SKILL.md", "scripts/hello.py",
            "assets/raw.txt", "C:/other.txt", "references\\示例.md")) {
            assertThrows(ApiException.class, () -> first.call(tool("read_reference", Map.of("skillId", id, "path", invalid))));
        }
        assertThrows(ApiException.class, () -> first.call(tool("read_reference", Map.of("skillId", foreign, "path", path))));
        assertThrows(ApiException.class, () -> first.call(tool("read_reference",
            Map.of("skillId", id, "path", path, "start", "REFERENCE-BODY-2".length()))));
        assertTrue(first.call(tool("read_reference", Map.of("skillId", id, "path", path))).contains("REFERENCE-BODY-2"));
        assertTrue(history(task).at("/items/0/references").isEmpty());
        first.delivered();
        JsonNode item = history(task).at("/items/0");
        assertEquals("BOTH", item.path("trigger").asText());
        assertEquals(1, item.path("submittedVersion").asInt());
        assertEquals(2, item.path("version").asInt());
        assertEquals(path, item.at("/references/0").asText());
        skills.requireContinuable("writer", task.id());
        SkillTurn second = skills.prepare(task, LEASE, "$别的技能", null);
        assertTrue(second.context().contains("BODY-2"));
        assertFalse(second.context().contains("BODY-3"));
        second.started();
        verifyNoInteractions(engine);
        assertEquals(2, history(task).path("items").size());
        assertEquals(2, history(task).at("/items/1/round").asInt());
        jdbc.update("DELETE FROM skill WHERE id=?", id);
        assertFalse(history(task).at("/items/0/sourceAvailable").asBoolean(true));
        assertEquals("周报", history(task).at("/items/0/name").asText());
        assertEquals("SKILL_SNAPSHOT_MISSING", assertThrows(ApiException.class,
            () -> skills.requireContinuable("writer", task.id())).code());
    }

    @Test
    void checksShadowingBeforeStartAndDoesNotSwitchIds() {
        String publicId = create(null, "周报", "PUBLIC");
        Task task = task("$周报", null);
        create("writer", "周报", "PRIVATE");
        var error = assertThrows(ApiException.class, () -> skills.prepare(task, LEASE, task.goal(), null));
        assertEquals("SKILL_SELECTION_CHANGED", error.code());
        skills.failed(task, error.code());
        var item = history(task).at("/items/0");
        assertEquals(publicId, item.path("skillId").asText());
        assertEquals("FAILED", item.path("status").asText());
        verifyNoInteractions(engine);
    }

    @Test
    void matcherSeesOnlyGoalsAndPermittedMetadataAndDoesNotCountCandidates() {
        String id = create("writer", "周报", "MATCHED");
        create("writer", "候选项", "NOT-SELECTED");
        create("designer", "专属隔离", "OTHER-ROLE");
        Task task = task("请总结本周工作", null);
        when(engine.match(eq("writer"), anyString(), anyLong(), eq("alpha"), eq("medium"), anyString()))
            .thenAnswer(call -> {
                String input = call.getArgument(5);
                assertTrue(input.contains("请总结本周工作"));
                assertTrue(input.contains("仅用于周报"));
                assertFalse(input.contains("专属隔离"));
                assertFalse(input.contains("MATCHED"));
                assertFalse(input.contains("NOT-SELECTED"));
                assertTrue(history(task).path("items").isEmpty());
                return "{\"skillIds\":[\"" + id + "\"]}";
            });
        SkillTurn turn = skills.prepare(task, LEASE, task.goal(), null);
        assertTrue(turn.context().contains("MATCHED"));
        assertFalse(turn.context().contains("NOT-SELECTED"));
        turn.started();
        assertEquals("AUTO", history(task).at("/items/0/trigger").asText());
        assertEquals(1, history(task).path("items").size());
        assertNull(history(task).at("/items/0/submittedVersion").numberValue());
    }

    @Test
    void retainsOnlyRealSuccessesIfAnAutoMatchedVersionBecomesUnavailable() {
        String available = create("writer", "周报", "AVAILABLE");
        String lost = create("writer", "历史", "GONE");
        Task task = task("总结", null);
        when(engine.match(anyString(), anyString(), anyLong(), anyString(), anyString(), anyString())).thenAnswer(call -> {
            jdbc.update("DELETE FROM skill_version WHERE skill_id=? AND version=1", lost);
            return JSON.writeValueAsString(Map.of("skillIds", List.of(available, lost)));
        });
        var turn = skills.prepare(task, LEASE, task.goal(), null);
        assertTrue(turn.context().contains("AVAILABLE"));
        assertFalse(turn.context().contains("GONE"));
        turn.started();
        JsonNode actual = history(task);
        assertEquals("FAILED", actual.path("state").asText());
        assertEquals("LOADED", actual.at("/items/0/status").asText());
        assertEquals("FAILED", actual.at("/items/1/status").asText());
        assertEquals("SKILL_SNAPSHOT_MISSING", actual.at("/items/1/errorCode").asText());
        assertThrows(ApiException.class, () -> skills.requireContinuable("writer", task.id()));
    }

    @Test
    void missingSkillContextIsNotLegacyWhenScriptWasApproved() {
        Task legacy = tasks.enqueue("writer", "c", "旧任务", "TEXT", null);
        skills.requireContinuable("writer", legacy.id());
        assertThrows(ApiException.class, () -> skills.requireContinuable("designer", legacy.id()));
        jdbc.update("""
            INSERT INTO approval_request(id,task_id,version,status,delivery_type,file_name,content,size_bytes,sha256,created_at)
            VALUES('approval',?,1,'APPROVED','SKILL_SCRIPT','sample','{}',2,'fixture',1)
            """, legacy.id());
        jdbc.update("""
            INSERT INTO task_step(task_id,step_no,approval_id,kind,status,created_at)
            VALUES(?,1,'approval','SKILL_SCRIPT','COMPLETED',1)
            """, legacy.id());
        assertEquals("SKILL_SNAPSHOT_MISSING", assertThrows(ApiException.class,
            () -> skills.requireContinuable("writer", legacy.id())).code());
    }

    @Test
    void noMatchAllowsCreationButNeverScriptAndOffCannotInvokeAnySkill() throws Exception {
        create("writer", "周报", "SAMPLE");
        when(engine.match(anyString(), anyString(), anyLong(), anyString(), anyString(), anyString()))
            .thenReturn("{\"skillIds\":[]}");
        Task task = task("保存我的方法", null);
        var turn = skills.prepare(task, LEASE, task.goal(), null);
        turn.started();
        assertEquals("NO_MATCH", history(task).path("state").asText());
        assertThrows(ApiException.class, () -> turn.call(tool("propose_script", Map.of())));
        when(approvals.propose(eq(task), eq("SKILL_CHANGE"), any())).thenReturn(Map.of("kind", "SKILL_CHANGE"));
        turn.call(tool("propose_change", Map.of("action", "CREATE")));
        assertEquals("SKILL_CHANGE", turn.proposal().get("kind"));
        assertEquals("OPERATION_LIMIT", assertThrows(ApiException.class,
            () -> turn.call(tool("propose_change", Map.of("action", "CREATE")))).code());
        Task off = task("$不应解析", new SkillResolver.Selection("OFF", null, null));
        assertNull(skills.prepare(off, LEASE, off.goal(), null));
        assertEquals("OFF", history(off).path("state").asText());
        verify(engine, times(1)).match(anyString(), anyString(), anyLong(), anyString(), anyString(), anyString());
    }

    @Test
    void invalidMatcherCannotLoadOtherRolesOrLeavePinnedCandidates() {
        create("writer", "周报", "SAMPLE");
        Task task = task("工作总结", null);
        when(engine.match(anyString(), anyString(), anyLong(), anyString(), anyString(), anyString()))
            .thenReturn("{\"skillIds\":[\"another-role\"]}");
        var error = assertThrows(ApiException.class, () -> skills.prepare(task, LEASE, task.goal(), null));
        skills.failed(task, error.code());
        assertTrue(history(task).path("items").isEmpty());
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM task_skill_snapshot WHERE task_id=?", Integer.class, task.id()));
    }

    @Test
    void permitsBodyOnlyInLegacyThreadAndDoesNotInventTools() {
        String id = save("writer", Map.of("action", "CREATE", "enabled", true,
            "files", List.of(files("正文技能", "DIRECT").getFirst())));
        Task task = task("$正文技能", null);
        jdbc.update("DELETE FROM skill_thread WHERE conversation_id='c'");
        SkillTurn turn = skills.prepare(task, LEASE, task.goal(), null);
        turn.started();
        assertTrue(turn.context().contains("DIRECT"));
        assertTrue(turn.context().contains("新会话"));
        assertEquals("LOADED", history(task).path("state").asText());
        assertEquals(id, history(task).at("/items/0/skillId").asText());
        assertThrows(ApiException.class, () -> turn.call(tool("propose_change", Map.of("action", "CREATE"))));
        verifyNoInteractions(approvals);
    }

    @Test
    void supportsLegacyRecordsWithoutBackfillingAndRejectsUnsupportedThreads() {
        Task legacy = tasks.enqueue("writer", "c", "旧任务", "TEXT", null);
        assertEquals("UNRECORDED", history(legacy).path("state").asText());
        assertNull(skills.prepare(legacy, LEASE, legacy.goal(), null));
        create("writer", "周报", "SAMPLE");
        Task task = task("$周报", null);
        jdbc.update("DELETE FROM skill_thread WHERE conversation_id='c'");
        assertEquals("SKILL_UNAVAILABLE", assertThrows(ApiException.class,
            () -> skills.prepare(task, LEASE, task.goal(), null)).code());
        skills.recover();
        assertEquals("SERVICE_RESTART", history(task).at("/items/0/errorCode").asText());
        assertEquals("UNRECORDED", history(legacy).path("state").asText());
    }
}
