-- 只初始化全新数据库。已有库先检查 user_version，再执行对应的增量迁移。
CREATE TABLE IF NOT EXISTS account_profile (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    host_id TEXT NOT NULL,
    client_id TEXT,
    subject TEXT,
    credential BLOB
);
CREATE TABLE IF NOT EXISTS "agent" (
    id TEXT PRIMARY KEY NOT NULL,
    name TEXT NOT NULL,
    description TEXT NOT NULL,
    prompt TEXT NOT NULL,
    enabled INTEGER NOT NULL DEFAULT 1,
    created_at INTEGER DEFAULT (CAST(strftime('%s','now') || substr(strftime('%f','now'),4,3) AS INTEGER)),
    updated_at INTEGER DEFAULT (CAST(strftime('%s','now') || substr(strftime('%f','now'),4,3) AS INTEGER)),
    deleted_at INTEGER
);
CREATE TABLE IF NOT EXISTS agent_memory (
    id TEXT PRIMARY KEY NOT NULL,
    agent_id TEXT NOT NULL REFERENCES agent(id),
    kind TEXT NOT NULL CHECK (kind IN ('PREFERENCE', 'DECISION')),
    content TEXT NOT NULL,
    created_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS conversation (
    id TEXT PRIMARY KEY NOT NULL,
    agent_id TEXT NOT NULL REFERENCES agent(id),
    title TEXT NOT NULL,
    thread_id TEXT UNIQUE,
    created_at INTEGER NOT NULL,
    archived_at INTEGER,
    updated_at INTEGER,
    UNIQUE (agent_id, id)
);
CREATE TABLE IF NOT EXISTS task (
    id TEXT PRIMARY KEY NOT NULL,
    agent_id TEXT NOT NULL,
    conversation_id TEXT NOT NULL,
    status TEXT NOT NULL CHECK (status IN ('QUEUED','RUNNING','INTERRUPTING','INTERRUPTED',
        'COMPLETED','CANCELLED','FAILED','PENDING_REVIEW')),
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
    FOREIGN KEY (agent_id, conversation_id) REFERENCES conversation(agent_id, id),
    UNIQUE (conversation_id, id)
);
CREATE TABLE IF NOT EXISTS message (
    id INTEGER PRIMARY KEY,
    conversation_id TEXT NOT NULL,
    task_id TEXT NOT NULL,
    role TEXT NOT NULL CHECK (role IN ('USER','ASSISTANT')),
    content TEXT NOT NULL,
    created_at INTEGER NOT NULL,
    FOREIGN KEY (conversation_id, task_id) REFERENCES task(conversation_id, id)
);
INSERT OR IGNORE INTO agent (id, name, description, prompt)
VALUES ('writer','写作助手','写作、润色和内容规划','根据用户给出的读者、风格和大纲撰写或润色文字。'),
       ('designer','设计助手','视觉方案、配色和修图要求','整理视觉设计要求，提供文字方案。只交付文本，不得声称生成或修改了图片。');
PRAGMA user_version = 1;
