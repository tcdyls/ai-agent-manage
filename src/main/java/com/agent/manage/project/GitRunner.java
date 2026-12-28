package com.agent.manage.project;

import com.agent.manage.artifact.ArtifactService;
import com.agent.manage.common.ApiException;
import com.agent.manage.common.SafeLog;
import com.agent.manage.project.ProjectCommands.Result;
import com.agent.manage.project.ProjectCommands.Spec;
import com.sun.jna.Platform;
import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.WinNT;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

/** 仅加载独立的 Git 元数据。工作树只读，写操作在复核后发布一个索引或一个分支引用。 */
public final class GitRunner {
    private static final Logger LOG = LoggerFactory.getLogger(GitRunner.class);
    private static final int MAX_OUTPUT = 10 * 1024 * 1024;
    private static final Set<List<String>> READ = Set.of(List.of("status"), List.of("status", "--short"),
        List.of("diff"), List.of("diff", "--stat"), List.of("diff", "--cached"), List.of("log", "-10"),
        List.of("branch", "--show-current"), List.of("ls-files"));
    private static final Pattern BRANCH = Pattern.compile("[a-zA-Z0-9_][a-zA-Z0-9_./-]{0,199}");
    private final ProjectService projects;
    private final Path dataDir;
    // 只有本进程批准过的 add 和匹配的暂存差异才能用于提交，重启后需重新确认。
    private final Map<String, Receipt> receipts = new ConcurrentHashMap<>();

    GitRunner(ProjectService projects, Path dataDir) {
        this.projects = projects;
        this.dataDir = dataDir;
    }

    public record Scope(String branch, String head, List<String> files, Map<String, String> fileHashes,
                        String stagedDiff, String author, String agentId) {
    }

    private record State(String branch, String head, String index) {
    }

    private record Receipt(String agent, State state, Set<String> approved, String diff, List<String> files) {
    }

    static void validate(List<String> args) {
        List<String> tail = args.subList(1, args.size());
        if (READ.contains(tail)) {
            return;
        }
        if (args.size() == 4 && tail.getFirst().equals("commit") && args.get(2).equals("-m")
            && args.get(3).length() <= 300 && !args.get(3).startsWith("-")
            && ProjectCommands.redact(args.get(3)).equals(args.get(3))) {
            return;
        }
        int first = switch (tail.getFirst()) {
            case "add" -> 2;
            case "restore" -> args.size() > 2 && "--staged".equals(args.get(2)) ? 3 : -1;
            default -> -1;
        };
        if (first > 0 && args.size() > first && args.size() <= first + 20) {
            var paths = new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
            for (String path : args.subList(first, args.size())) {
                if (path.startsWith("-") || !ProjectFiles.allowed(path) || path.contains("\\") || !paths.add(path)) {
                    throw denied();
                }
            }
            return;
        }
        throw denied();
    }

    private static ApiException denied() {
        return new ApiException(400, "COMMAND_NOT_ALLOWED", "只允许指定的 Git 命令，写入暂存区须逐个列出相对文件路径");
    }

    private static ApiException unsafe() {
        return new ApiException(409, "GIT_UNAVAILABLE", "需要本地标准 Git 仓库、有效分支和安全的元数据目录");
    }

    private static ApiException changed() {
        return new ApiException(409, "COMMAND_CHANGED", "Git 索引、分支或文件已变化，请重新预览");
    }

