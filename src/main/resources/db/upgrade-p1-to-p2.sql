-- 外键只在独立迁移连接中临时关闭。保留主键、rowid、全部历史字段和消息外键。
CREATE TABLE task_p2 (
    id TEXT PRIMARY KEY NOT NULL,
    agent_id TEXT NOT NULL,
    conversation_id TEXT NOT NULL,
    status TEXT NOT NULL CHECK (status IN ('QUEUED','RUNNING','INTERRUPTING','INTERRUPTED',
        'COMPLETED','CANCELLED','FAILED','PENDING_REVIEW','WAITING_APPROVAL','SAVING')),
    turn_id TEXT,
    goal TEXT NOT NULL,
    progress TEXT NOT NULL DEFAULT '',
    error_code TEXT,
    created_at INTEGER NOT NULL,
    started_at INTEGER,
    finished_at INTEGER,
    restart_paused INTEGER NOT NULL DEFAULT 0,
    reviewed_at INTEGER,
    review_result TEXT,
    delivery_type TEXT NOT NULL DEFAULT 'TEXT' CHECK (delivery_type IN ('TEXT','MARKDOWN_FILE','TEXT_FILE')),
    file_name TEXT,
    model_finished_at INTEGER,
    FOREIGN KEY (agent_id, conversation_id) REFERENCES conversation(agent_id, id),
    UNIQUE (conversation_id, id)
);
INSERT INTO task_p2(rowid,id,agent_id,conversation_id,status,turn_id,goal,progress,error_code,
    created_at,started_at,finished_at,restart_paused,reviewed_at,review_result)
SELECT rowid,id,agent_id,conversation_id,status,turn_id,goal,progress,error_code,
    created_at,started_at,finished_at,restart_paused,reviewed_at,review_result FROM task;
DROP TABLE task;
ALTER TABLE task_p2 RENAME TO task;

-- 每次修改范围都保留旧版本，只能按当前版本和精确内容执行。
CREATE TABLE approval_request (
    id TEXT PRIMARY KEY NOT NULL,
    task_id TEXT NOT NULL REFERENCES task(id),
    version INTEGER NOT NULL,
    status TEXT NOT NULL CHECK (status IN ('PENDING','APPROVED','REJECTED','SUPERSEDED','CANCELLED')),
    delivery_type TEXT NOT NULL,
    file_name TEXT NOT NULL,
    content TEXT NOT NULL,
    size_bytes INTEGER NOT NULL,
    sha256 TEXT NOT NULL,
    created_at INTEGER NOT NULL,
    decided_at INTEGER,
    UNIQUE (task_id, version)
);
CREATE TABLE task_artifact (
    id TEXT PRIMARY KEY NOT NULL,
    task_id TEXT NOT NULL UNIQUE REFERENCES task(id),
    approval_id TEXT NOT NULL UNIQUE REFERENCES approval_request(id),
    file_name TEXT NOT NULL,
    size_bytes INTEGER NOT NULL,
    sha256 TEXT NOT NULL,
    created_at INTEGER NOT NULL
);
CREATE TABLE operation_log (
    id INTEGER PRIMARY KEY,
    task_id TEXT NOT NULL REFERENCES task(id),
    approval_id TEXT NOT NULL REFERENCES approval_request(id),
    action TEXT NOT NULL,
    result TEXT NOT NULL,
    created_at INTEGER NOT NULL
);
-- event_key 保证重复回执及恢复流程不会重复投递同一事件。
CREATE TABLE notification (
    id TEXT PRIMARY KEY NOT NULL,
    event_key TEXT NOT NULL UNIQUE,
    type TEXT NOT NULL,
    agent_id TEXT REFERENCES agent(id),
    conversation_id TEXT REFERENCES conversation(id),
    task_id TEXT REFERENCES task(id),
    approval_id TEXT REFERENCES approval_request(id),
    artifact_id TEXT REFERENCES task_artifact(id),
    title TEXT NOT NULL,
    content TEXT NOT NULL,
    created_at INTEGER NOT NULL,
    read_at INTEGER,
    desktop_status TEXT NOT NULL CHECK (desktop_status IN ('DISABLED','PENDING','SUBMITTED','FAILED','UNAVAILABLE'))
);
CREATE TABLE notification_setting (
    id INTEGER PRIMARY KEY CHECK (id=1),
    desktop_enabled INTEGER NOT NULL DEFAULT 0,
    task_completed INTEGER NOT NULL DEFAULT 1,
    task_failed INTEGER NOT NULL DEFAULT 1,
    task_interrupted INTEGER NOT NULL DEFAULT 0,
    approval_required INTEGER NOT NULL DEFAULT 1,
    review_required INTEGER NOT NULL DEFAULT 1,
    auth_required INTEGER NOT NULL DEFAULT 1,
    auth_state TEXT
);
INSERT OR IGNORE INTO notification_setting(id) VALUES (1);
PRAGMA user_version = 2;
