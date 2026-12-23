package com.agent.manage.artifact;

import com.agent.manage.common.ApiErrors;
import com.agent.manage.common.ApiException;
import com.agent.manage.config.PlatformProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 文件、数据库、模拟下载均只使用 JUnit 临时目录。 */
class ArtifactServiceTest {
    private static final String FILE = "第一章.md";
    private static final String TEXT = "# 山海\r\nUTF-8 正文\n";
    private static final byte[] BYTES = TEXT.getBytes(StandardCharsets.UTF_8);
    private static final String SHA256 = ArtifactService.digest(BYTES);

    @TempDir
    Path directory;
    private JdbcTemplate jdbc;
    private ArtifactService service;

    @BeforeEach
    void setup() {
        var source = new DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("artifacts.db") + "?foreign_keys=on");
        jdbc = new JdbcTemplate(source);
        service = new ArtifactService(jdbc, new PlatformProperties(directory, Path.of("codex.exe"), ""));
    }

    /** 用户只指定显示文件名，不能传目录、驱动器路径、设备名或 NTFS 备用数据流。 */
    @Test
    void validatesDisplayNameAndRejectsPaths() {
        assertEquals(FILE, ArtifactService.validate("MARKDOWN_FILE", FILE));
        assertEquals("访谈.01.TXT", ArtifactService.validate("TEXT_FILE", "访谈.01.TXT"));
        assertEquals("agents/writer/artifacts/t1/" + FILE, ArtifactService.relativePath("writer", "t1", FILE));
        for (String name : List.of("", ".md", " .md", "a.md ", "a.md.", "../a.md", "..\\x.md",
            "C:\\other.md", "\\\\host\\x.md", "x:file.md", "x\r\n.md", "x.txt", "a".repeat(118) + ".md",
            "PRN.md", "con .md", "Lpt1.data.md", "com¹.md", "x?.md")) {
            assertEquals("INVALID_FILE_NAME", assertThrows(ApiException.class,
                () -> ArtifactService.validate("MARKDOWN_FILE", name)).code());
        }
        assertThrows(ApiException.class, () -> ArtifactService.validate("TEXT_FILE", null));
        assertThrows(ApiException.class, () -> ArtifactService.validate("TEXT", FILE));
        assertThrows(ApiException.class, () -> service.save("../designer", "t1", FILE, BYTES));
        assertThrows(ApiException.class, () -> service.save("writer", "../../../designer", FILE, BYTES));
        assertThrows(ApiException.class, () -> service.save("writer", "t1", "../x.md", BYTES));
        assertFalse(Files.exists(directory.resolve("agents")));
    }

    @Test
    void onlyCreatesNewFilesAndNeverReplaysDuringRecovery() throws IOException {
        Path file = directory.resolve("agents/writer/artifacts/t1").resolve(FILE);
        assertFalse(service.matches("writer", "t1", FILE, BYTES.length, SHA256));
        assertFalse(Files.exists(file.getParent()));
        service.save("writer", "t1", FILE, BYTES);
        assertTrue(service.matches("writer", "t1", FILE, BYTES.length, SHA256));
        assertFalse(service.matches("designer", "t1", FILE, BYTES.length, SHA256));
        assertEquals("FILE_EXISTS", assertThrows(ApiException.class,
            () -> service.save("writer", "t1", FILE, new byte[]{1})).code());
        assertArrayEquals(BYTES, Files.readAllBytes(file));
        Files.writeString(file, TEXT.replace("山", "天"));
        assertEquals(BYTES.length, Files.size(file));
        assertFalse(service.matches("writer", "t1", FILE, BYTES.length, SHA256));
        assertEquals(TEXT.replace("山", "天"), Files.readString(file));
    }

    /** 即使目录被替换成其他实体，也不能沿不安全的父路径继续创建子目录。 */
    @Test
    void refusesNonDirectoryParent() throws IOException {
        Path parent = Files.createDirectories(directory.resolve("agents/writer"));
        Path blocker = Files.writeString(parent.resolve("artifacts"), "keep");
        assertEquals("UNSAFE_PATH", assertThrows(ApiException.class, () -> service.save("writer", "t1", FILE, BYTES)).code());
        assertEquals("keep", Files.readString(blocker));
    }

    /** 复用真实库约束，验证无产物、归档、停用、角色不匹配和逻辑删除各自的查询语义。 */
    @Test
    void downloadsOnlyVerifiedBytesForTheOwningRole() throws Exception {
        new ResourceDatabasePopulator(new ClassPathResource("db/schema.sql")).execute(jdbc.getDataSource());
        jdbc.update("INSERT INTO conversation(id,agent_id,title,created_at,archived_at) VALUES('c','writer','书',1,2)");
        jdbc.update("""
            INSERT INTO task(id,agent_id,conversation_id,status,goal,created_at,delivery_type,file_name)
            VALUES('t1','writer','c','COMPLETED','保存',1,'MARKDOWN_FILE',?)
            """, FILE);
        assertTrue(service.list("writer", "t1").isEmpty());
        assertEquals(404, assertThrows(ApiException.class, () -> service.list("designer", "t1")).status());
        jdbc.update("""
            INSERT INTO approval_request(id,task_id,version,status,delivery_type,file_name,content,size_bytes,sha256,created_at)
            VALUES('p','t1',1,'APPROVED','MARKDOWN_FILE',?,?,?,?,2)
            """, FILE, TEXT, BYTES.length, SHA256);
        jdbc.update("""
            INSERT INTO task_artifact(id,task_id,approval_id,file_name,size_bytes,sha256,created_at)
            VALUES('a','t1','p',?,?,?,3)
            """, FILE, BYTES.length, SHA256);
        jdbc.update("UPDATE agent SET enabled=0 WHERE id='writer'");
        var mvc = MockMvcBuilders.standaloneSetup(new ArtifactController(service))
            .setControllerAdvice(new ApiErrors()).build();
        String download = "/api/artifacts/a/download";
        mvc.perform(get(download)).andExpect(status().isBadRequest());
        mvc.perform(get(download).header("X-Agent-Id", "designer")).andExpect(status().isNotFound());
        mvc.perform(get(download).header("X-Agent-Id", "writer")).andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("ARTIFACT_MISSING"));
        service.save("writer", "t1", FILE, BYTES);
        mvc.perform(get("/api/tasks/t1/artifacts").header("X-Agent-Id", "writer"))
            .andExpect(status().isOk()).andExpect(jsonPath("$[0].integrity").value("VERIFIED"));
        mvc.perform(get("/api/artifacts/a").header("X-Agent-Id", "writer"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.fileName").value(FILE));
        mvc.perform(get(download).header("X-Agent-Id", "writer")).andExpect(status().isOk())
            .andExpect(header().exists(HttpHeaders.CONTENT_DISPOSITION))
            .andExpect(content().contentType(MediaType.APPLICATION_OCTET_STREAM)).andExpect(content().bytes(BYTES));
        Path file = directory.resolve(service.get("writer", "a").relativePath());
        Files.writeString(file, "已被修改");
        assertEquals("MODIFIED", service.get("writer", "a").integrity());
        mvc.perform(get(download).header("X-Agent-Id", "writer")).andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("ARTIFACT_MODIFIED"));
        jdbc.update("UPDATE agent SET deleted_at=4 WHERE id='writer'");
        assertEquals(404, assertThrows(ApiException.class, () -> service.list("writer", "t1")).status());
        assertEquals(404, assertThrows(ApiException.class, () -> service.get("writer", "a")).status());
        mvc.perform(get(download).header("X-Agent-Id", "writer")).andExpect(status().isNotFound());
    }
}
