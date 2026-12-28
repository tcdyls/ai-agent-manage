package com.agent.manage.project;

import com.agent.manage.artifact.ArtifactService;
import com.agent.manage.common.ApiException;
import com.agent.manage.config.PlatformProperties;
import com.sun.jna.Platform;
import com.sun.jna.platform.win32.Advapi32Util;
import com.sun.jna.platform.win32.Win32Exception;
import com.sun.jna.platform.win32.WinReg;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** 只执行完整白名单中的诊断命令。即使审批已通过，也不能将任意模型文本交给 shell。 */
@Service
public class ProjectCommands {
    private static final Logger LOG = LoggerFactory.getLogger(ProjectCommands.class);
    private static final List<String> JAVA = List.of("java", "--version");
    private static final List<String> GIT = List.of("git", "--version");
    private static final List<String> TRACKED = List.of("git", "ls-files", "--cached");
    private static final int MAX_OUTPUT = 16384;
    private static final int TIMEOUT_SECONDS = 10;
    private final ProjectService projects;
    private final Path dataDir;
    private final GitRunner git;
    private MavenRunner maven;

    @Autowired
    public void bindMaven(MavenRunner maven) {
        this.maven = maven;
    }

    public ProjectCommands(ProjectService projects, PlatformProperties properties) {
        this.projects = projects;
        this.dataDir = properties.dataDir().toAbsolutePath().normalize();
        this.git = new GitRunner(projects, dataDir);
    }

    /** 工作目录是已安装程序自身的目录，防止从不受信任的项目加载同名程序或 DLL。 */
    public record Spec(String projectId, String projectRoot, String cwd, List<String> command,
                       String executable, String sha256, String indexSha256, GitRunner.Scope git) {
        public Spec(String projectId, String projectRoot, String cwd, List<String> command,
                    String executable, String sha256, String indexSha256) {
            this(projectId, projectRoot, cwd, command, executable, sha256, indexSha256, null);
        }

        public Spec {
            command = List.copyOf(command);
        }
    }

    public record Result(int exitCode, boolean timedOut, String output, long durationMs, boolean truncated,
                         String artifactDirectory) {
        public Result(int exitCode, boolean timedOut, String output, long durationMs, boolean truncated) {
            this(exitCode, timedOut, output, durationMs, truncated, null);
        }
    }

    private record Snapshot(Spec spec, byte[] index) {
    }

    /** 预览不启动进程，不写项目文件。程序路径只从运行时和系统安装信息解析。 */
    public Spec preview(String projectId, List<String> command) {
        return preview(projectId, command, null);
    }

    public Spec preview(String projectId, List<String> command, String agent) {
        if (command == null || command.size() < 2 || command.size() > 32 ||
            command.stream().anyMatch(s -> s == null || s.isBlank() || s.length() > 1024 || s.chars().anyMatch(Character::isISOControl))) {
            throw new ApiException(400, "COMMAND_NOT_ALLOWED", "命令参数无效");
        }
        if ("mvn".equals(command.getFirst()) && maven != null) {
            return maven.preview(projectId, command);
        }
        if ("git".equals(command.getFirst()) && !GIT.equals(command) && !TRACKED.equals(command)) {
            GitRunner.validate(command);
            return git.preview(snapshot(projectId, GIT).spec(), command, agent);
        }
        return snapshot(projectId, command).spec();
    }

    public Map<String, Object> capabilities(String projectId) {
        Path root = Path.of(projects.require(projectId).rootPath());
        boolean installed;
        try {
            snapshot(projectId, GIT);
            installed = true;
        } catch (ApiException unavailable) {
            installed = false;
        }
        return Map.of("git", installed && Files.isDirectory(root.resolve(".git"), NOFOLLOW_LINKS),
            "maven", maven != null && maven.available(), "mavenOnline", false,
            "approvalRequired", true, "maxFiles", 20, "maxChangeBytes", 1048576);
    }

    private static final Pattern SECRET = Pattern.compile("(?i)(?:password|passwd|token|authorization|secret|api[_-]?key)"
        + "[\"']?\\s*[:=].*|(?:bearer\\s+|sk-|ghp_|github_pat_)\\S+|[\\w.+-]{1,128}@[\\w.-]+"
        + "|https?://[^\\s/]*:[^\\s/]*@\\S*|-----BEGIN [A-Z ]*PRIVATE KEY-----(?s:.*?)(?:-----END [A-Z ]*PRIVATE KEY-----|\\z)");