    /** 不运行 Git。审批快照只绑定拟写入的文件内容，提交还需要此前批准查看的完整暂存差异。 */
    Spec preview(Spec installed, List<String> command, String agent) {
        String project = installed.projectId();
        Path git = Path.of(installed.projectRoot()).resolve(".git");
        try {
            State state = state(git, project);
            Map<String, String> hashes = new LinkedHashMap<>();
            List<String> files = List.of();
            String diff = null;
            String author = null;
            switch (command.get(1)) {
                case "add" -> {
                    files = command.subList(2, command.size());
                    for (String path : files) {
                        hashes.put(path, ArtifactService.digest(projects.read(project, path).getBytes(UTF_8)));
                    }
                }
                case "restore" -> {
                    files = command.subList(3, command.size());
                    for (String path : files) {
                        if (!Files.isRegularFile(git.getParent().resolve(path), NOFOLLOW_LINKS)) {
                            throw denied();
                        }
                    }
                }
                case "commit" -> {
                    Receipt receipt = receipts.get(project);
                    if (receipt == null || !Objects.equals(agent, receipt.agent()) || !receipt.state().equals(state) || receipt.diff() == null
                        || receipt.files().isEmpty() || !receipt.approved().containsAll(receipt.files())) {
                        throw new ApiException(409, "GIT_REVIEW_REQUIRED",
                            "提交前须逐个批准暂存目标文件，并批准 git diff --cached 核对全部差异，禁止夹带其他暂存文件");
                    }
                    diff = receipt.diff();
                    files = receipt.files();
                    author = "Agent Manage <agent@localhost.invalid>";
                }
                default -> { }
            }
            var scope = new Scope(state.branch(), state.head(), List.copyOf(files), Map.copyOf(hashes), diff, author, agent);
            return new Spec(project, installed.projectRoot(), installed.cwd(), command, installed.executable(),
                installed.sha256(), state.index(), scope);
        } catch (IOException | SecurityException e) {
            throw ProjectService.error(409, "GIT_UNAVAILABLE", "无法读取 Git 状态", e);
        }
    }

    private static void check(Path path) throws IOException {
        if (Files.isSymbolicLink(path) || !path.toRealPath().equals(path)
            || (Platform.isWindows() && (Kernel32.INSTANCE.GetFileAttributes(path.toString())
                & WinNT.FILE_ATTRIBUTE_REPARSE_POINT) != 0)) {
            throw unsafe();
        }
    }

