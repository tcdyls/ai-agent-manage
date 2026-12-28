package com.agent.manage.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.sqlite.SQLiteConfig;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;

/** P0 使用 SQLite 默认版本 0，与空库共用版本号，必须先核对完整结构再决定是否升级。 */
final class DatabaseMigration {
    private static final Logger LOG = LoggerFactory.getLogger(DatabaseMigration.class);
    private static final int CURRENT_VERSION = 7;
    private static final String CURRENT_SCHEMA = "db/schema.sql";

    private DatabaseMigration() {
    }

    /** 仅迁移专用连接暂时关闭外键，避免重建 agent 时触发引用动作；提交前检查所有外键。 */
    static void initialize(String jdbcUrl) throws SQLException {
        SQLiteConfig config = new SQLiteConfig();
        config.enforceForeignKeys(false);
        config.setBusyTimeout(5000);
        config.setTransactionMode(SQLiteConfig.TransactionMode.IMMEDIATE);
        try (Connection connection = DriverManager.getConnection(jdbcUrl, config.toProperties())) {
            connection.setAutoCommit(false);
            try {
                int original = version(connection);
                if (original == CURRENT_VERSION) {
                    checkStructure(connection, CURRENT_SCHEMA);
                    connection.commit();
                    return;
                }
                if (original < 0 || original > CURRENT_VERSION) {
                    throw new SQLException("不支持的本地数据库版本 " + original + "，已停止启动");
                }
                boolean empty = original == 0 && structure(connection).isEmpty();
                if (empty) {
                    execute(connection, CURRENT_SCHEMA);
                } else {
                    if (original == 0) {
                        checkStructure(connection, "db/schema-p0.sql");
                        execute(connection, "db/upgrade-p0-to-p1.sql");
                    }
                    if (original <= 1) {
                        checkStructure(connection, "db/schema-p1.sql");
                        execute(connection, "db/upgrade-p1-to-p2.sql");
                    }
                    if (original <= 2) {
                        checkStructure(connection, "db/schema-p2.sql");
                        execute(connection, "db/upgrade-p2-to-p3.sql");
                    }
                    if (original <= 3) {
                        checkStructure(connection, "db/schema-p3.sql");
                        execute(connection, "db/upgrade-p3-to-p4.sql");
                    }
                    if (original <= 4) {
                        checkStructure(connection, "db/schema-p4.sql");
                        execute(connection, "db/upgrade-p4-to-p5.sql");
                    }
                    if (original <= 5) {
                        checkStructure(connection, "db/schema-p5.sql");
                        execute(connection, "db/upgrade-p5-to-p6.sql");
                    }
                    checkStructure(connection, "db/schema-p6.sql");
                    execute(connection, "db/upgrade-p6-to-p7.sql");
                }
                checkStructure(connection, CURRENT_SCHEMA);
                if (version(connection) != CURRENT_VERSION) {
                    throw new SQLException("数据库目标版本写入失败");
                }
                try (var statement = connection.createStatement();
                     var errors = statement.executeQuery("PRAGMA foreign_key_check")) {
                    if (errors.next()) {
                        throw new SQLException("数据库存在无效的关联记录，已中止迁移");
                    }
                }
                connection.commit();
                LOG.info("本地数据库{}完成 version={}", empty ? "初始化" : "升级", CURRENT_VERSION);
            } catch (SQLException | RuntimeException failure) {
                try {
                    connection.rollback();
                } catch (SQLException rollback) {
                    failure.addSuppressed(rollback);
                }
                throw failure;
            }
        }
    }

    /** 读取 SQLite 原生版本标记，不新增业务表。 */
    private static int version(Connection connection) throws SQLException {
        try (var statement = connection.createStatement(); var rows = statement.executeQuery("PRAGMA user_version")) {
            rows.next();
            return rows.getInt(1);
        }
    }

    /** 使用同一驱动解析随版本冻结的 DDL，避免单独维护一套可能漂移的字段及约束清单。 */
    private static void checkStructure(Connection connection, String schema) throws SQLException {
        try (Connection reference = DriverManager.getConnection("jdbc:sqlite::memory:")) {
            execute(reference, schema);
            if (!structure(reference).equals(structure(connection))) {
                throw new SQLException("数据库结构与声明版本不符，禁止自动修改");
            }
        }
    }

    /** 核对所有用户对象，避免重建表时静默丢弃未识别的约束、触发器或索引。 */
    private static Map<String, String> structure(Connection connection) throws SQLException {
        var definitions = new HashMap<String, String>();
        try (var statement = connection.createStatement();
             var rows = statement.executeQuery("""
                 SELECT type, name, sql FROM sqlite_schema WHERE name NOT GLOB 'sqlite_*'
                 """)) {
            while (rows.next()) {
                definitions.put(rows.getString("type") + ":" + rows.getString("name"),
                    rows.getString("sql").replaceAll("\\s+", " ").strip());
            }
        }
        return definitions;
    }

    /** 使用外层事务的连接执行脚本，版本标记、数据和表结构一起提交或回滚。 */
    private static void execute(Connection connection, String path) {
        var script = new ResourceDatabasePopulator(new ClassPathResource(path));
        script.setSqlScriptEncoding(StandardCharsets.UTF_8.name());
        script.populate(connection);
    }
}
