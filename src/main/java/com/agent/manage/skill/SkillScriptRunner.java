package com.agent.manage.skill;

import com.agent.manage.artifact.ArtifactService;
import com.agent.manage.common.ApiException;
import com.agent.manage.common.SafeLog;
import com.agent.manage.config.PlatformProperties;
import com.agent.manage.project.WindowsSandbox;
import com.sun.jna.Platform;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** 只能启动固定入口和受控运行时。探测、执行使用相同的最小权限进程，失败时不运行宿主命令。 */
@Service
public class SkillScriptRunner {
    private static final Logger LOG = LoggerFactory.getLogger(SkillScriptRunner.class);
    static final int TIMEOUT = 300;
    private static final List<String> TYPES = List.of("PYTHON", "POWERSHELL", "SHELL");
    private final Path data;
    private final Map<String, Probe> probes = new HashMap<>();
    private final Map<String, Runtime> checked = new HashMap<>();

    SkillScriptRunner(PlatformProperties properties) {
        this.data = properties.dataDir().toAbsolutePath().normalize();
    }

    record Runtime(String type, Path executable, String digest) {}
    record Probe(String type, boolean available, String reason) {}

    public Map<String, Object> capabilities() {
        var runtimes = TYPES.stream().map(this::probe).toList();
        return Map.of("apiVersion", 7, "runtimes", runtimes,
            "scriptIsolationAvailable", runtimes.stream().anyMatch(Probe::available),
            "limits", Map.of("maxFiles", SkillValidator.MAX_FILES, "maxSkillBytes", SkillValidator.MAX_BYTES,
                "maxTextBytes", SkillValidator.MAX_TEXT, "maxSelected", 5, "maxScanItems", 100,
                "previewTtlSeconds", 300, "scriptTimeoutSeconds", TIMEOUT, "maxOutputBytes", SkillValidator.MAX_BYTES));
    }

    /** 只运行平台内置、无外部输入的自检，不加载用户脚本。当前进程复用探测结果，启动时重新校验文件。 */
    synchronized Probe probe(String type) {
        return probes.computeIfAbsent(type, key -> {
            if (!Platform.isWindows() || !Platform.is64Bit()) {
                return new Probe(key, false, "需要 Windows x64 的 LPAC 和 Job 隔离");
            }
            try {
                Path executable = locate(key);
                if (executable == null) {
                    return new Probe(key, false, "没有可用的本机解释器");
                }
                Runtime runtime = snapshot(key, executable, null);
                Path parent = data.resolve("skills/probes");
                SkillFiles.directories(parent);
                Path root = Files.createTempDirectory(parent, "probe-");
                String identity = SkillFiles.directoryKey(root);
                try {
                    String script = switch (key) {
                        case "PYTHON" -> "open('probe.txt','w').write('ok')";
                        case "POWERSHELL" -> "[IO.File]::WriteAllText('probe.txt','ok')";
                        default -> "printf ok > probe.txt";
                    };
                    String entry = "scripts/check." + switch (key) {
                        case "PYTHON" -> "py";
                        case "POWERSHELL" -> "ps1";
                        default -> "sh";
                    };
                    var diagnostic = new ByteArrayOutputStream();
                    var exit = execute(root, runtime, Map.of(entry, script.getBytes(UTF_8)), Map.of(), entry, List.of(),
                        10, () -> false, bytes -> diagnostic.write(bytes, 0, Math.min(4096 - diagnostic.size(), bytes.length)));
                    if (exit.code() != 0 || !new String(SkillFiles.read(root, "outputs/probe.txt"), UTF_8).equals("ok")) {
                        return new Probe(key, false, failureReason(key, exit, diagnostic.toByteArray()));
                    }
                    checked.put(key, runtime);
                    return new Probe(key, true, null);
                } finally {
                    SkillFiles.erase(root, identity);
                }
            } catch (IOException | RuntimeException | LinkageError failure) {
                SafeLog.error(LOG, "技能运行时自检失败 runtime=" + key, failure);
                return new Probe(key, false, "无法核实运行时或隔离权限");
            }
        });
    }

