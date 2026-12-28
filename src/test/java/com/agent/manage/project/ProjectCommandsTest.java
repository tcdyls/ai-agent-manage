package com.agent.manage.project;

import com.agent.manage.common.ApiException;
import com.agent.manage.config.PlatformProperties;
import com.agent.manage.project.ProjectCommands.Spec;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.jna.Platform;
import com.sun.jna.platform.win32.Advapi32Util;
import com.sun.jna.platform.win32.WinReg;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.*;

/** 只使用合成仓库数据。测试进程不能接触当前开发仓库或登录凭据。 */
class ProjectCommandsTest {
    private static final List<String> JAVA = List.of("java", "--version");
    private static final List<String> TRACKED = List.of("git", "ls-files", "--cached");
    private final ProjectService projects = mock(ProjectService.class);
    private ProjectCommands commands;
    private Path root;
    private Path data;

    @BeforeEach
    void setup(@TempDir Path temp) throws IOException {
        root = Files.createDirectory(temp.resolve("example")).toRealPath();
        data = Files.createDirectory(temp.resolve("data")).toRealPath();
        when(projects.require("p")).thenReturn(
            new ProjectService.Project("p", "test", root.toString(), true, 0, 0, null));
        commands = new ProjectCommands(projects, new PlatformProperties(data, Path.of("codex.exe"), ""));
    }

    @Test
    void rejectsWrappersPathsHooksAndExtraArgumentsBeforeAnyFileAccess() {
        for (var command : List.of(List.of("cmd", "/c", "git --version"),
            List.of("powershell.exe", "-Command", "Get-Date"), List.of("mvn", "test"),
            List.of("../git", "--version"), List.of("java", "-jar", "app.jar"),
            List.of("git", "-c", "core.fsmonitor=foo", "ls-files", "--cached"),
            List.of("git", "--version", "&&", "more"), List.of("git", "ls-files", "--cached", "../"),
            List.of("java --version"))) {
            var failure = assertThrows(ApiException.class, () -> commands.preview("p", command));
            assertEquals("COMMAND_NOT_ALLOWED", failure.code());
        }
        assertThrows(ApiException.class, () -> commands.preview("p", null));
        verifyNoInteractions(projects);
    }

    @Test
    void onlyRunsTheExecutableAndArgumentsInThePersistedApproval() throws IOException {
        List<String> input = new ArrayList<>(JAVA);
        Spec spec = commands.preview("p", input);
        input.add("-jar");
        assertEquals(JAVA, spec.command());
        assertEquals(root.toString(), spec.projectRoot());
        assertEquals(Path.of(spec.executable()).getParent(), Path.of(spec.cwd()));
        assertNotEquals(root.toString(), spec.cwd());
        var json = new ObjectMapper();
        Spec approved = json.readValue(json.writeValueAsBytes(spec), Spec.class);
        var result = commands.run("p", approved);
        assertEquals(0, result.exitCode());
        assertFalse(result.output().isBlank());
        assertFalse(result.timedOut());
        assertFalse(result.truncated());
        assertTrue(result.durationMs() >= 0);
        try (var files = Files.list(root)) {
            assertEquals(0, files.count());
        }
    }

    @Test
    void rejectsEditedApprovalOrUnavailableProject() {
        Spec spec = commands.preview("p", JAVA);
        var altered = new Spec("p", spec.projectRoot(), spec.cwd(), JAVA, spec.executable(), "changed", null);
        assertEquals("COMMAND_CHANGED", assertThrows(ApiException.class, () -> commands.run("p", altered)).code());
        when(projects.require("p")).thenThrow(new ApiException(409, "PROJECT_UNAVAILABLE", "项目不可用"));
        assertEquals("PROJECT_UNAVAILABLE", assertThrows(ApiException.class, () -> commands.run("p", spec)).code());
    }

    @Test
    void checksTheIndexAgainFiltersPathsAndNeverUsesLocalConfig() throws Exception {
        requireGit();
        Files.createDirectory(root.resolve(".git"));
        Files.writeString(root.resolve(".git/config"), "invalid project config!");
        when(projects.gitIndex("p")).thenReturn(index(List.of(".env", "file.txt", "src/Main.java", "token.txt")));
        Spec current = commands.preview("p", TRACKED);
        assertNotNull(current.indexSha256());
        var result = commands.run("p", current);
        assertEquals(0, result.exitCode());
        assertEquals("file.txt\nsrc/Main.java", result.output());
        assertFalse(result.truncated());
        assertFalse(Files.exists(root.resolve(".git/index")));
        try (var files = Files.list(data)) {
            assertEquals(0, files.count());
        }
        when(projects.gitIndex("p")).thenReturn(index(List.of("changed.txt")));
        assertEquals("COMMAND_CHANGED", assertThrows(ApiException.class, () -> commands.run("p", current)).code());
    }

    @Test
    void neverReturnsPartialPathsWhenOutputIsTruncated() throws Exception {
        requireGit();
        List<String> files = new ArrayList<>();
        for (int i = 100; i < 200; i++) {
            files.add(i + "-" + "x".repeat(180) + ".txt");
        }
        when(projects.gitIndex("p")).thenReturn(index(files));
        var result = commands.run("p", commands.preview("p", TRACKED));
        assertEquals(0, result.exitCode());
        assertTrue(result.truncated());
        assertTrue(result.output().length() <= 16384);
        assertTrue(result.output().endsWith(".txt"));
    }

    private static void requireGit() {
        assumeTrue(Platform.isWindows() ? Advapi32Util.registryValueExists(WinReg.HKEY_LOCAL_MACHINE,
            "SOFTWARE\\GitForWindows", "InstallPath") : Files.isExecutable(Path.of("/usr/bin/git")));
    }

    /** 构造标准 Git v2 索引及其校验尾部，不运行 git init、add 或任何工作树脚本。 */
    private static byte[] index(List<String> files) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        bytes.writeBytes(ByteBuffer.allocate(12).putInt(0x44495243).putInt(2).putInt(files.size()).array());
        for (String path : files) {
            byte[] name = path.getBytes(StandardCharsets.UTF_8);
            bytes.writeBytes(ByteBuffer.allocate(62).putInt(24, 0100644).put(40, (byte) 1)
                .putShort(60, (short) name.length).array());
            bytes.writeBytes(name);
            bytes.writeBytes(new byte[8 - (62 + name.length) % 8]);
        }
        bytes.writeBytes(MessageDigest.getInstance("SHA-1").digest(bytes.toByteArray()));
        return bytes.toByteArray();
    }
}
