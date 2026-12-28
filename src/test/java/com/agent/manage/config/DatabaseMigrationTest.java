package com.agent.manage.config;

import com.agent.manage.config.DatabaseConfig.DatabaseLock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 仅在 JUnit 临时目录中构造 SQLite 文件，使用与生产一致的驱动、版本脚本和连接池。 */
class DatabaseMigrationTest {
    private final DatabaseConfig config = new DatabaseConfig();
    private PlatformProperties properties;
    private JdbcTemplate fixture;

    @BeforeEach
    void prepare(@TempDir Path dir) throws IOException {
        properties = new PlatformProperties(dir, null, "");
        Path db = Files.createDirectories(dir.resolve("data")).resolve("platform.db");
        fixture = new JdbcTemplate(new DriverManagerDataSource("jdbc:sqlite:" + db + "?foreign_keys=off"));
    }

    @Test
    void upgradesP6WithoutInferringPreviousSkillUsage() throws Exception {
        new ResourceDatabasePopulator(new ClassPathResource("db/schema-p6.sql")).execute(fixture.getDataSource());
        fixture.update("INSERT INTO conversation(id,agent_id,title,created_at) VALUES ('c','writer','P6',1)");
        fixture.update("INSERT INTO task(id,agent_id,conversation_id,status,goal,created_at) VALUES ('t','writer','c','QUEUED','old',2)");
        try (DatabaseLock lock = config.databaseLock(properties); var pool = config.dataSource(lock)) {
            var jdbc = new JdbcTemplate(pool);
            assertEquals(7, jdbc.queryForObject("PRAGMA user_version", Integer.class));
            assertEquals("QUEUED", jdbc.queryForObject("SELECT status FROM task WHERE id='t'", String.class));
            assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM task_skill_context", Integer.class));
            assertTrue(jdbc.queryForList("PRAGMA foreign_key_check").isEmpty());
        }
    }

    @Test
    void upgradesP5WithoutEnqueuingHistoricalCommands() throws Exception {
        new ResourceDatabasePopulator(new ClassPathResource("db/schema-p5.sql")).execute(fixture.getDataSource());
        fixture.update("INSERT INTO conversation(id,agent_id,title,created_at) VALUES ('c','writer','P5',1)");
        try (DatabaseLock lock = config.databaseLock(properties); var pool = config.dataSource(lock)) {
            var jdbc = new JdbcTemplate(pool);
            assertEquals(7, jdbc.queryForObject("PRAGMA user_version", Integer.class));
            assertEquals("P5", jdbc.queryForObject("SELECT title FROM conversation WHERE id='c'", String.class));
            assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM command_execution", Integer.class));
            assertTrue(jdbc.queryForList("PRAGMA foreign_key_check").isEmpty());
        }
    }

    /** 新建只播种一次，关闭后可再次启动，同一时间内第二个进程不能接管数据目录。 */
    @Test
    void createsDefaultsOnlyOnceAndExcludesConcurrentInstances() throws Exception {
        try (DatabaseLock lock = config.databaseLock(properties); var pool = config.dataSource(lock)) {
            assertThrows(IOException.class, () -> config.databaseLock(properties));
            var jdbc = new JdbcTemplate(pool);
            assertEquals(7, jdbc.queryForObject("PRAGMA user_version", Integer.class));
            assertEquals(1, jdbc.queryForObject("PRAGMA foreign_keys", Integer.class));
            assertEquals("wal", jdbc.queryForObject("PRAGMA journal_mode", String.class));
            assertEquals(List.of("writer", "designer"), jdbc.queryForList("SELECT id FROM agent ORDER BY rowid",
                String.class));
            assertEquals(2, jdbc.queryForObject("""
                SELECT COUNT(*) FROM agent WHERE enabled=1 AND deleted_at IS NULL AND created_at=updated_at
                    AND created_at>1000000000000
                """, Integer.class));
            jdbc.update("DELETE FROM agent WHERE id='designer'");
            jdbc.update("UPDATE agent SET name='已改名', enabled=0, deleted_at=99 WHERE id='writer'");
            jdbc.update("INSERT INTO agent(id,name,description,prompt) VALUES ('custom','自定义','','')");
        }
        try (DatabaseLock lock = config.databaseLock(properties); var pool = config.dataSource(lock)) {
            var jdbc = new JdbcTemplate(pool);
            assertEquals(List.of("writer", "custom"), jdbc.queryForList("SELECT id FROM agent ORDER BY rowid",
                String.class));
            assertEquals("已改名", jdbc.queryForObject("""
                SELECT name FROM agent WHERE id='writer' AND enabled=0 AND deleted_at=99
                """, String.class));
        }
    }