    static String redact(String text) {
        return SECRET.matcher(text).replaceAll("[已脱敏]");
    }

    /** 只把有限的脱敏尾部交回模型。完整日志由有权限的角色按游标读取。 */
    public static String safeSummary(String text) {
        return safeSummary(text, 32768);
    }

    public static String safeSummary(String text, int limit) {
        byte[] bytes = redact(text).getBytes(StandardCharsets.UTF_8);
        int start = Math.max(0, bytes.length - limit);
        while (start < bytes.length && (bytes[start] & 0xc0) == 0x80) {
            start++;
        }
        return new String(bytes, start, bytes.length - start, StandardCharsets.UTF_8);
    }

    private Snapshot snapshot(String projectId, List<String> command) {
        if (!JAVA.equals(command) && !GIT.equals(command) && !TRACKED.equals(command)) {
            throw new ApiException(400, "COMMAND_NOT_ALLOWED", "命令或参数不在允许范围内");
        }
        Path root = Path.of(projects.require(projectId).rootPath());
        try {
            Path executable = executable(JAVA.equals(command)).toRealPath();
            if (executable.startsWith(root) || !Files.isExecutable(executable)) {
                throw new ApiException(409, "COMMAND_UNAVAILABLE", "无法使用项目内或未安装的程序");
            }
            String sha256 = ArtifactService.digest(readBounded(executable, 32 * 1024 * 1024));
            byte[] index = TRACKED.equals(command) ? index(projectId) : null;
            return new Snapshot(new Spec(projectId, root.toString(), executable.getParent().toString(), command,
                executable.toString(), sha256, index == null ? null : ArtifactService.digest(index)), index);
        } catch (IOException | SecurityException | Win32Exception ex) {
            throw ProjectService.error(409, "COMMAND_UNAVAILABLE", "请检查 Java 或 Git 的本机安装和项目索引", ex);
        }
    }

    private static Path executable(boolean java) {
        if (java) {
            return Path.of(System.getProperty("java.home"), "bin", Platform.isWindows() ? "java.exe" : "java");
        }
        if (!Platform.isWindows()) {
            return Path.of("/usr/bin/git");
        }
        // 不遍历 PATH，也不通过 cmd/git.exe 包装程序间接选择另一个程序。
        String home = Advapi32Util.registryGetStringValue(WinReg.HKEY_LOCAL_MACHINE,
            "SOFTWARE\\GitForWindows", "InstallPath");
        return Path.of(home, "mingw64", "bin", "git.exe");
    }

    /** 项目层复核索引的真实路径和文件身份，限制条目数量，防止小文件声明过大的索引。 */
    private byte[] index(String projectId) {
        byte[] bytes = projects.gitIndex(projectId);
        ByteBuffer header = ByteBuffer.wrap(bytes);
        if (bytes.length < 32 || header.getInt() != 0x44495243
            || Integer.toUnsignedLong(header.getInt(8)) > 100000) {
            throw new ApiException(409, "COMMAND_UNAVAILABLE", "项目索引格式或大小不符合要求");
        }
        return bytes;
    }

