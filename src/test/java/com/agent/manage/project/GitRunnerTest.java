package com.agent.manage.project;

import com.agent.manage.common.ApiException;
import com.agent.manage.config.PlatformProperties;
import com.agent.manage.project.ProjectCommands.Result;
import com.agent.manage.project.ProjectCommands.Spec;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.jna.Platform;
import com.sun.jna.platform.win32.Advapi32Util;
import com.sun.jna.platform.win32.WinReg;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** 每个测试创建独立仓库。初始化与核对均使用隔离配置，不访问用户仓库或全局 Git 身份。 */
class GitRunnerTest {
    @TempDir
    Path temp;
    private ProjectCommands commands;
    private String id;
    private String executable;
    private Path root;
    private Path original;
    private Path marker;

    @BeforeEach
    void setup() throws Exception {
        assumeTrue(Platform.isWindows() ? Advapi32Util.registryValueExists(WinReg.HKEY_LOCAL_MACHINE,
            "SOFTWARE\\GitForWindows", "InstallPath") : Files.isExecutable(Path.of("/usr/bin/git")));
        Path data = Files.createDirectory(temp.resolve("platform")).toRealPath();
        root = Files.createDirectory(temp.resolve("isolated repo")).toRealPath();
        var source = new DriverManagerDataSource("jdbc:sqlite:" + data.resolve("db") + "?foreign_keys=on");
        new ResourceDatabasePopulator(new ClassPathResource("db/schema.sql")).execute(source);
        var properties = new PlatformProperties(data, null, "");
        var projects = new ProjectService(new JdbcTemplate(source), properties);
        id = projects.create("隔离 Git", root.toString()).id();
        commands = new ProjectCommands(projects, properties);
        executable = commands.preview(id, List.of("git", "--version")).executable();
        fixture("init", "--initial-branch=main", "--template=" + Files.createDirectory(temp.resolve("template")));
        original = Files.writeString(root.resolve("one.txt"), "original\n");
        Files.writeString(root.resolve("other.txt"), "other\n");
        fixture("add", "one.txt", "other.txt");
        fixture("commit", "-m", "initial");
        // 若项目钩子意外被调用，它会留下标记并令提交失败。
        marker = root.resolve("unexpected-hook");
        Path hook = Files.createDirectories(root.resolve(".git/hooks")).resolve("pre-commit");
        Files.writeString(hook, "#!/bin/sh\nprintf called > unexpected-hook\nexit 1\n");
        if (!Platform.isWindows()) {
            assertTrue(hook.toFile().setExecutable(true, true));
        }
    }

    /** 仅构造基线和读取测试证据，清空继承的 GIT_DIR、索引、凭据和外部命令配置。 */
    private String fixture(String... args) throws Exception {
        assertTrue(root.toRealPath().startsWith(temp.toRealPath()));
        var command = new ArrayList<>(List.of(executable, "-C", root.toString()));
        command.addAll(List.of(args));
        ProcessBuilder builder = new ProcessBuilder(command).directory(root.toFile()).redirectErrorStream(true);
        var environment = builder.environment();
        environment.clear();
        if (Platform.isWindows()) {
            environment.put("SystemRoot", System.getenv("SystemRoot"));
        }
        environment.put("HOME", temp.toString());
        environment.put("GIT_CONFIG_NOSYSTEM", "1");
        environment.put("GIT_CONFIG_GLOBAL", temp.resolve("empty.gitconfig").toString());
        environment.put("GIT_CEILING_DIRECTORIES", root.getParent().toString());
        environment.put("GIT_AUTHOR_NAME", "Fixture");
        environment.put("GIT_AUTHOR_EMAIL", "fixture@localhost.invalid");
        environment.put("GIT_COMMITTER_NAME", "Fixture");
        environment.put("GIT_COMMITTER_EMAIL", "fixture@localhost.invalid");
        Process git = builder.start();
        try {
            assertTrue(git.waitFor(15, TimeUnit.SECONDS));
            assertEquals(0, git.exitValue());
            return new String(git.getInputStream().readAllBytes(), UTF_8).strip();
        } finally {
            if (git.isAlive()) {
                git.destroyForcibly();
            }
        }
    }

    private Spec preview(String... args) {
        var command = new ArrayList<>(List.of("git"));
        command.addAll(List.of(args));
        return commands.preview(id, command);
    }

    private Result execute(Spec spec) {
        Result result = commands.run(id, spec, ignored -> { }, () -> false);
        assertEquals(0, result.exitCode());
        assertFalse(result.timedOut());
        return result;
    }

