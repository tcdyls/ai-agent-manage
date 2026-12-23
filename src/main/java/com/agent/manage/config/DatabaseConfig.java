package com.agent.manage.config;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.sqlite.SQLiteConfig;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.SQLException;

/** 单文件存储，短事务串行写，模型等待期间不持有数据库连接。 */
@Configuration
public class DatabaseConfig {
    /** 锁覆盖迁移、任务恢复及运行期。连接池销毁后 Spring 再关闭持锁通道。 */
    record DatabaseLock(Path file, FileChannel channel) implements AutoCloseable {
        @Override
        public void close() throws IOException {
            // 通道关闭会释放文件锁，保留空锁文件以免删除重建时出现竞争。
            channel.close();
        }
    }

    /** 同一数据目录只允许一个平台实例，避免新进程将正在执行的任务判为异常中断。 */
    @Bean(destroyMethod = "close")
    DatabaseLock databaseLock(PlatformProperties properties) throws IOException {
        Path dir = Files.createDirectories(properties.dataDir().resolve("data").toAbsolutePath());
        var channel = FileChannel.open(dir.resolve("platform.lock"),
            StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            if (channel.tryLock() == null) {
                throw new IOException("数据目录已被另一平台实例占用");
            }
            return new DatabaseLock(dir.resolve("platform.db"), channel);
        } catch (OverlappingFileLockException ex) {
            channel.close();
            throw new IOException("同一数据目录不能重复启动平台", ex);
        } catch (IOException | RuntimeException ex) {
            channel.close();
            throw ex;
        }
    }

    /** 在任何业务连接可用之前完成版本核对和迁移，业务连接始终开启外键约束。 */
    @Bean
    HikariDataSource dataSource(DatabaseLock lock) throws SQLException {
        String jdbcUrl = "jdbc:sqlite:" + lock.file();
        DatabaseMigration.initialize(jdbcUrl);
        SQLiteConfig sqlite = new SQLiteConfig();
        sqlite.enforceForeignKeys(true);
        sqlite.setBusyTimeout(5000);
        sqlite.setJournalMode(SQLiteConfig.JournalMode.WAL);
        HikariConfig pool = new HikariConfig();
        pool.setJdbcUrl(jdbcUrl);
        pool.setDataSourceProperties(sqlite.toProperties());
        pool.setMaximumPoolSize(1);
        return new HikariDataSource(pool);
    }
}
