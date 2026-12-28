package com.agent.manage.skill;

import com.agent.manage.common.ApiException;
import com.agent.manage.skill.SkillValidator.Bundle;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.TreeSet;

import static com.agent.manage.skill.SkillValidator.*;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** 入口允许本地目录别名，关联后的每次访问仍核对原入口、真实路径和卷内身份。 */
final class SkillSources {
    record Root(String input, String path, String key) {}
    record Link(String skillId, String rootPath, String rootKey, String inputPath, Long lastSyncAt, String errorCode) {
        Root root() {
            return new Root(inputPath, rootPath, rootKey);
        }
    }

    private final Path dataDir;

    SkillSources(Path dataDir) {
        this.dataDir = dataDir;
    }

    Root resolve(String input) {
        try {
            if (input == null || input.replace('\\', '/').startsWith("//")) {
                throw badPath();
            }
            Path path = Path.of(input);
            checkPath(path);
            try (var guard = new SkillFiles()) {
                Path real = guard.realDirectory(path);
                checkPath(real);
                return new Root(input, real.toString(), SkillFiles.directoryKey(real));
            }
        } catch (java.nio.file.NoSuchFileException missing) {
            throw new ApiException(409, "SKILL_SOURCE_MISSING", "关联目录不存在");
        } catch (InvalidPathException invalid) {
            throw badPath();
        } catch (IOException | SecurityException failure) {
            throw unreadable(failure);
        }
    }

    /** 只给确切 skills 子目录开例外，不能直接登记用户主目录、账号目录或平台数据目录。 */
    private void checkPath(Path path) {
        SkillFiles.local(path);
        if (overlap(path, dataDir) || Path.of(System.getProperty("user.home")).toAbsolutePath().startsWith(path)) {
            throw denied("私有目录");
        }
        for (int i = 0; i < path.getNameCount(); i++) {
            String part = key(path.getName(i).toString());
            if ((".codex".equals(part) || ".agents".equals(part)) && i + 1 < path.getNameCount()
                && "skills".equals(key(path.getName(i + 1).toString()))) {
                continue;
            }
            path(part);
        }
    }

    static boolean overlap(Path a, Path b) {
        return a.startsWith(b) || b.startsWith(a);
    }

    static ApiException conflict() {
        return new ApiException(409, "SKILL_ROOT_CONFLICT", "目录与已有授权目录相同或互相包含，请改用独立目录或导入副本");
    }

    static List<Root> reservations(JdbcTemplate jdbc, String exclude) {
        return jdbc.query("""
            SELECT root_path,root_key FROM skill_link WHERE skill_id IS NOT ?
            UNION ALL SELECT root_path,root_key FROM project WHERE deleted_at IS NULL
            """, (row, n) -> new Root(null, row.getString(1), row.getString(2)), exclude);
    }

    static void checkLink(List<Root> existing, Root root) {
        for (var item : existing) {
            if (root.key().equals(item.key()) || overlap(Path.of(root.path()), Path.of(item.path()))) {
                throw conflict();
            }
        }
    }

    static ApiException unreadable(Throwable failure) {
        var error = new ApiException(409, "SKILL_SOURCE_UNREADABLE", "技能目录不可读，请检查本地权限和文件状态");
        error.initCause(failure);
        return error;
    }

    /** 单个入口优先，父目录只看直接子目录。超过上限时拒绝整个扫描。 */
    List<String> children(Root root) {
        Path path = Path.of(root.path());
        var result = new ArrayList<String>();
        try (var guard = new SkillFiles()) {
            if (!guard.directory(path, false).equals(root.key())) {
                throw SkillFiles.changed();
            }
            if (Files.exists(path.resolve(ENTRY), NOFOLLOW_LINKS)) {
                return List.of(root.input());
            }
            try (var stream = Files.newDirectoryStream(path)) {
                for (Path child : stream) {
                    if (Files.isDirectory(child, NOFOLLOW_LINKS) || SkillFiles.redirected(child)) {
                        result.add(Path.of(root.input()).resolve(child.getFileName()).toString());
                        limit("扫描项", result.size(), 100);
                    }
                }
            }
            result.sort(String.CASE_INSENSITIVE_ORDER);
            return result;
        } catch (IOException | SecurityException failure) {
            throw unreadable(failure);
        }
    }

    Bundle read(Root root) {
        if (!resolve(root.input()).equals(root)) {
            throw SkillFiles.changed();
        }
        try (var guard = new SkillFiles()) {
            return guard.load(Path.of(root.path()), root.key());
        } catch (IOException | SecurityException failure) {
            throw unreadable(failure);
        }
    }

    /**
     * 多文件改写不可能对宿主编辑器瞬时原子可见。
     * 逐项比较旧字节，失败时只撤销仍与本次写入完全吻合的条目，无法核实时锁定来源。
     */
    void write(Root root, Bundle before, Bundle after) {
        Path dir = Path.of(root.path());
        var applied = new ArrayList<String>();
        try (var guard = new SkillFiles()) {
            if (!guard.directory(dir, false).equals(root.key()) || !read(root).digest().equals(before.digest())) {
                throw SkillFiles.changed();
            }
            var names = new TreeSet<>(before.bytes().keySet());
            names.addAll(after.bytes().keySet());
            try {
                // 先删除旧名字，确保 Windows 大小写改名和文件改成目录时新文件不会与旧项冲突。
                var sorted = names.stream().sorted(java.util.Comparator.comparing(name -> after.bytes().containsKey(name))).toList();
                for (String name : sorted) {
                    byte[] left = before.bytes().get(name), right = after.bytes().get(name);
                    if (!Arrays.equals(left, right)) {
                        SkillFiles.replace(dir, name, left, right);
                        applied.add(name);
                    }
                }
                if (!read(root).digest().equals(after.digest())) {
                    throw SkillFiles.changed();
                }
            } catch (IOException | RuntimeException failure) {
                try {
                    Collections.reverse(applied);
                    for (String name : applied) {
                        SkillFiles.replace(dir, name, after.bytes().get(name), before.bytes().get(name));
                    }
                    if (!read(root).digest().equals(before.digest())) {
                        throw SkillFiles.changed();
                    }
                } catch (IOException | RuntimeException rollback) {
                    failure.addSuppressed(rollback);
                    var error = new ApiException(409, "SKILL_WRITE_UNCERTAIN", "原件状态未核实，请人工检查并重新关联");
                    error.initCause(failure);
                    throw error;
                }
                throw failure;
            }
        } catch (IOException | SecurityException failure) {
            throw unreadable(failure);
        }
    }
}