    @Test
    void showsRepositoryStateAndCommitsOnlyReviewedFilesWithoutInvokingHooks() throws Exception {
        String head = fixture("rev-parse", "HEAD");
        Files.writeString(original, "selected-version\n");
        assertTrue(execute(preview("status", "--short")).output().contains("one.txt"));
        assertTrue(execute(preview("log", "-10")).output().contains("initial"));
        assertTrue(execute(preview("diff")).output().contains("selected"));
        assertEquals("main", execute(preview("branch", "--show-current")).output().strip());
        assertTrue(execute(preview("ls-files")).output().contains("other.txt"));
        var add = preview("add", "one.txt");
        assertEquals(List.of("one.txt"), add.git().files());
        assertTrue(add.git().fileHashes().containsKey("one.txt"));
        execute(add);
        assertEquals("one.txt", fixture("diff", "--cached", "--name-only"));
        execute(preview("restore", "--staged", "one.txt"));
        assertTrue(fixture("diff", "--cached", "--name-only").isEmpty());
        assertEquals("selected-version\n", Files.readString(original));
        execute(preview("add", "one.txt"));
        assertEquals("GIT_REVIEW_REQUIRED", assertThrows(ApiException.class,
            () -> preview("commit", "-m", "unreviewed")).code());
        assertTrue(execute(preview("diff", "--cached")).output().contains("selected"));
        var approved = preview("commit", "-m", "reviewed");
        assertEquals("main", approved.git().branch());
        assertEquals(head, approved.git().head());
        assertEquals(List.of("one.txt"), approved.git().files());
        assertTrue(approved.git().stagedDiff().contains("selected"));
        assertTrue(approved.git().author().contains("Agent Manage"));
        var json = new ObjectMapper();
        execute(json.readValue(json.writeValueAsBytes(approved), Spec.class));
        assertFalse(Files.exists(marker));
        assertNotEquals(head, fixture("rev-parse", "HEAD"));
        assertEquals("reviewed", fixture("log", "-1", "--format=%s"));
        assertEquals("Agent Manage", fixture("log", "-1", "--format=%an"));
        assertEquals("selected-version", fixture("show", "HEAD:one.txt"));
        assertTrue(fixture("diff", "--cached", "--name-only").isEmpty());
    }

    @Test
    void rejectsAnEditAfterPreviewBeforeWritingTheIndex() throws Exception {
        Files.writeString(original, "proposed\n");
        Spec approved = preview("add", "one.txt");
        Files.writeString(original, "external\n");
        assertThrows(ApiException.class, () -> commands.run(id, approved, ignored -> { }, () -> false));
        assertEquals("external\n", Files.readString(original));
        assertTrue(fixture("diff", "--cached", "--name-only").isEmpty());
    }

    @Test
    void requiresTheSameAgentToStageReviewAndRequestCommit() throws Exception {
        Files.writeString(original, "agent change\n");
        var diff = List.of("git", "diff", "--cached");
        var commit = List.of("git", "commit", "-m", "reviewed");
        execute(commands.preview(id, List.of("git", "add", "one.txt"), "agent-a"));
        execute(commands.preview(id, diff, "agent-b"));
        // 其他角色查看差异不能代替暂存者完成审查，也不能取得提交权限。
        for (String agent : List.of("agent-a", "agent-b")) {
            assertEquals("GIT_REVIEW_REQUIRED", assertThrows(ApiException.class,
                () -> commands.preview(id, commit, agent)).code());
        }
        execute(commands.preview(id, diff, "agent-a"));
        assertEquals("GIT_REVIEW_REQUIRED", assertThrows(ApiException.class,
            () -> commands.preview(id, commit, "agent-b")).code());
        execute(commands.preview(id, commit, "agent-a"));
        assertEquals("agent change", fixture("show", "HEAD:one.txt"));
    }

    @Test
    void refusesToStageAnImplicitDeletionWhenAFileReplacesATrackedDirectory() throws Exception {
        Path directory = Files.createDirectory(root.resolve("nested.txt"));
        Path tracked = Files.writeString(directory.resolve("child.txt"), "tracked\n");
        fixture("add", "nested.txt/child.txt");
        fixture("commit", "--no-verify", "-m", "tracked directory");
        Files.delete(tracked);
        Files.delete(directory);
        Files.writeString(directory, "replacement\n");
        Spec approved = preview("add", "nested.txt");
        byte[] index = Files.readAllBytes(root.resolve(".git/index"));
        assertEquals("COMMAND_CHANGED", assertThrows(ApiException.class,
            () -> commands.run(id, approved, ignored -> { }, () -> false)).code());
        assertArrayEquals(index, Files.readAllBytes(root.resolve(".git/index")));
        assertEquals("tracked", fixture("show", ":nested.txt/child.txt"));
        assertEquals("replacement\n", Files.readString(directory));
        assertFalse(Files.exists(root.resolve(".git/index.lock")));
    }

    @Test
    void neverCommitsUnrelatedPreexistingStagedContent() throws Exception {
        String before = fixture("rev-parse", "HEAD");
        Files.writeString(root.resolve("other.txt"), "external\n");
        fixture("add", "other.txt");
        Files.writeString(original, "selected-version\n");
        execute(preview("add", "one.txt"));
        execute(preview("diff", "--cached"));
        assertEquals("GIT_REVIEW_REQUIRED", assertThrows(ApiException.class,
            () -> preview("commit", "-m", "must refuse")).code());
        assertEquals(before, fixture("rev-parse", "HEAD"));
        assertTrue(fixture("diff", "--cached", "--name-only").contains("other.txt"));
        assertFalse(Files.exists(marker));
    }
}
