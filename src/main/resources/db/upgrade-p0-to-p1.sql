-- P0 的角色主键限制无法通过 ADD COLUMN 移除。保留 rowid，使旧角色展示顺序不变。
CREATE TABLE agent_p1 (
    id TEXT PRIMARY KEY NOT NULL,
    name TEXT NOT NULL,
    description TEXT NOT NULL,
    prompt TEXT NOT NULL,
    enabled INTEGER NOT NULL DEFAULT 1,
    created_at INTEGER DEFAULT (CAST(strftime('%s','now') || substr(strftime('%f','now'),4,3) AS INTEGER)),
    updated_at INTEGER DEFAULT (CAST(strftime('%s','now') || substr(strftime('%f','now'),4,3) AS INTEGER)),
    deleted_at INTEGER
);
INSERT INTO agent_p1 (rowid, id, name, description, prompt)
SELECT rowid, id, name, description, prompt FROM agent;
DROP TABLE agent;
ALTER TABLE agent_p1 RENAME TO agent;

ALTER TABLE conversation ADD COLUMN archived_at INTEGER;
ALTER TABLE conversation ADD COLUMN updated_at INTEGER;
ALTER TABLE task ADD COLUMN restart_paused INTEGER NOT NULL DEFAULT 0;
ALTER TABLE task ADD COLUMN reviewed_at INTEGER;
ALTER TABLE task ADD COLUMN review_result TEXT;

-- 一次聚合历史活动，避免对每个会话分别扫描消息和任务。
WITH activity AS (
    SELECT id AS conversation_id, created_at AS at FROM conversation
    UNION ALL
    SELECT conversation_id, created_at FROM message
    UNION ALL
    SELECT conversation_id, MAX(created_at, COALESCE(finished_at, created_at)) FROM task
), latest AS (
    SELECT conversation_id, MAX(at) AS last_at FROM activity GROUP BY conversation_id
)
UPDATE conversation AS c SET updated_at = latest.last_at
FROM latest WHERE latest.conversation_id = c.id;
PRAGMA user_version = 1;
