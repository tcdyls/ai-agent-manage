-- P0 单用户。只在空库建表，重启不重置已修改的资料或已绑定的会话。
CREATE TABLE IF NOT EXISTS account_profile (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    host_id TEXT NOT NULL,
    client_id TEXT,
    subject TEXT,
    credential BLOB
);
CREATE TABLE IF NOT EXISTS agent (
    id TEXT PRIMARY KEY NOT NULL CHECK (id IN ('writer', 'designer')),
    name TEXT NOT NULL,
    description TEXT NOT NULL,
    prompt TEXT NOT NULL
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
INSERT OR IGNORE INTO agent VALUES ('writer','写作助手','写作、润色和内容规划','根据用户给出的读者、风格和大纲撰写或润色文字。');
INSERT OR IGNORE INTO agent VALUES ('designer','设计助手','视觉方案、配色和修图要求','整理视觉设计要求，提供文字方案。只交付文本，不得声称生成或修改了图片。');
