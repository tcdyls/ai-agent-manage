package com.agent.manage.project;

import com.agent.manage.common.ApiException;
import com.agent.manage.common.SafeLog;
import com.agent.manage.config.PlatformProperties;
import com.agent.manage.project.ProjectCommands.Result;
import com.agent.manage.project.ProjectCommands.Spec;
import com.sun.jna.Platform;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** 只在平台自建的临时副本中运行获批 Maven 命令。原目录和开发者的 Maven 仓库不授权给进程。 */
@Service
public class MavenRunner {
    private static final Logger LOG = LoggerFactory.getLogger(MavenRunner.class);
    private static final Duration TIMEOUT = Duration.ofMinutes(30);
    private final ProjectService projects;
    private final Path dataDir;
    private final Path jdk = Path.of(System.getProperty("java.home"));
    private final String home;

    public MavenRunner(ProjectService projects, PlatformProperties properties) {
        this.projects = projects;
        this.dataDir = properties.dataDir().toAbsolutePath().normalize();
        this.home = System.getProperty("platform.maven.home", System.getenv("MAVEN_HOME"));
    }

    /** 能力查询不执行外部命令，也不为探测创建 Windows 配置文件。实际启动仍需校验受限令牌。 */
    public boolean available() {
        if (!Platform.isWindows() || !Platform.is64Bit() || Runtime.version().feature() != 21
            || home == null || home.isBlank() || System.getenv("LOCALAPPDATA") == null) {
            return false;
        }
        try {
            Path maven = Path.of(home);
            return maven.isAbsolute() && !home.startsWith("\\\\") && !home.startsWith("//")
                && Files.isExecutable(jdk.resolve("bin/java.exe"))
                && Files.isRegularFile(jdk.resolve("bin/javac.exe"), NOFOLLOW_LINKS)
                && Files.isRegularFile(maven.resolve("bin/m2.conf"), NOFOLLOW_LINKS)
                && Files.isDirectory(maven.resolve("lib"), NOFOLLOW_LINKS)
                && Files.isDirectory(maven.resolve("boot"), NOFOLLOW_LINKS);
        } catch (IllegalArgumentException | SecurityException e) {
            SafeLog.error(LOG, "无法核实受控 Maven 安装目录", e);
            return false;
        }
    }

    public Spec preview(String projectId, List<String> args) {
        MavenCommand.validate(args);
        try {
            return snapshot(projectId, List.copyOf(args), null, () -> false);
        } catch (IOException | UncheckedIOException | SecurityException e) {
            throw ProjectService.error(409, "COMMAND_UNAVAILABLE", "无法核实 Maven 工具链或项目输入", e);
        }
    }

    private Spec snapshot(String id, List<String> command, Path run, BooleanSupplier cancelled) throws IOException {
        if (!available()) {
            throw new ApiException(409, "COMMAND_UNAVAILABLE", "需要 Windows x64、JDK 21 与受控的 Maven 安装目录");
        }
        Path root = Path.of(projects.require(id).rootPath());
        Path maven = Path.of(home);
        MavenInputs.directory(maven);
        MavenInputs.directory(jdk);
        MavenInputs.directory(dataDir);
        if (maven.startsWith(root) || jdk.startsWith(root) || dataDir.startsWith(root) || root.startsWith(dataDir)) {
            throw new ApiException(409, "COMMAND_UNAVAILABLE", "构建工具和隔离目录必须独立于项目");
        }
        boolean version = MavenCommand.version(command);
        String project = new MavenInputs(cancelled).project(projects, id, root,
            run == null ? null : run.resolve("work"), version);
        String tools = new MavenInputs(cancelled).runtime(jdk, maven, dataDir.resolve("maven/repository"),
            run == null ? null : run.resolve("runtime"), version);
        return new Spec(id, root.toString(), dataDir.resolve("build-{id}/work").toString(), command,
            jdk.resolve("bin/java.exe").toString(), tools, project);
    }