    /** 仅根据内置探针的已知信号归类，禁止向页面或应用日志转发原始错误输出。 */
    static String failureReason(String type, WindowsSandbox.Exit exit, byte[] sample) {
        String reason = "隔离自检未通过";
        if (exit.timedOut()) {
            reason = "隔离自检超时";
        } else if (exit.code() == 0xc0000022) {
            reason = "解释器启动时访问被拒绝";
        } else if ("POWERSHELL".equals(type) && new String(sample, java.nio.charset.StandardCharsets.UTF_16LE)
            .contains("SOFTWARE\\Microsoft\\PowerShell")) {
            reason = "PowerShell 无法读取启动所需的系统注册表";
        } else if ("SHELL".equals(type) && new String(sample, UTF_8).contains("NtCreateDirectoryObject(")
            && new String(sample, UTF_8).contains("0xC0000022")) {
            reason = "Shell 的 MSYS 运行时无权创建系统命名对象";
        }
        return reason + "，解释器退出码 " + exit.code();
    }

    synchronized Runtime runtime(String script) {
        String type = switch (script.substring(script.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT)) {
            case "py" -> "PYTHON";
            case "ps1" -> "POWERSHELL";
            case "sh", "bash" -> "SHELL";
            default -> throw unavailable();
        };
        Probe check = probe(type);
        Path path = locate(type);
        if (path == null) {
            throw unavailable();
        }
        if (!check.available()) {
            throw new ApiException(409, "SKILL_ISOLATION_UNAVAILABLE", check.reason());
        }
        try {
            Runtime current = snapshot(type, path, null);
            if (!current.equals(checked.get(type))) {
                probes.remove(type);
                if (!probe(type).available() || !current.equals(checked.get(type))) {
                    throw new ApiException(409, "SKILL_ISOLATION_UNAVAILABLE", "现有解释器未通过本次隔离自检");
                }
            }
            return current;
        } catch (ApiException error) {
            throw error;
        } catch (IOException | RuntimeException failure) {
            var error = unavailable();
            error.initCause(failure);
            throw error;
        }
    }

    private static ApiException unavailable() {
        return new ApiException(409, "SKILL_RUNTIME_UNAVAILABLE", "未找到可核验的解释器及本地依赖");
    }

    /** 不经 shell、文件关联、WindowsApps 别名或 WSL 查找程序，拒绝相对 PATH 和工作目录。 */
    private Path locate(String type) {
        if (!Platform.isWindows()) {
            return null;
        }
        if ("POWERSHELL".equals(type)) {
            Path file = Path.of(System.getenv("SystemRoot"), "System32/WindowsPowerShell/v1.0/powershell.exe");
            return Files.isRegularFile(file, NOFOLLOW_LINKS) ? file : null;
        }
        // Windows 进程环境通常保存为 Path。直接按名查询才会使用系统不区分大小写的规则。
        String search = System.getenv("PATH");
        if (search == null) {
            return null;
        }
        for (String item : search.split(File.pathSeparator)) {
            Path dir;
            try {
                dir = Path.of(item);
            } catch (java.nio.file.InvalidPathException ignored) {
                continue;
            }
            if (!dir.isAbsolute() || dir.startsWith(data) || dir.toString().startsWith("\\\\")
                || dir.toString().toLowerCase(Locale.ROOT).contains("windowsapps")) {
                continue;
            }
            // 在检查可执行文件是否存在之前排除映射网络盘，避免探测触发宿主凭据访问。
            try {
                SkillFiles.local(dir);
            } catch (ApiException unavailable) {
                continue;
            }
            Path file = dir.resolve("python.exe");
            if ("SHELL".equals(type)) {
                // 只支持原生 Git for Windows 的 bash，外部命令由令牌和 Job 双重禁止。
                file = dir.resolve("bash.exe");
                if (!Files.isRegularFile(dir.resolve("msys-2.0.dll"), NOFOLLOW_LINKS)) {
                    if (!Files.isRegularFile(dir.resolve("git.exe"), NOFOLLOW_LINKS) || dir.getParent() == null) {
                        continue;
                    }
                    file = dir.getParent().resolve("usr/bin/bash.exe");
                }
            }
            if (Files.isRegularFile(file, NOFOLLOW_LINKS)) {
                return file;
            }
        }
        return null;
    }

