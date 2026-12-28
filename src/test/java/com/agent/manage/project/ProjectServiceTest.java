package com.agent.manage.project;

import com.agent.manage.common.ApiException;
import com.agent.manage.config.PlatformProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 仅使用隔离的临时目录和全新数据库，不访问实际项目。 */
class ProjectServiceTest {
    @TempDir
    Path temp;
    private ProjectService projects;
    private JdbcTemplate jdbc;
    private Path root;
    private String id;

    @BeforeEach
    void prepare() throws IOException {
        Path data = Files.createDirectory(temp.resolve("platform"));
        var source = new DriverManagerDataSource("jdbc:sqlite:" + data.resolve("db") + "?foreign_keys=on");
        new ResourceDatabasePopulator(new ClassPathResource("db/schema.sql")).execute(source);
        jdbc = new JdbcTemplate(source);
        projects = new ProjectService(jdbc, new PlatformProperties(data, null, ""));
        root = Files.createDirectory(temp.resolve("仓库 A")).toRealPath();
        id = projects.create("项目A", root.toString()).id();
    }

    @Test
    void tracksDirectoryIdentityAndNeverDeletesSourceFiles() throws IOException {
        assertEquals("PROJECT_EXISTS", assertThrows(ApiException.class,
            () -> projects.create("同目录", root.toString())).code());
        assertThrows(ApiException.class, () -> projects.create("相对目录", "src"));
        assertThrows(ApiException.class, () -> projects.create("远程目录", "\\\\server\\share"));
        assertThrows(ApiException.class, () -> projects.create("不可用目录", temp.resolve("missing").toString()));
        assertThrows(ApiException.class, () -> projects.create("数据目录", temp.resolve("platform").toString()));
        assertThrows(ApiException.class, () -> projects.create("包含数据目录", temp.toString()));
        assertNull(projects.require(id).lastUsedAt());
        projects.touch(id);
        assertNotNull(projects.list().getFirst().lastUsedAt());
        assertEquals("新名称", projects.rename(id, "新名称").name());
        Files.writeString(root.resolve("readme.md"), "original");
        Path moved = Files.move(root, temp.resolve("moved"));
        Files.createDirectory(root);
        assertFalse(projects.get(id).available());
        assertEquals("PROJECT_UNAVAILABLE", assertThrows(ApiException.class, () -> projects.require(id)).code());
        assertThrows(ApiException.class, () -> projects.preview(id, "new.txt", "新建"));
        projects.remove(id);
        assertTrue(projects.list().isEmpty());
        assertEquals("original", Files.readString(moved.resolve("readme.md")));
        assertNotEquals(id, projects.create("重新添加", moved.toString()).id());
        assertEquals(404, assertThrows(ApiException.class, () -> projects.require(id)).status());
    }

    @Test
    void rejectsDetachDuringApprovalsAndSaving() {
        jdbc.update("""
            INSERT INTO conversation(id,agent_id,title,created_at,project_id)
            VALUES('c','writer','测试',1,?)
            """, id);
        jdbc.update("""
            INSERT INTO task(id,agent_id,conversation_id,goal,status,created_at)
            VALUES('task1','writer','c','任务','QUEUED',1)
            """);
        for (String status : List.of("QUEUED", "RUNNING", "WAITING_APPROVAL", "SAVING", "PENDING_REVIEW")) {
            jdbc.update("UPDATE task SET status=? WHERE id='task1'", status);
            assertEquals("ACTIVE_TASKS", assertThrows(ApiException.class, () -> projects.remove(id)).code());
        }
        jdbc.update("UPDATE task SET status='COMPLETED' WHERE id='task1'");
        projects.remove(id);
        assertEquals(id, jdbc.queryForObject("SELECT project_id FROM conversation WHERE id='c'", String.class));
    }