    /** 完整升级后检查六张表旧字段、原始 rowid、授权二进制数据、引用约束和新增默认值。 */
    @Test
    void preservesOriginalRecordsAndBackfillsLatestActivity() throws Exception {
        populateLegacy();
        var before = snapshot();
        try (DatabaseLock lock = config.databaseLock(properties); var pool = config.dataSource(lock)) {
            var jdbc = new JdbcTemplate(pool);
            assertEquals(7, jdbc.queryForObject("PRAGMA user_version", Integer.class));
            assertEquals(1, jdbc.queryForObject("PRAGMA foreign_keys", Integer.class));
            assertTrue(jdbc.queryForList("PRAGMA foreign_key_check").isEmpty());
            assertEquals(before, snapshot());
            assertEquals(List.of(80L, 90L, 60L, 50L), jdbc.queryForList("""
                SELECT updated_at FROM conversation WHERE archived_at IS NULL ORDER BY id
                """, Long.class));
            assertEquals(3, jdbc.queryForObject("""
                SELECT COUNT(*) FROM task WHERE restart_paused=0 AND reviewed_at IS NULL AND review_result IS NULL
                """, Integer.class));
            assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM agent WHERE enabled=1 AND deleted_at IS NULL AND created_at=updated_at
                    AND created_at>1000000000000
                """, Integer.class));
            jdbc.update("INSERT INTO agent(id,name,description,prompt) VALUES ('custom','自定义','','')");
            assertThrows(DataAccessException.class, () -> jdbc.update("""
                INSERT INTO task(id,agent_id,conversation_id,status,goal,created_at)
                VALUES ('bad','custom','c1','QUEUED','不允许跨角色关联',100)
                """));
        }
        try (DatabaseLock lock = config.databaseLock(properties); var pool = config.dataSource(lock)) {
            var jdbc = new JdbcTemplate(pool);
            assertEquals(List.of("custom", "writer"), jdbc.queryForList("SELECT id FROM agent ORDER BY id",
                String.class));
            assertEquals(80, jdbc.queryForObject("SELECT updated_at FROM conversation WHERE id='c1'", Integer.class));
        }
    }

    /** 验证 P1 的暂停和核对信息原样迁移，历史任务不会批量产生新提醒。 */
    @Test
    void upgradesP1WithoutReplayingOrNotifyingOldTasks() throws Exception {
        new ResourceDatabasePopulator(new ClassPathResource("db/schema-p1.sql")).execute(fixture.getDataSource());
        fixture.update("INSERT INTO conversation(id,agent_id,title,created_at) VALUES ('c1','writer','旧会话',1)");
        fixture.update("""
            INSERT INTO task(rowid,id,agent_id,conversation_id,status,goal,created_at,restart_paused,reviewed_at,review_result)
            VALUES (18,'paused','writer','c1','QUEUED','旧队列',10,1,NULL,NULL),
                   (23,'done','writer','c1','INTERRUPTED','已核对',20,0,52,'INTERRUPTED')
            """);
        fixture.update("INSERT INTO message VALUES (77,'c1','done','ASSISTANT','保留片段',31)");
        var before = snapshot();
        try (DatabaseLock lock = config.databaseLock(properties); var pool = config.dataSource(lock)) {
            var jdbc = new JdbcTemplate(pool);
            assertEquals(before, snapshot());
            assertEquals(7, jdbc.queryForObject("PRAGMA user_version", Integer.class));
            assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM task WHERE delivery_type='TEXT'", Integer.class));
            assertEquals(1, jdbc.queryForObject("SELECT restart_paused FROM task WHERE id='paused'", Integer.class));
            assertEquals(52, jdbc.queryForObject("SELECT reviewed_at FROM task WHERE review_result='INTERRUPTED'", Integer.class));
            assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM notification", Integer.class));
            assertTrue(jdbc.queryForList("PRAGMA foreign_key_check").isEmpty());
        }
    }

    @Test
    void rollsBackTaskRebuildAndP2TablesOnInvalidP1Message() throws Exception {
        new ResourceDatabasePopulator(new ClassPathResource("db/schema-p1.sql")).execute(fixture.getDataSource());
        fixture.update("INSERT INTO message VALUES (1,'missing','orphan','USER','原有消息',60)");
        var before = snapshot();
        var ddl = fixture.queryForList("SELECT name,sql FROM sqlite_schema ORDER BY name");
        try (DatabaseLock lock = config.databaseLock(properties)) {
            assertThrows(SQLException.class, () -> config.dataSource(lock));
        }
        assertEquals(1, fixture.queryForObject("PRAGMA user_version", Integer.class));
        assertEquals(before, snapshot());
        assertEquals(ddl, fixture.queryForList("SELECT name,sql FROM sqlite_schema ORDER BY name"));
    }

    /** 核对旧审批关联、未读数和任务来源，重复打开不会重新创建提醒。 */
    @Test
    void migratesP2AssociationsExactlyOnce() throws Exception {
        new ResourceDatabasePopulator(new ClassPathResource("db/schema-p2.sql")).execute(fixture.getDataSource());
        fixture.update("INSERT INTO conversation(id,agent_id,title,created_at) VALUES ('chat','writer','旧会话',1)");
        fixture.update("""
            INSERT INTO task(id,agent_id,conversation_id,status,goal,created_at,delivery_type,file_name)
            VALUES ('t','writer','chat','WAITING_APPROVAL','交付',2,'TEXT_FILE','a.txt')
            """);
        fixture.update("""
            INSERT INTO approval_request(id,task_id,version,status,delivery_type,file_name,content,size_bytes,sha256,created_at)
            VALUES ('p','t',1,'PENDING','TEXT_FILE','a.txt','draft',5,'digest',3)
            """);
        fixture.update("""
            INSERT INTO notification(id,event_key,type,agent_id,task_id,approval_id,title,content,created_at,desktop_status)
            VALUES ('n','approval:p','APPROVAL_REQUIRED','writer','t','p','审批','预览',4,'DISABLED')
            """);
        for (int round = 0; round < 2; round++) {
            try (DatabaseLock lock = config.databaseLock(properties); var pool = config.dataSource(lock)) {
                var jdbc = new JdbcTemplate(pool);
                assertEquals(7, jdbc.queryForObject("PRAGMA user_version", Integer.class));
                assertEquals("USER", jdbc.queryForObject("SELECT source_type FROM task", String.class));
                assertEquals(1, jdbc.queryForObject("""
                    SELECT count(*) FROM notification n JOIN approval_request r ON r.id=n.approval_id
                    WHERE n.read_at IS NULL AND r.status='PENDING' AND r.content='draft' AND n.rule_id IS NULL
                    """, Integer.class));
                assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM monitor_rule", Integer.class));
                assertTrue(jdbc.queryForList("PRAGMA foreign_key_check").isEmpty());
            }
        }
    }

    /** 已有无效审批关联时，连同 ALTER TABLE 和版本号一起回滚。 */
    @Test
    void rollsBackP3WhenP2HasBrokenReferences() throws Exception {
        new ResourceDatabasePopulator(new ClassPathResource("db/schema-p2.sql")).execute(fixture.getDataSource());
        fixture.update("""
            INSERT INTO notification(id,event_key,type,task_id,title,content,created_at,desktop_status)
            VALUES ('n','end:missing','TASK_FAILED','missing','失败','原文',1,'DISABLED')
            """);
        var before = fixture.queryForList("SELECT name,sql FROM sqlite_schema ORDER BY name");
        try (DatabaseLock lock = config.databaseLock(properties)) {
            assertThrows(SQLException.class, () -> config.dataSource(lock));
        }
        assertEquals(2, fixture.queryForObject("PRAGMA user_version", Integer.class));
        assertEquals(before, fixture.queryForList("SELECT name,sql FROM sqlite_schema ORDER BY name"));
        assertEquals("原文", fixture.queryForObject("SELECT content FROM notification", String.class));
    }

    /** 保留 P3 来源及历史进度，不把已有任务自动转换为经验或续接。 */
    @Test
    void upgradesP3AndReopensWithoutReplaying() throws Exception {
        new ResourceDatabasePopulator(new ClassPathResource("db/schema-p3.sql")).execute(fixture.getDataSource());
        fixture.update("INSERT INTO conversation(id,agent_id,title,created_at) VALUES ('c','writer','旧会话',1)");
        fixture.update("""
            INSERT INTO task(id,agent_id,conversation_id,status,goal,progress,created_at,source_type,source_id)
            VALUES ('t','writer','c','COMPLETED','旧目标','旧进度',1,'HANDOFF','h')
            """);
        var original = fixture.queryForList("SELECT rowid,* FROM task");
        for (int i = 0; i < 2; i++) {
            try (DatabaseLock lock = config.databaseLock(properties); var pool = config.dataSource(lock)) {
                var jdbc = new JdbcTemplate(pool);
                assertEquals(7, jdbc.queryForObject("PRAGMA user_version", Integer.class));
                var upgraded = jdbc.queryForList("SELECT rowid,* FROM task");
                upgraded.forEach(row -> row.keySet().retainAll(original.getFirst().keySet()));
                assertEquals(original, upgraded);
                assertEquals(0, jdbc.queryForObject("""
                    SELECT (SELECT COUNT(*) FROM agent_experience) + (SELECT COUNT(*) FROM task_checkpoint)
                         + (SELECT COUNT(*) FROM task_continuation)
                    """, Integer.class));
            }
        }
    }

    /** 单独从 V4 升级，历史任务和进度可读，但不推断模型，也不授权任何项目目录。 */
    @Test
    void preservesV4WithoutAssigningProjectOrModel() throws Exception {
        new ResourceDatabasePopulator(new ClassPathResource("db/schema-p4.sql")).execute(fixture.getDataSource());
        fixture.update("INSERT INTO conversation(id,agent_id,title,created_at) VALUES ('c','writer','旧会话',1)");
        fixture.update("""
            INSERT INTO task(id,agent_id,conversation_id,status,goal,created_at)
            VALUES ('t','writer','c','QUEUED','原始目标',1)
            """);
        fixture.update("INSERT INTO task_checkpoint VALUES ('t','已完成','待定','下一步',2)");
        try (DatabaseLock lock = config.databaseLock(properties); var pool = config.dataSource(lock)) {
            var jdbc = new JdbcTemplate(pool);
            assertEquals(7, jdbc.queryForObject("PRAGMA user_version", Integer.class));
            assertEquals("下一步", jdbc.queryForObject("""
                SELECT x.next_step FROM task_checkpoint x JOIN task t ON t.id=x.task_id
                JOIN conversation c ON c.id=t.conversation_id
                WHERE c.project_id IS NULL AND t.project_id IS NULL AND t.model IS NULL
                    AND t.reasoning_effort IS NULL AND t.goal='原始目标'
                """, String.class));
            assertTrue(jdbc.queryForList("PRAGMA foreign_key_check").isEmpty());
        }
    }

    @Test
    void rollsBackP4AndVersionOnInvalidP3References() throws Exception {
        new ResourceDatabasePopulator(new ClassPathResource("db/schema-p3.sql")).execute(fixture.getDataSource());
        fixture.update("INSERT INTO agent_memory VALUES('broken','missing','DECISION','原始内容',1,2)");
        var before = fixture.queryForList("SELECT name,sql FROM sqlite_schema ORDER BY name");
        try (DatabaseLock lock = config.databaseLock(properties)) {
            assertThrows(SQLException.class, () -> config.dataSource(lock));
        }
        assertEquals(3, fixture.queryForObject("PRAGMA user_version", Integer.class));
        assertEquals(before, fixture.queryForList("SELECT name,sql FROM sqlite_schema ORDER BY name"));
    }

    /** 对已有未知版本或带有额外结构的数据库必须拒绝写入。 */
    @Test
    void rejectsUnknownVersionsAndUnexpectedColumns() throws Exception {
        populateLegacy();
        var before = snapshot();
        fixture.execute("PRAGMA user_version=9");
        try (DatabaseLock lock = config.databaseLock(properties)) {
            assertThrows(SQLException.class, () -> config.dataSource(lock));
            assertEquals(9, fixture.queryForObject("PRAGMA user_version", Integer.class));
            fixture.execute("PRAGMA user_version=0");
            fixture.execute("ALTER TABLE agent ADD COLUMN extra TEXT");
            fixture.update("UPDATE agent SET extra='不可丢弃'");
            assertThrows(SQLException.class, () -> config.dataSource(lock));
        }
        assertEquals("不可丢弃", fixture.queryForObject("SELECT extra FROM agent", String.class));
        assertEquals(before, snapshot());
        assertEquals(0, fixture.queryForObject("PRAGMA user_version", Integer.class));
    }

    /** 在全部 DDL 已执行后的外键核对阶段故意失败，确认表、数据和版本号一起回滚。 */
    @Test
    void rollsBackDdlAndUserVersionIfForeignKeyCheckFails() throws Exception {
        populateLegacy();
        fixture.update("UPDATE agent_memory SET agent_id='missing'");
        var before = snapshot();
        var ddl = fixture.queryForList("SELECT name, sql FROM sqlite_schema ORDER BY name");
        try (DatabaseLock lock = config.databaseLock(properties)) {
            var error = assertThrows(SQLException.class, () -> config.dataSource(lock));
            assertTrue(error.getMessage().contains("无效的关联记录"));
        }
        assertEquals(0, fixture.queryForObject("PRAGMA user_version", Integer.class));
        assertEquals(before, snapshot());
        assertEquals(ddl, fixture.queryForList("SELECT name, sql FROM sqlite_schema ORDER BY name"));
    }

    /** 历史会话分别以消息、任务结束、任务创建、会话创建作为最后时间。 */
    private void populateLegacy() {
        new ResourceDatabasePopulator(new ClassPathResource("db/schema-p0.sql")).execute(fixture.getDataSource());
        fixture.update("INSERT INTO account_profile VALUES (1,'host','client','subject',X'0001FF00')");
        fixture.update("DELETE FROM agent WHERE id='designer'");
        fixture.update("UPDATE agent SET rowid=7, name='自定义写手', prompt='保留设定' WHERE id='writer'");
        fixture.update("INSERT INTO agent_memory VALUES ('m','writer','DECISION','保留记忆',1,2)");
        fixture.update("""
            INSERT INTO conversation VALUES ('c1','writer','会话1','thread-1',10), ('c2','writer','会话2',NULL,20),
                ('c3','writer','会话3',NULL,30), ('c4','writer','会话4',NULL,50)
            """);
        fixture.update("""
            INSERT INTO task VALUES ('t1','writer','c1','RUNNING','turn1','目标1','进度1',NULL,20,30,NULL),
                ('t2','writer','c2','FAILED','turn2','目标2','进度2','ERR',30,40,90),
                ('t3','writer','c3','QUEUED',NULL,'目标3','',NULL,60,NULL,NULL)
            """);
        fixture.update("INSERT INTO message VALUES (42,'c1','t1','USER','问题',40),(57,'c1','t1','ASSISTANT','回答',80)");
    }

    /** 使用 P0 明确列名比较内容，BLOB 按字节转十六进制，避免数组引用比较。 */
    private List<List<Map<String, Object>>> snapshot() {
        return List.of(
            fixture.queryForList("SELECT id,host_id,client_id,subject,hex(credential) FROM account_profile"),
            fixture.queryForList("SELECT rowid,id,name,description,prompt FROM agent ORDER BY rowid"),
            fixture.queryForList("SELECT rowid,id,agent_id,kind,content,created_at,updated_at FROM agent_memory"),
            fixture.queryForList("SELECT rowid,id,agent_id,title,thread_id,created_at FROM conversation ORDER BY id"),
            fixture.queryForList("""
                SELECT rowid,id,agent_id,conversation_id,status,turn_id,goal,progress,error_code,created_at,started_at,
                    finished_at FROM task ORDER BY id
                """),
            fixture.queryForList("SELECT id,conversation_id,task_id,role,content,created_at FROM message ORDER BY id"));
    }
}
