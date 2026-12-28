package com.agent.manage.project;

import com.agent.manage.artifact.ArtifactService;
import com.agent.manage.common.ApiException;
import com.agent.manage.config.PlatformProperties;
import com.agent.manage.project.ProjectService.Edit;
import com.agent.manage.task.TaskStore.Task;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 仅操作隔离测试项目。审批前的目录与内容、审批后的结果和中断恢复分别核对。 */
class ProjectChangesTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir
    Path temp;
    private JdbcTemplate jdbc;
    private Path root;
    private ProjectService projects;
    private ProjectChanges changes;
    private String projectId;

    @BeforeEach
    void prepare() throws IOException {
        Path data = Files.createDirectory(temp.resolve("platform"));
        var source = new DriverManagerDataSource("jdbc:sqlite:" + data.resolve("db") + "?foreign_keys=on");
        new ResourceDatabasePopulator(new ClassPathResource("db/schema.sql")).execute(source);
        jdbc = new JdbcTemplate(source);
        var transactions = new TransactionTemplate(new DataSourceTransactionManager(source));
        projects = spy(new ProjectService(jdbc, new PlatformProperties(data, null, "")));
        changes = new ProjectChanges(jdbc, projects, transactions);
        root = Files.createDirectory(temp.resolve("demo")).toRealPath();
        projectId = projects.create("示例项目", root.toString()).id();
        jdbc.update("INSERT INTO conversation(id,agent_id,title,project_id,created_at) VALUES('c','writer','项目',?,1)", projectId);
        jdbc.update("""
            INSERT INTO task(id,agent_id,conversation_id,status,goal,created_at,project_id)
            VALUES('t','writer','c','SAVING','测试',2,?)
            """, projectId);
    }

    private ProjectOperation batch(Edit... edits) {
        return new ProjectOperation(projectId, "PROJECT_FILE_BATCH", "调整示例", "修改文本", "逐项核对",
            null, null, projects.previewChanges(projectId, List.of(edits)));
    }

    private Edit create(String path) {
        return new Edit(path, "CREATE", "", "正文\n");
    }

    private void approved(ProjectOperation op, boolean legacy) throws IOException {
        var tree = JSON.valueToTree(op);
        if (legacy) {
            ((com.fasterxml.jackson.databind.node.ObjectNode) tree).remove(List.of("changes", "fileCount"));
            ((com.fasterxml.jackson.databind.node.ObjectNode) tree.get("change"))
                .remove(List.of("newDirectories", "addedLines", "removedLines"));
        }
        String body = JSON.writeValueAsString(tree);
        byte[] data = body.getBytes(StandardCharsets.UTF_8);
        jdbc.update("""
            INSERT INTO approval_request(id,task_id,version,status,delivery_type,file_name,content,size_bytes,sha256,created_at)
            VALUES('a','t',1,'APPROVED',?,'文件',?,?,?,3)
            """, op.action(), body, data.length, ArtifactService.digest(data));
        if (!legacy) {
            changes.register("a", op);
        }
    }

    private List<String> states() {
        return changes.list("t").stream().map(ProjectChanges.Item::status).toList();
    }

    @Test
    void searchesLiteralLinesAndAppliesTheSameFilePolicyOutsideTheDisplayedRange() throws Exception {
        Files.writeString(root.resolve("src.txt"), "before\r\nline [abc]\r\nafter\r\n" + "data\n".repeat(30000));
        Files.writeString(root.resolve("private.yml"), "line [abc]\npassword: mock-value\n");
        Files.writeString(root.resolve(".env"), "line [abc]");
        var found = (ProjectFiles.Matches) projects.searchContent(projectId, "[abc]");
        assertEquals(List.of(new ProjectFiles.Match("src.txt", 2, "before", "line [abc]", "after")), found.items());
        var range = (ProjectFiles.Lines) projects.readLines(projectId, "src.txt", 2, 3);
        assertEquals(30003, range.totalLines());
        assertEquals(List.of("line [abc]", "after"), range.lines());
        assertThrows(ApiException.class, () -> projects.readLines(projectId, "src.txt", 1, 201));
        assertThrows(ApiException.class, () -> projects.readLines(projectId, "private.yml", 1, 1));
        assertThrows(ApiException.class, () -> projects.readLines(projectId, "../outside", 1, 1));
        var limited = (ProjectFiles.Matches) projects.searchContent(projectId, "data");
        assertEquals(50, limited.items().size());
        assertTrue(limited.truncated());
    }

    @Test
    void createsSharedNestedDirectoriesAndReplacesOnlyTheUniqueFragment() throws Exception {
        var source = Files.writeString(root.resolve("readme.md"), "header\r\nold\r\ntail");
        var op = batch(create("new/examples/a.txt"), create("new/examples/b.txt"),
            new Edit("readme.md", "REPLACE", "old", "new"));
        assertEquals(3, JSON.valueToTree(op).path("fileCount").asInt());
        assertEquals(List.of("new", "new/examples"), op.changes().getFirst().newDirectories());
        assertEquals(1, op.changes().getLast().addedLines());
        assertEquals(1, op.changes().getLast().removedLines());
        assertTrue(op.changes().getLast().diff().contains("-old\r\n+new\r\n"));
        approved(op, false);
        assertFalse(Files.exists(root.resolve("new")));
        assertEquals(List.of("PENDING", "PENDING", "PENDING"), states());
        changes.apply("a", op);
        assertEquals("header\r\nnew\r\ntail", Files.readString(source));
        assertEquals("正文\n", Files.readString(root.resolve("new/examples/a.txt")));
        assertEquals("正文\n", Files.readString(root.resolve("new/examples/b.txt")));
        assertEquals(List.of("APPLIED", "APPLIED", "APPLIED"), states());
        assertThrows(ApiException.class, () -> changes.apply("a", op));
    }

    @Test
    void validatesOverlappingMatchesDuplicatePathsAndAncestorConflicts() throws Exception {
        Files.writeString(root.resolve("readme.md"), "aaa");
        assertEquals("PROJECT_REPLACE_AMBIGUOUS", assertThrows(ApiException.class,
            () -> batch(new Edit("readme.md", "REPLACE", "aa", "new"))).code());
        assertThrows(ApiException.class, () -> batch(create("../outside")));
        assertThrows(ApiException.class, () -> batch(create("missing/.env")));
        assertThrows(ApiException.class, () -> batch(create("name"), create("Name")));
        assertThrows(ApiException.class, () -> batch(create("src"), create("src/example.txt")));
        assertThrows(ApiException.class, () -> batch(new Edit("foo", "DELETE", "", "x")));
        assertThrows(ApiException.class, () -> batch(new Edit("foo", "UPDATE", "", "x")));
        assertThrows(ApiException.class, () -> batch(create("readme.md")));
        assertFalse(Files.exists(root.resolve("src")));
    }

    @Test
    void limitsFileCountAndCombinedUtf8Size() {
        List<Edit> edits = IntStream.range(0, 21).mapToObj(n -> create(n + ".txt")).toList();
        assertEquals(20, projects.previewChanges(projectId, edits.subList(0, 20)).size());
        assertThrows(ApiException.class, () -> projects.previewChanges(projectId, edits));
        String value = "汉".repeat(40000);
        List<Edit> large = IntStream.range(0, 9).mapToObj(n -> new Edit(n + ".txt", "CREATE", "", value)).toList();
        assertEquals("CHANGE_SET_TOO_LARGE", assertThrows(ApiException.class,
            () -> projects.previewChanges(projectId, large)).code());
    }

    @Test
    void lateConflictBlocksEvenTheFirstNewDirectory() throws Exception {
        Path source = Files.writeString(root.resolve("old.txt"), "before");
        var op = batch(create("new/a.txt"), new Edit("old.txt", "UPDATE", "", "approved"));
        approved(op, false);
        Files.writeString(source, "other");
        assertEquals("PROJECT_FILE_CHANGED", assertThrows(ApiException.class, () -> changes.apply("a", op)).code());
        assertEquals(List.of("SKIPPED", "FAILED"), states());
        assertFalse(Files.exists(root.resolve("new")));
        assertEquals("other", Files.readString(source));
    }

    @Test
    void changedApprovalOrCreatedParentPreventsWriting() throws Exception {
        var op = batch(create("new/a.txt"));
        approved(op, false);
        var wrongScope = batch(create("other/b.txt"));
        assertThrows(ApiException.class, () -> changes.apply("a", wrongScope));
        jdbc.update("UPDATE approval_request SET status='PENDING' WHERE id='a'");
        assertThrows(ApiException.class, () -> changes.apply("a", op));
        jdbc.update("UPDATE approval_request SET status='APPROVED' WHERE id='a'");
        Files.createDirectory(root.resolve("new"));
        assertThrows(ApiException.class, () -> changes.apply("a", op));
        assertFalse(Files.exists(root.resolve("new/a.txt")));
    }

    @Test
    void partialSuccessPreservesCompletedFilesAndSkipsUnstartedOnes() throws Exception {
        var op = batch(create("a.txt"), create("b.txt"), create("c.txt"));
        approved(op, false);
        doThrow(new ApiException(409, "PROJECT_FILE_CHANGED", "模拟写入时发生冲突"))
            .when(projects).applyBatchItem(eq(projectId), eq(op.changes().get(1)), any());
        assertEquals("CHANGE_SET_UNCERTAIN", assertThrows(ApiException.class, () -> changes.apply("a", op)).code());
        assertEquals(List.of("APPLIED", "FAILED", "SKIPPED"), states());
        assertTrue(Files.exists(root.resolve("a.txt")));
        assertFalse(Files.exists(root.resolve("c.txt")));
        assertThrows(ApiException.class, () -> changes.apply("a", op));
    }

    @Test
    void restartLeavesAppliedFilesAndMarksOnlyInterruptedWritesForReview() throws Exception {
        var op = batch(create("a.txt"), create("b.txt"), create("c.txt"));
        approved(op, false);
        jdbc.update("UPDATE project_change SET status='APPLIED' WHERE position=1");
        jdbc.update("UPDATE project_change SET status='WRITING' WHERE position=2");
        changes.recover("a");
        changes.recover("a");
        assertEquals(List.of("APPLIED", "PENDING_REVIEW", "SKIPPED"), states());
        assertFalse(Files.exists(root.resolve("b.txt")));
    }

    @Test
    void readsAnApprovedP5SingleFileWithoutAnExistingChangeSet() throws Exception {
        var change = projects.preview(projectId, "legacy.txt", "text");
        var op = new ProjectOperation(projectId, "PROJECT_FILE", "原因", "影响", "验证", change, null);
        approved(op, true);
        changes.apply("a", op);
        assertEquals("text", Files.readString(root.resolve("legacy.txt")));
        assertEquals(List.of("APPLIED"), states());
    }

    @Test
    void toolsRemainBoundToTheSelectedProjectAndAllowOnlyOneProposal() throws Exception {
        Task task = mock(Task.class);
        when(task.projectId()).thenReturn(projectId);
        when(task.deliveryType()).thenReturn("TEXT");
        var turn = new ProjectTurn(task, projects, mock(ProjectCommands.class));
        Map<String, Object> request = Map.of("namespace", "project", "tool", "propose_changes", "arguments",
            Map.of("changes", List.of(create("folder/example.txt")), "reason", "原因", "impact", "影响",
                "verification", "验证", "projectId", "other"));
        turn.call(JSON.valueToTree(request));
        assertEquals(projectId, turn.operation().projectId());
        assertEquals("PROJECT_FILE_BATCH", turn.operation().action());
        assertEquals("OPERATION_LIMIT", assertThrows(ApiException.class,
            () -> turn.call(JSON.valueToTree(request))).code());
        assertFalse(Files.exists(root.resolve("folder")));
    }
}