    /** 运行时与技能分开校验。Python 只复制标准库，不复制用户包、启动定制和凭据。 */
    private static Runtime snapshot(String type, Path exe, Path target) throws IOException {
        try (var guard = new SkillFiles()) {
            guard.directory(exe.getParent(), false);
            return snapshot(type, exe, target, guard);
        }
    }

    private static Runtime snapshot(String type, Path exe, Path target, SkillFiles guard) throws IOException {
        Path root = exe.getParent();
        var approved = new TreeMap<String, Path>();
        approved.put(exe.getFileName().toString(), exe);
        String python = null;
        if ("PYTHON".equals(type)) {
            try (var files = Files.newDirectoryStream(root, "*.dll")) {
                for (Path file : files) {
                    String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
                    if (name.matches("python3\\d{1,2}\\.dll")) {
                        if (python != null) {
                            throw unavailable();
                        }
                        python = name.substring(0, name.length() - 4);
                    } else if (!Set.of("python3.dll", "vcruntime140.dll", "vcruntime140_1.dll").contains(name)) {
                        continue;
                    }
                    approved.put(name, file);
                }
            }
            if (python == null) {
                throw unavailable();
            }
            for (String folder : List.of("DLLs", "Lib")) {
                libraries(root.resolve(folder), folder, approved, guard);
            }
        } else if ("SHELL".equals(type)) {
            for (String file : List.of("msys-2.0.dll", "msys-intl-8.dll", "msys-iconv-2.dll",
                "msys-readline8.dll", "msys-ncursesw6.dll")) {
                if (Files.exists(root.resolve(file), NOFOLLOW_LINKS)) {
                    approved.put(file, root.resolve(file));
                }
            }
        }
        var manifest = new StringBuilder();
        for (var entry : approved.entrySet()) {
            Path file = entry.getValue();
            if (SkillFiles.redirected(file) || !file.toRealPath().equals(file) || !Files.isRegularFile(file, NOFOLLOW_LINKS)
                || Files.size(file) > 64L * 1024 * 1024) {
                throw unavailable();
            }
            byte[] bytes;
            try (var handle = new SkillFiles()) {
                // 系统 PowerShell 保持在受保护的系统位置。复制到暂存区的第三方运行时不接受硬链接。
                if (!"POWERSHELL".equals(type)) {
                    handle.pin(file, false);
                }
                try (var input = Files.newInputStream(file, NOFOLLOW_LINKS)) {
                    bytes = input.readNBytes(64 * 1024 * 1024 + 1);
                    if (bytes.length > 64 * 1024 * 1024) {
                        throw unavailable();
                    }
                }
            }
            manifest.append(entry.getKey()).append('\0').append(ArtifactService.digest(bytes)).append('\n');
            if (target != null && !"POWERSHELL".equals(type)) {
                Path copy = target.resolve(entry.getKey());
                Files.createDirectories(copy.getParent());
                Files.write(copy, bytes, java.nio.file.StandardOpenOption.CREATE_NEW);
            }
        }
        if (target != null && python != null) {
            Files.writeString(target.resolve(python + "._pth"), "Lib\nDLLs\n../skill/scripts\n",
                java.nio.file.StandardOpenOption.CREATE_NEW);
        }
        return new Runtime(type, exe, ArtifactService.digest(manifest.toString().getBytes(UTF_8)));
    }

    private static void libraries(Path dir, String relative, Map<String, Path> files, SkillFiles guard) throws IOException {
        guard.pin(dir, true);
        try (var children = Files.newDirectoryStream(dir)) {
            for (Path child : children) {
                String name = child.getFileName().toString();
                if (Set.of("__pycache__", "site-packages", "test", "tests", "ensurepip", "idlelib", "turtledemo",
                    "sitecustomize.py", "usercustomize.py").contains(name.toLowerCase(Locale.ROOT))) {
                    continue;
                }
                if (Files.isDirectory(child, NOFOLLOW_LINKS)) {
                    libraries(child, relative + "/" + name, files, guard);
                } else if (name.endsWith(".py") || name.endsWith(".pyd") || name.endsWith(".dll")) {
                    files.put(relative + "/" + name, child);
                }
            }
        }
    }