    private static String metadata(Path file, int limit) throws IOException {
        check(file);
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS) || Files.size(file) > limit) {
            throw unsafe();
        }
        return Files.readString(file, UTF_8).strip();
    }

    private State state(Path git, String project) throws IOException {
        check(git);
        check(git.resolve("objects"));
        check(git.resolve("refs"));
        check(git.resolve("refs/heads"));
        for (String name : List.of("commondir", "objects/info/alternates", "objects/info/http-alternates",
            "MERGE_HEAD", "CHERRY_PICK_HEAD", "REVERT_HEAD", "rebase-apply", "rebase-merge")) {
            if (Files.exists(git.resolve(name), NOFOLLOW_LINKS)) {
                throw unsafe();
            }
        }
        String pointer = metadata(git.resolve("HEAD"), 512);
        if (!pointer.startsWith("ref: refs/heads/")) {
            throw unsafe();
        }
        String branch = pointer.substring("ref: refs/heads/".length());
        if (!BRANCH.matcher(branch).matches() || branch.contains("..") || branch.contains("//")
            || branch.endsWith(".lock") || !ProjectFiles.allowed(branch)) {
            throw unsafe();
        }
        Path ref = git.resolve("refs/heads").resolve(branch);
        check(ref.getParent());
        String head = Files.exists(ref, NOFOLLOW_LINKS) ? metadata(ref, 100) : null;
        if (head == null && Files.exists(git.resolve("packed-refs"), NOFOLLOW_LINKS)) {
            String suffix = " refs/heads/" + branch;
            head = metadata(git.resolve("packed-refs"), 4194304).lines().filter(s -> s.endsWith(suffix))
                .map(s -> s.substring(0, s.length() - suffix.length())).findFirst().orElse(null);
        }
        if (head != null && !head.matches("[0-9a-f]{40}")) {
            throw unsafe();
        }
        return new State(branch, head, Files.exists(git.resolve("index"), NOFOLLOW_LINKS)
            ? ArtifactService.digest(projects.gitIndex(project)) : null);
    }

    /** Git 会向 objects 下的前缀目录写入松散对象，拒绝把写入重定向到其他目录的链接。 */
    private static void checkObjectDirectories(Path git) throws IOException {
        try (var directories = Files.newDirectoryStream(git.resolve("objects"))) {
            for (Path child : directories) {
                String name = child.getFileName().toString();
                if (name.equals("pack") || name.equals("info") || name.matches("(?i)[a-f0-9]{2}")) {
                    check(child);
                    if (!Files.isDirectory(child, NOFOLLOW_LINKS)) {
                        throw unsafe();
                    }
                }
            }
        }
    }

    /** 不向 Git 提供用户环境、凭据、钩子、别名、项目配置或过滤器。只把授权参数当作独立 argv。 */
    private static ProcessBuilder builder(Spec spec, Path temp, Path git) {
        var args = new ArrayList<>(List.of(spec.executable(), "--no-pager", "--literal-pathspecs",
            "-c", "core.quotePath=false", "-c", "core.fsmonitor=false", "-c", "gc.auto=0",
            "-c", "maintenance.auto=false", "-c", "core.hooksPath=" + temp.resolve("no-hooks")));
        String op = spec.command().get(1);
        args.add(op);
        switch (op) {
            case "restore", "add" -> {
                if (op.equals("restore")) {
                    args.add("--staged");
                }
                args.add("--");
                args.addAll(spec.git().files());
            }
            case "diff" -> {
                args.addAll(List.of("--no-ext-diff", "--no-textconv", "--no-renames"));
                if (spec.command().contains("--cached")) {
                    args.addAll(List.of("--raw", "-z", "--patch", "--ignore-submodules=none"));
                } else {
                    args.add("--ignore-submodules=all");
                }
                args.addAll(spec.command().subList(2, spec.command().size()));
            }
            case "status" -> {
                args.add("--ignore-submodules=all");
                args.addAll(spec.command().subList(2, spec.command().size()));
            }
            case "log" -> args.addAll(List.of("-10", "--format=%h %s"));
            default -> args.addAll(spec.command().subList(2, spec.command().size()));
        }
        var process = new ProcessBuilder(args).directory(Path.of(spec.cwd()).toFile())
            .redirectError(ProcessBuilder.Redirect.DISCARD);
        var env = process.environment();
        env.clear();
        if (Platform.isWindows()) {
            env.put("SystemRoot", System.getenv("SystemRoot"));
        }
        env.put("GIT_DIR", temp.toString());
        env.put("GIT_WORK_TREE", spec.projectRoot());
        env.put("GIT_OBJECT_DIRECTORY", git.resolve("objects").toString());
        env.put("GIT_CONFIG_NOSYSTEM", "1");
        env.put("GIT_CONFIG_GLOBAL", temp.resolve("empty").toString());
        env.put("GIT_ATTR_NOSYSTEM", "1");
        env.put("GIT_TERMINAL_PROMPT", "0");
        env.put("GIT_OPTIONAL_LOCKS", "0");
        env.put("GIT_NO_REPLACE_OBJECTS", "1");
        env.put("GIT_ALLOW_PROTOCOL", "");
        env.put("GIT_NO_LAZY_FETCH", "1");
        for (String kind : List.of("AUTHOR", "COMMITTER")) {
            env.put("GIT_" + kind + "_NAME", "Agent Manage");
            env.put("GIT_" + kind + "_EMAIL", "agent@localhost.invalid");
        }
        return process;
    }

    Result run(Spec spec, BooleanSupplier cancelled) {
        long start = System.nanoTime();
        Path git = Path.of(spec.projectRoot()).resolve(".git");
        Path temp = null;
        try {
            if (!dataDir.toRealPath().equals(dataDir)) {
                throw unsafe();
            }
            temp = Files.createTempDirectory(dataDir, "git-");
            String ref = "refs/heads/" + spec.git().branch();
            Files.createDirectories(temp.resolve(ref).getParent());
            Files.writeString(temp.resolve("HEAD"), "ref: " + ref + "\n");
            if (spec.git().head() != null) {
                Files.writeString(temp.resolve(ref), spec.git().head() + "\n");
            }
            if (spec.indexSha256() != null) {
                byte[] index = projects.gitIndex(spec.projectId());
                if (!ArtifactService.digest(index).equals(spec.indexSha256())) {
                    throw changed();
                }
                Files.write(temp.resolve("index"), index);
            }
            checkObjectDirectories(git);
            checkCancelled(cancelled);
            Process process = builder(spec, temp, git).start();
            byte[] bytes;
            try {
                process.getOutputStream().close();
                var capture = new FutureTask<>(() -> {
                    try (var input = process.getInputStream()) {
                        byte[] data = input.readNBytes(MAX_OUTPUT + 1);
                        input.transferTo(OutputStream.nullOutputStream());
                        return data;
                    }
                });
                Thread.startVirtualThread(capture);
                while (!process.waitFor(100, TimeUnit.MILLISECONDS)) {
                    checkCancelled(cancelled);
                    if (elapsed(start) >= 60000) {
                        return new Result(-1, true, "Git 命令超时", elapsed(start), false);
                    }
                }
                if (process.exitValue() != 0) {
                    return new Result(process.exitValue(), false, "Git 返回非零退出码，原始错误输出已隐藏", elapsed(start), false);
                }
                bytes = capture.get(2, TimeUnit.SECONDS);
            } finally {
                if (process.isAlive()) {
                    process.descendants().forEach(ProcessHandle::destroyForcibly);
                    process.destroyForcibly().waitFor(2, TimeUnit.SECONDS);
                }
            }
            checkCancelled(cancelled);
            boolean truncated = bytes.length > MAX_OUTPUT;
            String output = new String(bytes, 0, Math.min(MAX_OUTPUT, bytes.length), UTF_8);
            String action = spec.command().get(1);
            State before = new State(spec.git().branch(), spec.git().head(), spec.indexSha256());
            if (Set.of("add", "restore", "commit").contains(action)) {
                publish(git, temp, spec, before, cancelled);
            } else if (spec.command().contains("--cached")) {
                output = staged(spec.projectId(), spec.git().agentId(), before, output, truncated);
            } else if (action.equals("diff") && !spec.command().contains("--stat")) {
                output = filterPatch(output);
            } else if (Set.of("status", "ls-files", "diff").contains(action)) {
                output = output.lines().filter(GitRunner::safeLine).collect(java.util.stream.Collectors.joining("\n"));
            }
            return new Result(0, false, output, elapsed(start), truncated);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw ProjectService.error(500, "COMMAND_UNCERTAIN", "执行中断，请核对项目", ex);
        } catch (IOException | SecurityException | java.util.concurrent.ExecutionException
                 | java.util.concurrent.TimeoutException ex) {
            throw ProjectService.error(500, "COMMAND_UNCERTAIN", "无法核对 Git 结果", ex);
        } finally {
            if (temp != null) {
                try (var paths = Files.walk(temp)) {
                    for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                        Files.deleteIfExists(path);
                    }
                } catch (IOException error) {
                    SafeLog.error(LOG, "清理隔离的 Git 元数据失败", error);
                }
            }
        }
    }

    private static long elapsed(long start) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    private static void checkCancelled(BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean()) {
            throw new ApiException(409, "COMMAND_CANCELLED", "Git 命令已取消");
        }
    }

    /** 解析 --raw -z --patch 产生的路径和完整补丁，拒绝用截断或脱敏后的片段授权提交。 */
    private String staged(String project, String agent, State before, String output, boolean truncated) {
        if (output.isEmpty()) {
            receipts.remove(project);
            return "";
        }
        int cut = output.indexOf("\0\0");
        if (cut < 0) {
            throw unsafe();
        }
        String[] rows = output.substring(0, cut).split("\0");
        List<String> files = new ArrayList<>();
        if ((rows.length & 1) != 0) {
            throw unsafe();
        }
        for (int i = 1; i < rows.length; i += 2) {
            if (!ProjectFiles.allowed(rows[i]) || !rows[i - 1].matches(":(000000|100644|100755) (100644|100755) .* [AM]")) {
                throw unsafe();
            }
            files.add(rows[i]);
        }
        String diff = output.substring(cut + 2);
        boolean complete = !truncated && diff.startsWith("diff --git ") && !diff.contains("Binary files ")
            && !diff.contains("\ufffd") && diff.getBytes(UTF_8).length <= 1048576
            && ProjectCommands.redact(diff).equals(diff);
        Receipt prior = receipts.get(project);
        if (prior != null && Objects.equals(agent, prior.agent()) && prior.state().equals(before)) {
            receipts.put(project, new Receipt(agent, before, prior.approved(), complete ? diff : null, List.copyOf(files)));
        }
        return diff;
    }

    private static boolean safeLine(String line) {
        for (String word : line.strip().split("\\s+")) {
            if (word.contains("/") || word.contains(".")) {
                if (!ProjectFiles.allowed(word.replace("\"", ""))) {
                    return false;
                }
            }
        }
        return true;
    }

    private static String filterPatch(String text) {
        StringBuilder result = new StringBuilder();
        boolean allowed = false;
        for (String line : text.split("\n")) {
            if (line.startsWith("diff --git ")) {
                int end = line.indexOf(" b/");
                allowed = line.startsWith("diff --git a/") && end > 13
                    && ProjectFiles.allowed(line.substring(13, end)) && ProjectFiles.allowed(line.substring(end + 3));
            }
            if (allowed) {
                result.append(line).append('\n');
            }
        }
        return result.toString();
    }

    /** Git 约定使用同目录 .lock 排他发布。提交期间还要持有索引锁，防止换入未审查内容。 */
    private void publish(Path git, Path temp, Spec spec, State before, BooleanSupplier cancelled) throws IOException {
        String action = spec.command().get(1);
        boolean commit = action.equals("commit");
        String target = commit ? "refs/heads/" + before.branch() : "index";
        Path indexLock = git.resolve("index.lock");
        Path lock = git.resolve(target + ".lock");
        Files.createFile(indexLock);
        boolean ownRef = false;
        boolean ownIndex = true;
        try {
            if (commit) {
                Files.createFile(lock);
                ownRef = true;
            }
            if (!before.equals(state(git, spec.projectId()))) {
                throw changed();
            }
            for (var entry : spec.git().fileHashes().entrySet()) {
                String text = projects.read(spec.projectId(), entry.getKey());
                if (!entry.getValue().equals(ArtifactService.digest(text.getBytes(UTF_8)))) {
                    throw changed();
                }
            }
            byte[] bytes = Files.readAllBytes(temp.resolve(target));
            if (!commit) {
                Map<String, String> previous = before.index() == null ? Map.of() : entries(projects.gitIndex(spec.projectId()));
                Map<String, String> next = entries(bytes);
                Set<String> touched = new HashSet<>(previous.keySet());
                touched.addAll(next.keySet());
                touched.removeIf(path -> Objects.equals(previous.get(path), next.get(path)));
                if (!spec.git().files().containsAll(touched)) {
                    throw changed();
                }
            }
            if (commit && !new String(bytes, UTF_8).matches("[0-9a-f]{40}\\n?")) {
                throw unsafe();
            }
            Files.write(lock, bytes, java.nio.file.StandardOpenOption.WRITE);
            checkCancelled(cancelled);
            Files.move(lock, git.resolve(target), ATOMIC_MOVE, REPLACE_EXISTING);
            ownRef = false;
            ownIndex = commit;
            Receipt prior = receipts.remove(spec.projectId());
            if (!commit) {
                var paths = new HashSet<String>();
                if (prior != null && Objects.equals(prior.agent(), spec.git().agentId()) && prior.state().equals(before)) {
                    paths.addAll(prior.approved());
                }
                if (action.equals("add")) {
                    paths.addAll(spec.git().files());
                } else {
                    paths.removeAll(spec.git().files());
                }
                receipts.put(spec.projectId(), new Receipt(spec.git().agentId(), new State(before.branch(), before.head(),
                    ArtifactService.digest(bytes)), Set.copyOf(paths), null, List.of()));
            }
        } finally {
            if (ownRef) {
                Files.deleteIfExists(lock);
            }
            if (ownIndex) {
                Files.deleteIfExists(indexLock);
            }
        }
    }

    /** 比较索引中的实际路径、模式与对象，防止同名目录被文件替代时连带暂存其他路径的删除。 */
    private static Map<String, String> entries(byte[] data) throws CharacterCodingException {
        ByteBuffer input = ByteBuffer.wrap(data);
        if (data.length < 32 || input.getInt() != 0x44495243 || input.getInt() != 2) {
            throw unsafe();
        }
        int count = input.getInt();
        if (count < 0 || count > 100000) {
            throw unsafe();
        }
        Map<String, String> entries = new HashMap<>();
        for (int i = 0; i < count; i++) {
            int start = input.position();
            if (input.remaining() < 84) {
                throw unsafe();
            }
            int mode = input.getInt(start + 24);
            int flags = Short.toUnsignedInt(input.getShort(start + 60));
            int length = flags & 4095;
            int end = start + 62 + length;
            int next = start + ((62 + length + 8) & ~7);
            if ((flags & 0x7000) != 0 || length == 0 || length == 4095 || next > data.length - 20 || data[end] != 0) {
                throw unsafe();
            }
            String path = UTF_8.newDecoder().decode(input.slice(start + 62, length)).toString();
            String identity = mode + ":" + HexFormat.of().formatHex(data, start + 40, start + 60);
            if (entries.put(path, identity) != null) {
                throw unsafe();
            }
            input.position(next);
        }
        return entries;
    }
}
