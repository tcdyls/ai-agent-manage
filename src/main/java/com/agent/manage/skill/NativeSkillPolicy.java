package com.agent.manage.skill;

import com.agent.manage.common.ApiException;
import com.agent.manage.common.SafeLog;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/** Codex 的配置写入只能发生在已核验的独立角色目录。持有父目录句柄直至原子写入结束。 */
public final class NativeSkillPolicy {
    private NativeSkillPolicy() {}

    /** 临时进程每次只使用新建目录。异常退出或目录被替换时不复用，也不盲删。 */
    public static MatcherHome temporary(Path parent) {
        try (var guard = new SkillFiles()) {
            guard.directory(parent, true);
            Path path = Files.createTempDirectory(parent, "match-");
            return new MatcherHome(path, guard.directory(path, false));
        } catch (IOException error) {
            throw SkillVersions.storage(error);
        }
    }

    public record MatcherHome(Path path, String key) implements AutoCloseable {
        @Override
        public void close() {
            try {
                SkillFiles.erase(path, key);
            } catch (IOException | RuntimeException error) {
                SafeLog.error(LoggerFactory.getLogger(NativeSkillPolicy.class),
                    "临时匹配目录清理失败 id=" + path.getFileName(), error);
            }
        }
    }

    public static void checked(Path home, Runnable action) {
        try (var guard = new SkillFiles()) {
            guard.directory(home, false);
            Path config = home.resolve("config.toml");
            if (!Files.notExists(config, LinkOption.NOFOLLOW_LINKS)) {
                // 配置服务原子替换目标，不能在替换时继续持有旧文件的禁止删除句柄。
                try (var before = new SkillFiles()) {
                    before.pin(config, false);
                }
            }
            action.run();
            if (!Files.notExists(config, LinkOption.NOFOLLOW_LINKS)) {
                guard.pin(config, false);
            }
        } catch (IOException | ApiException error) {
            var unsafe = new ApiException(409, "UNSAFE_THREAD", "无法核对独立 Codex 配置目录或技能隔离状态");
            unsafe.initCause(error);
            throw unsafe;
        }
    }
}
