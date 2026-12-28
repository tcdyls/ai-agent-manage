package com.agent.manage.project;

import com.agent.manage.common.ApiException;
import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.WinNT;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.CREATE_NEW;

/** 预览和执行共用同一份文件选择与摘要规则。执行时直接散列写入副本的字节，不再回读原项目。 */
final class MavenInputs {
    private static final Set<String> EXCLUDED = Set.of(".mvn", "mvnw", "mvnw.cmd", "mvnw.bat");
    private static final int MAX_FILES = 20_000;
    private static final long MAX_BYTES = 1024L * 1024 * 1024;
    private final MessageDigest hash;
    private final BooleanSupplier cancelled;
    private int entries;
    private long bytes;
    private boolean pom;

    MavenInputs(BooleanSupplier cancelled) {
        this.cancelled = cancelled;
        try {
            hash = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 项目副本沿用项目文件读取的目录身份、硬链接、路径、内容和敏感信息校验。 */
    String project(ProjectService projects, String id, Path root, Path work, boolean version) throws IOException {
        if (!version) {
            walk(root, "", relative -> ProjectFiles.allowed(relative) && !EXCLUDED.contains(
                Path.of(relative).getFileName().toString().toLowerCase(Locale.ROOT)), (file, relative) -> {
                byte[] text = projects.read(id, relative).getBytes(UTF_8);
                header(relative, text.length);
                hash.update(text);
                if (work != null) {
                    Path target = work.resolve(relative);
                    Files.createDirectories(target.getParent());
                    Files.write(target, text, CREATE_NEW);
                }
                if ("pom.xml".equalsIgnoreCase(relative)) {
                    pom = true;
                }
            });
            if (!pom) {
                throw new ApiException(409, "COMMAND_UNAVAILABLE", "需要项目根目录内可读取的 pom.xml");
            }
        }
        return HexFormat.of().formatHex(hash.digest());
    }

    /** 只复制 JDK 运行文件、Maven 启动类及预置离线依赖，排除用户配置、仓库元数据和扩展。 */
    String runtime(Path jdk, Path maven, Path repository, Path destination, boolean version) throws IOException {
        hash.update((jdk + "\0" + maven + "\0").getBytes(UTF_8));
        for (String sub : List.of("bin", "lib", "conf")) {
            copy(jdk.resolve(sub), destination, "jdk/" + sub, name -> !"src.zip".equalsIgnoreCase(name));
        }
        copy(maven.resolve("boot"), destination, "maven/boot", name -> name.endsWith(".jar"));
        copy(maven.resolve("lib"), destination, "maven/lib",
            name -> name.endsWith(".jar") && !name.contains("/"));
        copy(maven.resolve("bin"), destination, "maven/bin", name -> "m2.conf".equals(name));
        copy(maven.resolve("conf/logging"), destination, "maven/conf/logging",
            name -> "simplelogger.properties".equals(name));
        if (!version && Files.exists(repository, NOFOLLOW_LINKS)) {
            copy(repository, destination, "repo", name -> name.endsWith(".jar") || name.endsWith(".pom"));
        }
        return HexFormat.of().formatHex(hash.digest());
    }

    private void copy(Path source, Path destination, String base, Predicate<String> include) throws IOException {
        walk(source, "", name -> true, (file, name) -> {
            if (include.test(name)) {
                String relative = base + "/" + name;
                long size = Files.size(file);
                header(relative, size);
                Path target = destination == null ? null : destination.resolve(relative);
                if (target != null) {
                    Files.createDirectories(target.getParent());
                }
                try (InputStream input = Files.newInputStream(file, NOFOLLOW_LINKS);
                     var stream = new DigestOutputStream(target == null ? OutputStream.nullOutputStream()
                         : Files.newOutputStream(target, CREATE_NEW), hash)) {
                    if (input.transferTo(stream) != size) {
                        throw new IOException("构建工具或离线仓库已变化");
                    }
                }
            }
        });
    }

    /** 路径和长度均参与摘要，避免同内容重命名或不同文件分块复用旧审批。 */
    private void header(String relative, long length) {
        bytes += length;
        if (bytes > MAX_BYTES) {
            throw new ApiException(409, "COMMAND_UNAVAILABLE", "构建输入超过 1 GiB");
        }
        hash.update((relative + "\0" + length + "\0").getBytes(UTF_8));
    }

    static void directory(Path path) throws IOException {
        if (!path.isAbsolute() || !path.equals(path.toRealPath()) || !Files.isDirectory(path, NOFOLLOW_LINKS)) {
            throw new IOException("构建目录无效");
        }
        checkLink(path);
    }

    private static void checkLink(Path path) throws IOException {
        int attrs = Kernel32.INSTANCE.GetFileAttributes(path.toString());
        if ((attrs & WinNT.FILE_ATTRIBUTE_REPARSE_POINT) != 0) {
            throw new IOException("构建输入不可访问或含有重定向路径");
        }
    }

    @FunctionalInterface
    private interface FileReader {
        void accept(Path file, String relative) throws IOException;
    }

    /** 按路径稳定排序，先拒绝联接点再进入子目录，不跟随项目中的重解析点。 */
    private void walk(Path dir, String prefix, Predicate<String> include, FileReader read) throws IOException {
        // 子目录在进入递归前已逐层拒绝重解析点，避免为仓库的每一层反复解析全部祖先。
        if (prefix.isEmpty()) {
            directory(dir);
        }
        List<Path> children;
        try (var stream = Files.list(dir)) {
            children = stream.limit(MAX_FILES + 1).sorted(Comparator.naturalOrder()).toList();
        }
        entries += children.size();
        if (entries > MAX_FILES) {
            throw new ApiException(409, "COMMAND_UNAVAILABLE", "构建输入超过文件数量限制");
        }
        for (Path child : children) {
            if (cancelled.getAsBoolean()) {
                throw new ApiException(409, "COMMAND_CANCELLED", "已取消构建");
            }
            String name = prefix + child.getFileName();
            if (!include.test(name)) {
                continue;
            }
            checkLink(child);
            if (Files.isDirectory(child, NOFOLLOW_LINKS)) {
                walk(child, name + "/", include, read);
            } else if (Files.isRegularFile(child, NOFOLLOW_LINKS)) {
                read.accept(child, name);
            } else {
                throw new IOException("不支持的构建输入类型");
            }
        }
    }
}