    private static byte[] readBounded(Path path, int limit) throws IOException {
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS) || Files.size(path) > limit) {
            throw new ApiException(409, "COMMAND_UNAVAILABLE", "文件类型或大小不符合要求");
        }
        try (var input = Files.newInputStream(path, NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(limit + 1);
            if (bytes.length > limit) {
                throw new ApiException(409, "COMMAND_UNAVAILABLE", "文件超过命令读取上限");
            }
            return bytes;
        }
    }

    /** 由审批中心领取一次性执行权后调用。复核完整参数、项目身份、程序和索引摘要。 */
    public Result run(String projectId, Spec approved, Consumer<String> output, BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean()) {
            throw new ApiException(409, "COMMAND_CANCELLED", "命令已取消");
        }
        if ("mvn".equals(approved.command().getFirst())) {
            return maven.run(projectId, approved, output, cancelled);
        }
        if (approved.git() != null) {
            if (!approved.equals(preview(projectId, approved.command(), approved.git().agentId()))) {
                throw new ApiException(409, "COMMAND_CHANGED", "仓库或执行范围已变更，请重新审批");
            }
            return git.run(approved, cancelled);
        }
        return run(projectId, approved);
    }

    public Result run(String projectId, Spec approved) {
        Snapshot live = snapshot(projectId, approved.command());
        if (!live.spec().equals(approved)) {
            throw new ApiException(409, "COMMAND_CHANGED", "命令、程序或项目索引已变化，需要重新审批");
        }
        List<String> arguments = new ArrayList<>(approved.command());
        arguments.set(0, approved.executable());
        ProcessBuilder builder = new ProcessBuilder(arguments).directory(Path.of(approved.cwd()).toFile());
        // 不继承上游令牌、代理、JAVA_TOOL_OPTIONS、Git 配置或凭据助手。原始错误输出可能带本机路径。
        builder.redirectError(ProcessBuilder.Redirect.DISCARD);
        var env = builder.environment();
        env.clear();
        if (Platform.isWindows()) {
            env.put("SystemRoot", System.getenv("SystemRoot"));
        }
        try {
            Result result = live.index() == null ? execute(builder, false) : tracked(builder, live.index());
            LOG.info("项目命令执行结束 projectId={} program={} exitCode={} timedOut={}",
                projectId, approved.command().getFirst(), result.exitCode(), result.timedOut());
            return result;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw ProjectService.error(500, "COMMAND_UNCERTAIN", "执行中断，请核对结果", ex);
        } catch (IOException | SecurityException | ExecutionException | TimeoutException ex) {
            throw ProjectService.error(500, "COMMAND_FAILED", "无法完成命令或读取输出，请核对执行记录", ex);
        }
    }

    /** 在独立索引副本上列文件，不加载项目配置、钩子、过滤器、子模块或远程仓库。 */
    private Result tracked(ProcessBuilder builder, byte[] index)
        throws IOException, InterruptedException, ExecutionException, TimeoutException {
        if (!dataDir.toRealPath().equals(dataDir)) {
            throw new ApiException(409, "COMMAND_UNAVAILABLE", "平台隔离目录已变化");
        }
        Path temp = Files.createTempDirectory(dataDir, "index-");
        try {
            Files.createDirectory(temp.resolve("objects"));
            Files.createDirectory(temp.resolve("refs"));
            Files.writeString(temp.resolve("HEAD"), "ref: refs/heads/main\n");
            Files.write(temp.resolve("index"), index);
            var env = builder.environment();
            env.put("GIT_DIR", temp.toString());
            env.put("GIT_WORK_TREE", temp.toString());
            env.put("GIT_CONFIG_NOSYSTEM", "1");
            env.put("GIT_CONFIG_GLOBAL", temp.resolve("config").toString());
            env.put("GIT_CONFIG_COUNT", "1");
            env.put("GIT_CONFIG_KEY_0", "core.quotePath");
            env.put("GIT_CONFIG_VALUE_0", "false");
            env.put("GIT_TERMINAL_PROMPT", "0");
            env.put("GIT_OPTIONAL_LOCKS", "0");
            env.put("GIT_ALLOW_PROTOCOL", "");
            env.put("GIT_NO_LAZY_FETCH", "1");
            return execute(builder, true);
        } finally {
            for (String name : List.of("index", "HEAD", "refs", "objects")) {
                Files.deleteIfExists(temp.resolve(name));
            }
            Files.deleteIfExists(temp);
        }
    }

    /** 到达保留上限后继续排空管道，避免子进程阻塞。只展示完整、非敏感的路径行。 */
    private static Result execute(ProcessBuilder builder, boolean paths)
        throws IOException, InterruptedException, ExecutionException, TimeoutException {
        long start = System.nanoTime();
        Process process = builder.start();
        try {
            process.getOutputStream().close();
            var capture = new FutureTask<>(() -> {
                try (var input = process.getInputStream()) {
                    byte[] chunk = input.readNBytes(MAX_OUTPUT + 1);
                    input.transferTo(OutputStream.nullOutputStream());
                    return chunk;
                }
            });
            Thread.startVirtualThread(capture);
            if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                return new Result(-1, true, "命令执行超时", elapsed(start), false);
            }
            byte[] bytes = capture.get(2, TimeUnit.SECONDS);
            boolean truncated = bytes.length > MAX_OUTPUT;
            String output = new String(bytes, StandardCharsets.UTF_8);
            if (truncated) {
                output = output.substring(0, output.lastIndexOf('\n') + 1);
            }
            if (process.exitValue() != 0) {
                output = "命令返回非零退出码，原始错误输出已隐藏";
            } else if (paths) {
                output = output.lines().filter(ProjectFiles::allowed).collect(Collectors.joining("\n"));
            }
            return new Result(process.exitValue(), false, output, elapsed(start), truncated);
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly().waitFor(2, TimeUnit.SECONDS);
            }
        }
    }

    private static long elapsed(long start) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }
}