    /** 启动前重新生成独立的运行时副本并比对摘要，技能版本和输入在进程创建前全部变为只读。 */
    WindowsSandbox.Exit execute(Path root, Runtime runtime, Map<String, byte[]> skill, Map<String, byte[]> inputs,
                                String path, List<String> args, int timeout, BooleanSupplier stop,
                                Consumer<byte[]> output) throws IOException {
        Path work = Files.createDirectory(root.resolve("work"));
        String identity = SkillFiles.directoryKey(work);
        try (var guard = new SkillFiles(); var box = WindowsSandbox.forScript()) {
            if (!guard.directory(work, false).equals(identity)) {
                throw SkillFiles.changed();
            }
            // 两个只读子目录继承 work 的专用 SID。运行时及 outputs 另设不可继承父级的保护 ACL。
            box.grantScriptDirectory(work, false, false);
            Path tools = Files.createDirectory(work.resolve("runtime"));
            guard.pin(tools, true);
            box.grantScriptDirectory(tools, false, true);
            if (!runtime.equals(snapshot(runtime.type(), runtime.executable(), tools))) {
                throw new ApiException(409, "SKILL_APPROVAL_STALE", "脚本运行时已变化，请重新申请");
            }
            Path pkg = Files.createDirectory(work.resolve("skill"));
            guard.pin(pkg, true);
            copy(pkg, skill);
            Path input = Files.createDirectory(work.resolve("inputs"));
            guard.pin(input, true);
            copy(input, inputs);
            Path out = Files.createDirectory(work.resolve("outputs"));
            box.grantScriptDirectory(out, true, false);
            String os = System.getenv("SystemRoot");
            Map<String, String> env = Map.of("SystemRoot", os, "windir", os, "Path", tools.toString(),
                "TEMP", out.toString(), "TMP", out.toString(), "HOME", out.toString(), "USERPROFILE", out.toString(),
                "LOCALAPPDATA", out.toString(), "APPDATA", out.toString(), "PSModulePath", tools.toString());
            String script = "../skill/" + path;
            var argv = new ArrayList<>(switch (runtime.type()) {
                case "PYTHON" -> List.of(tools.resolve("python.exe").toString(), "-I", "-S", "-B", "-X", "utf8", script);
                case "POWERSHELL" -> List.of(runtime.executable().toString(), "-NoLogo", "-NoProfile",
                    "-NonInteractive", "-File", script);
                case "SHELL" -> List.of(tools.resolve("bash.exe").toString(), "--noprofile", "--norc", script);
                default -> throw unavailable();
            });
            argv.addAll(args);
            var exit = box.execute(out, argv, env, Duration.ofSeconds(timeout), () -> {
                if (stop.getAsBoolean()) {
                    return true;
                }
                // 和取消、超时共用等待时间片。提前终止明显超额的写入，退出后仍须校验最终产出。
                checkOutput(out);
                return false;
            }, output);
            if (!exit.cancelled() && !exit.timedOut() && exit.code() == 0) {
                Files.move(out, root.resolve("outputs"), java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            }
            return exit;
        } finally {
            SkillFiles.erase(work, identity);
        }
    }

    private static void checkOutput(Path out) {
        int count = 0;
        long total = 0;
        try (var files = Files.newDirectoryStream(out)) {
            for (Path file : files) {
                try {
                    var attrs = Files.readAttributes(file, java.nio.file.attribute.BasicFileAttributes.class, NOFOLLOW_LINKS);
                    if (!attrs.isRegularFile() || SkillFiles.redirected(file)) {
                        throw SkillValidator.badPath();
                    }
                    SkillValidator.limit("输出文件数", ++count, SkillValidator.MAX_FILES);
                    total += attrs.size();
                    SkillValidator.limit("输出字节数", total, SkillValidator.MAX_BYTES);
                } catch (java.nio.file.NoSuchFileException removed) {
                    // 运行时已移除的临时文件不计入本次扫描。
                }
            }
        } catch (IOException failure) {
            throw new java.io.UncheckedIOException(failure);
        }
    }

    private static void copy(Path target, Map<String, byte[]> content) throws IOException {
        for (var entry : content.entrySet()) {
            SkillValidator.path(entry.getKey());
            Path file = target.resolve(entry.getKey());
            SkillFiles.directories(file.getParent());
            SkillFiles.create(file, entry.getValue());
        }
    }
}
