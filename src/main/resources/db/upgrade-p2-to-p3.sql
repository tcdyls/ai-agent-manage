-- 历史任务与通知保留全部字段，旧任务默认为用户主动提交。
ALTER TABLE task ADD COLUMN source_type TEXT NOT NULL DEFAULT 'USER'
    CHECK (source_type IN ('USER','MONITOR','HANDOFF'));
ALTER TABLE task ADD COLUMN source_id TEXT;

CREATE TABLE monitor_rule (
    id TEXT PRIMARY KEY NOT NULL,
    agent_id TEXT NOT NULL REFERENCES agent(id),
    name TEXT NOT NULL,
    target TEXT NOT NULL,
    metric TEXT NOT NULL,
    unit TEXT NOT NULL,
    direction TEXT NOT NULL CHECK(direction IN ('BELOW','ABOVE')),
    warning_threshold REAL NOT NULL,
    critical_threshold REAL NOT NULL,
    recovery_threshold REAL NOT NULL,
    ttl_seconds INTEGER NOT NULL,
    auto_analyze INTEGER NOT NULL DEFAULT 0,
    goal TEXT NOT NULL,
    desktop_enabled INTEGER NOT NULL DEFAULT 0,
    stop_at INTEGER,
    version INTEGER NOT NULL,
    status TEXT NOT NULL CHECK(status IN ('ENABLED','PAUSED','DISABLED','EXPIRED')),
    created_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL,
    deleted_at INTEGER
);
CREATE TABLE monitor_event (
    id TEXT PRIMARY KEY NOT NULL,
    rule_id TEXT NOT NULL REFERENCES monitor_rule(id),
    rule_version INTEGER NOT NULL,
    cycle_id TEXT,
    type TEXT NOT NULL CHECK(type IN ('WARNING','CRITICAL','RECOVERED','STALE')),
    sample_id TEXT,
    value REAL,
    context TEXT NOT NULL,
    observed_at INTEGER,
    received_at INTEGER,
    created_at INTEGER NOT NULL
);
-- 高频样本只更新一条状态记录。只为关键变化写事件，保留有界的去重窗口。
CREATE TABLE monitor_state (
    rule_id TEXT PRIMARY KEY NOT NULL REFERENCES monitor_rule(id),
    state TEXT NOT NULL CHECK(state IN ('WAITING_DATA','NORMAL','WARNING','CRITICAL','STALE')),
    risk_level TEXT,
    cycle_id TEXT,
    current_event_id TEXT REFERENCES monitor_event(id),
    sample_id TEXT,
    value REAL,
    context TEXT NOT NULL DEFAULT '{}',
    observed_at INTEGER,
    received_at INTEGER,
    valid_until INTEGER,
    recent_ids TEXT NOT NULL DEFAULT '[]'
);
CREATE TABLE monitor_advice (
    id TEXT PRIMARY KEY NOT NULL,
    rule_id TEXT NOT NULL REFERENCES monitor_rule(id),
    event_id TEXT NOT NULL REFERENCES monitor_event(id),
    attempt INTEGER NOT NULL,
    task_id TEXT UNIQUE REFERENCES task(id),
    status TEXT NOT NULL CHECK(status IN ('PENDING','GENERATING','VALID','EXPIRED','FAILED','SKIPPED')),
    summary TEXT,
    recommendation TEXT,
    reason TEXT,
    alternative TEXT,
    error_code TEXT,
    created_at INTEGER NOT NULL,
    started_at INTEGER,
    finished_at INTEGER,
    expired_at INTEGER,
    UNIQUE(event_id,attempt)
);
-- 预览在内存中过期。持久化的交接 ID 是已确认授权的幂等凭据。
CREATE TABLE task_handoff (
    id TEXT PRIMARY KEY NOT NULL,
    source_task_id TEXT NOT NULL REFERENCES task(id),
    target_task_id TEXT NOT NULL UNIQUE REFERENCES task(id),
    artifact_id TEXT REFERENCES task_artifact(id),
    content TEXT NOT NULL,
    sha256 TEXT NOT NULL,
    delivery_type TEXT NOT NULL CHECK (delivery_type IN ('TEXT','MARKDOWN_FILE','TEXT_FILE')),
    file_name TEXT,
    created_at INTEGER NOT NULL,
    confirmed_at INTEGER NOT NULL,
    CHECK (source_task_id <> target_task_id)
);
ALTER TABLE notification ADD COLUMN rule_id TEXT REFERENCES monitor_rule(id);
ALTER TABLE notification ADD COLUMN event_id TEXT REFERENCES monitor_event(id);
ALTER TABLE notification ADD COLUMN advice_id TEXT REFERENCES monitor_advice(id);
ALTER TABLE notification ADD COLUMN handoff_id TEXT REFERENCES task_handoff(id);
PRAGMA user_version = 3;