    /** 审批领取后逐字节复核输入，再启动隔离进程。构建输出只保存在副本内。 */
    public Result run(String projectId, Spec approved, Consumer<String> output, BooleanSupplier cancelled) {
        MavenCommand.validate(approved.command());
        long start = System.nanoTime();
        BooleanSupplier stopped = () -> Thread.currentThread().isInterrupted() || cancelled.getAsBoolean();
        try {
            MavenInputs.directory(dataDir);
            if (stopped.getAsBoolean()) {
                throw new ApiException(409, "COMMAND_CANCELLED", "已取消构建");
            }
            Path run = Files.createTempDirectory(dataDir, "build-");
            Path runtime = run.resolve("runtime");
            Path work = run.resolve("work");
            boolean staged = false;
            try (WindowsSandbox box = new WindowsSandbox()) {
                box.grant(run, false);
                Files.createDirectory(runtime);
                Files.createDirectory(runtime.resolve("repo"));
                box.grant(Files.createDirectory(work), true);
                Files.createDirectory(work.resolve(".build-home"));
                Spec actual = snapshot(projectId, approved.command(), run, stopped);
                if (!actual.equals(approved)) {
                    throw new ApiException(409, "COMMAND_CHANGED", "命令、工具链、仓库或项目已变化，需要重新审批");
                }
                staged = true;
                MavenOutput capture;
                WindowsSandbox.Exit exit;
                // JDK 21 在关闭 ZIP 文件时需要枚举路径的每一层，故进程只看到指向本次副本的临时根。
                try (WindowsBuildDrive drive = WindowsBuildDrive.open(run)) {
                    Path root = drive.root();
                    Path project = root.resolve("work");
                    Path temp = project.resolve(".build-home");
                    capture = new MavenOutput(root, output);
                    exit = box.execute(project, launch(root.resolve("runtime"), temp, project, approved.command()),
                        environment(root.resolve("runtime/jdk"), temp), TIMEOUT, stopped, capture::append);
                }
                capture.finish();
                LOG.info("隔离构建执行结束 projectId={} exitCode={} timedOut={} cancelled={}",
                    projectId, exit.code(), exit.timedOut(), exit.cancelled());
                return new Result(exit.code(), exit.timedOut(), capture.tail(),
                    (System.nanoTime() - start) / 1_000_000, capture.truncated(),
                    dataDir.relativize(work).toString().replace('\\', '/'));
            } finally {
                // 校验失败时副本也要清除。启动后只清理只读的工具链，避免跟随构建生成的路径。
                removeCopy(staged ? runtime : run);
            }
        } catch (IOException | UncheckedIOException | SecurityException | LinkageError e) {
            throw ProjectService.error(500, "COMMAND_FAILED", "隔离环境启动、执行或清理失败，已停止构建", e);
        }
    }

    private static void removeCopy(Path directory) throws IOException {
        if (Files.exists(directory, NOFOLLOW_LINKS)) {
            try (var files = Files.walk(directory)) {
                for (Path path : files.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(path);
                }
            }
        }
    }

    /** 跳过 mvn.cmd 和项目 wrapper，直接用工具链副本的 ClassWorlds 启动离线 Maven。 */
    private static List<String> launch(Path runtime, Path temp, Path work, List<String> command) throws IOException {
        Path maven = runtime.resolve("maven");
        List<Path> jars;
        try (var boot = Files.newDirectoryStream(maven.resolve("boot"), "plexus-classworlds-*.jar")) {
            jars = new ArrayList<>();
            boot.forEach(jars::add);
        }
        if (jars.size() != 1) {
            throw new IOException("无法唯一确定 Maven 启动类库");
        }
        var args = new ArrayList<>(List.of(runtime.resolve("jdk/bin/java.exe").toString(),
            "-XX:-UsePerfData", "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8",
            "-Duser.home=" + temp, "-Djava.io.tmpdir=" + temp, "-Dmaven.home=" + maven,
            "-Dclassworlds.conf=" + maven.resolve("bin/m2.conf"), "-Dmaven.multiModuleProjectDirectory=" + work,
            "-Dmaven.repo.local=" + runtime.resolve("repo"), "-cp", jars.getFirst().toString(),
            "org.codehaus.plexus.classworlds.launcher.Launcher", "-B", "-ntp", "-o"));
        args.addAll(command.subList(1, command.size()));
        return args;
    }

    /** LOCALAPPDATA 供 Windows 解析临时包身份，应用仍受 AppContainer ACL 限制。 */
    static Map<String, String> environment(Path java, Path temp) {
        return Map.of("SystemRoot", System.getenv("SystemRoot"), "LOCALAPPDATA", System.getenv("LOCALAPPDATA"),
            "JAVA_HOME", java.toString(), "Path", java.resolve("bin").toString(),
            "TEMP", temp.toString(), "TMP", temp.toString(), "USERPROFILE", temp.toString());
    }
}