    @Test
    void browsesAndSearchesWithoutDisclosingSensitiveOrExternalPaths() throws IOException {
        Path src = Files.createDirectory(root.resolve("src"));
        Files.writeString(src.resolve("Example.java"), "class Example {}\r\n");
        Files.writeString(root.resolve(".env.dev"), "fixture");
        Files.writeString(root.resolve("api_key.txt"), "fixture");
        Files.writeString(Files.createDirectory(root.resolve(".git")).resolve("index"), "fixture");
        var listing = (ProjectFiles.Listing) projects.listFiles(id, ".");
        assertEquals(List.of(new ProjectFiles.Entry("src", true, 0)), listing.items());
        var search = (ProjectFiles.Listing) projects.search(id, "examPLE");
        assertFalse(search.truncated());
        assertEquals("src/Example.java", search.items().getFirst().path());
        assertEquals("class Example {}\r\n", projects.read(id, "src\\Example.java"));
        for (String path : List.of("../file", "..\\src\\file", "src/../x", "/root/x", "C:\\x", "\\\\share",
            "src/con.txt", "a.txt:ads", "src/.", "src/secret.txt", "src/PROGRA~1", ".git/index", ".env.dev",
            "api_key.txt", ".ssh/id_rsa", "src/x.pfx", "a./x", "src/./x", "src/x ")) {
            assertEquals("PROJECT_PATH_DENIED",
                assertThrows(ApiException.class, () -> projects.read(id, path), path).code());
            assertThrows(ApiException.class, () -> projects.preview(id, path, "x"), path);
        }
    }

    @Test
    void rejectsHardLinksOversizeBinaryAndSecrets() throws IOException {
        Path original = Files.writeString(temp.resolve("outside"), "outside");
        Files.createLink(root.resolve("link.txt"), original);
        assertThrows(ApiException.class, () -> projects.read(id, "link.txt"));
        assertThrows(ApiException.class, () -> projects.preview(id, "link.txt", "replacement"));
        Files.write(root.resolve("bad.txt"), new byte[]{(byte) 0xC0, 0});
        Files.writeString(root.resolve("application.yaml"), "password: mock-value");
        Files.writeString(root.resolve("huge.txt"), "a".repeat(131073));
        for (String path : List.of("bad.txt", "application.yaml", "huge.txt")) {
            assertThrows(ApiException.class, () -> projects.read(id, path));
            assertThrows(ApiException.class, () -> projects.preview(id, path, "new"));
        }
        assertThrows(ApiException.class, () -> projects.preview(id, "ok.txt", "x\u0000y"));
        assertThrows(ApiException.class, () -> projects.preview(id, "ok.txt", "汉".repeat(50000)));
        assertEquals("outside", Files.readString(original));
    }

    /** 审批通过后的执行必须精确匹配旧字节，重复提交不能覆盖此后产生的用户改动。 */
    @Test
    void appliesOnlyTheApprovedSnapshotAndPreservesLineEndings() throws IOException {
        Path file = Files.writeString(root.resolve("file.txt"), "a\r\nold\r\nz");
        String after = "a\r\n新行\r\nz";
        var change = projects.preview(id, "file.txt", after);
        assertEquals(Files.readString(file), change.before());
        assertEquals(64, change.sha256().length());
        assertTrue(change.diff().contains("-old\r\n+新行\r\n"));
        Files.writeString(file, "外部修改");
        assertEquals("PROJECT_FILE_CHANGED",
            assertThrows(ApiException.class, () -> projects.apply(id, change)).code());
        assertEquals("外部修改", Files.readString(file));
        projects.apply(id, projects.preview(id, "file.txt", after));
        assertEquals(after, Files.readString(file));
        assertThrows(ApiException.class, () -> projects.preview(id, "file.txt", after));
        assertThrows(ApiException.class, () -> projects.apply(id, change));
    }

    @Test
    void createsOnlyNewFilesAndRequiresAnExistingParent() throws IOException {
        assertThrows(ApiException.class, () -> projects.preview(id, "missing/new.txt", "x"));
        assertFalse(Files.exists(root.resolve("missing")));
        Path file = root.resolve("new.txt");
        var change = projects.preview(id, "new.txt", "first");
        assertNull(change.before());
        assertNull(change.sha256());
        assertFalse(Files.exists(file));
        projects.apply(id, change);
        assertEquals("first", Files.readString(file));
        Files.writeString(file, "locally changed");
        assertEquals("PROJECT_FILE_CHANGED", assertThrows(ApiException.class, () -> projects.apply(id, change)).code());
        assertEquals("locally changed", Files.readString(file));
    }
}
