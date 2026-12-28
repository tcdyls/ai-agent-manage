-- 角色由 agent_id 表示。公共名称单独建唯一索引，避免 NULL 允许同名重复。
CREATE TABLE skill (
    id TEXT PRIMARY KEY NOT NULL,
    scope TEXT NOT NULL CHECK(scope IN ('PUBLIC','PRIVATE')),
    agent_id TEXT REFERENCES agent(id),
    source TEXT NOT NULL CHECK(source IN ('CREATED','IMPORTED','LINKED','COPIED')),
    name TEXT NOT NULL,
    name_key TEXT NOT NULL,
    description TEXT NOT NULL,
    version INTEGER NOT NULL CHECK(version>0),
    revision INTEGER NOT NULL CHECK(revision>0),
    enabled INTEGER NOT NULL CHECK(enabled IN (0,1)),
    health TEXT NOT NULL CHECK(health IN ('READY','MISSING','REPLACED','INVALID','CONFLICT','UNREADABLE','CLEANUP_PENDING')),
    has_scripts INTEGER NOT NULL,
    created_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL,
    CHECK((scope='PUBLIC')=(agent_id IS NULL))
);
CREATE UNIQUE INDEX skill_public_name ON skill(name_key) WHERE agent_id IS NULL;
CREATE UNIQUE INDEX skill_private_name ON skill(agent_id,name_key) WHERE agent_id IS NOT NULL;
CREATE INDEX skill_owner_updated ON skill(agent_id,updated_at DESC,id);
CREATE INDEX skill_linked_owner ON skill(agent_id,id) WHERE source='LINKED';
CREATE TABLE skill_link (
    skill_id TEXT PRIMARY KEY NOT NULL REFERENCES skill(id) ON DELETE CASCADE,
    root_path TEXT NOT NULL,
    root_key TEXT NOT NULL UNIQUE,
    input_path TEXT NOT NULL,
    last_sync_at INTEGER,
    error_code TEXT
);
-- storage_id 仅引用已验收的整包副本，外部关联路径不得用于读取历史版本。
CREATE TABLE skill_version (
    skill_id TEXT NOT NULL REFERENCES skill(id) ON DELETE CASCADE,
    version INTEGER NOT NULL CHECK(version>0),
    created_at INTEGER NOT NULL,
    origin TEXT NOT NULL,
    actor TEXT NOT NULL,
    summary TEXT NOT NULL,
    task_id TEXT REFERENCES task(id),
    restored_from INTEGER,
    sha256 TEXT NOT NULL,
    storage_id TEXT NOT NULL UNIQUE,
    directory_key TEXT NOT NULL,
    PRIMARY KEY(skill_id,version)
);
CREATE TABLE skill_version_file (
    skill_id TEXT NOT NULL,
    version INTEGER NOT NULL,
    path TEXT NOT NULL,
    kind TEXT NOT NULL,
    size_bytes INTEGER NOT NULL,
    sha256 TEXT NOT NULL,
    editable INTEGER NOT NULL,
    media_type TEXT NOT NULL,
    PRIMARY KEY(skill_id,version,path),
    FOREIGN KEY(skill_id,version) REFERENCES skill_version(skill_id,version) ON DELETE CASCADE
);
-- FOLLOW 为无偏好，删除该行即可。重新创建同名技能绝不沿用旧 ID 的偏好。
CREATE TABLE skill_preference (
    agent_id TEXT NOT NULL REFERENCES agent(id),
    skill_id TEXT NOT NULL REFERENCES skill(id) ON DELETE CASCADE,
    preference TEXT NOT NULL CHECK(preference IN ('FOLLOW','DISABLED')),
    updated_at INTEGER NOT NULL,
    PRIMARY KEY(agent_id,skill_id)
);
CREATE INDEX skill_preference_skill ON skill_preference(skill_id,agent_id);
-- 保留操作收据和最小审计信息，清理实体后仍可核对操作结果。
CREATE TABLE skill_operation (
    id TEXT PRIMARY KEY NOT NULL,
    preview_id TEXT UNIQUE,
    action TEXT NOT NULL,
    scope TEXT NOT NULL,
    agent_id TEXT REFERENCES agent(id),
    skill_id TEXT,
    name TEXT,
    before_version INTEGER,
    after_version INTEGER,
    actor TEXT NOT NULL,
    status TEXT NOT NULL,
    error_code TEXT,
    created_at INTEGER NOT NULL,
    details TEXT
);
CREATE INDEX skill_operation_owner ON skill_operation(agent_id,created_at DESC,id);
CREATE INDEX skill_operation_item ON skill_operation(skill_id,created_at DESC,id);

-- 只为 P7 新任务创建记录。P6 历史和恢复的旧队列没有记录，绝不据此补选技能。
CREATE TABLE task_skill_context (
    task_id TEXT PRIMARY KEY NOT NULL REFERENCES task(id),
    agent_id TEXT NOT NULL REFERENCES agent(id),
    mode TEXT NOT NULL CHECK(mode IN ('AUTO','EXPLICIT','OFF')),
    state TEXT NOT NULL CHECK(state IN ('NOT_APPLICABLE','PENDING','NO_MATCH','OFF','LOADED','FAILED')),
    round INTEGER NOT NULL DEFAULT 0,
    frozen_at INTEGER,
    error_code TEXT
);
CREATE INDEX task_skill_context_owner ON task_skill_context(agent_id,task_id);
-- 执行前的显式选择、自动选择期间的候选和最终快照均占用相应版本。历史保留最少审计信息。
CREATE TABLE task_skill_snapshot (
    task_id TEXT NOT NULL REFERENCES task_skill_context(task_id) ON DELETE CASCADE,
    skill_id TEXT NOT NULL,
    agent_id TEXT NOT NULL REFERENCES agent(id),
    scope TEXT NOT NULL CHECK(scope IN ('PUBLIC','PRIVATE')),
    name TEXT NOT NULL,
    submitted_version INTEGER,
    version INTEGER NOT NULL,
    trigger TEXT NOT NULL CHECK(trigger IN ('AUTO','PICKER','MENTION','BOTH')),
    position INTEGER NOT NULL,
    sha256 TEXT NOT NULL,
    PRIMARY KEY(task_id,skill_id)
);
CREATE INDEX task_skill_snapshot_dependency ON task_skill_snapshot(skill_id,task_id);
CREATE TABLE task_skill_usage (
    task_id TEXT NOT NULL,
    skill_id TEXT NOT NULL,
    round INTEGER NOT NULL CHECK(round>0),
    status TEXT NOT NULL CHECK(status IN ('LOADED','FAILED')),
    loaded_at INTEGER,
    error_code TEXT,
    references_json TEXT NOT NULL DEFAULT '[]',
    PRIMARY KEY(task_id,round,skill_id),
    FOREIGN KEY(task_id,skill_id) REFERENCES task_skill_snapshot(task_id,skill_id) ON DELETE CASCADE
);
-- dynamicTools 属于 Codex 线程的创建参数，无法在 P6 线程上凭空补注册。
CREATE TABLE skill_thread (
    conversation_id TEXT PRIMARY KEY NOT NULL REFERENCES conversation(id),
    thread_id TEXT NOT NULL UNIQUE
);

-- 脚本只绑定一次审批，删除技能不改变历史任务所使用的版本。
CREATE TABLE skill_execution (
    id TEXT PRIMARY KEY NOT NULL,
    agent_id TEXT NOT NULL REFERENCES agent(id),
    task_id TEXT NOT NULL REFERENCES task(id),
    project_id TEXT REFERENCES project(id),
    approval_id TEXT NOT NULL UNIQUE REFERENCES approval_request(id),
    skill_id TEXT NOT NULL,
    skill_version INTEGER NOT NULL CHECK(skill_version>0),
    status TEXT NOT NULL CHECK(status IN ('QUEUED','RUNNING','CANCELLING','SUCCEEDED','FAILED','CANCELLED','TIMED_OUT','PENDING_REVIEW')),
    created_at INTEGER NOT NULL,
    started_at INTEGER,
    finished_at INTEGER,
    exit_code INTEGER,
    error_code TEXT,
    summary TEXT,
    directory_key TEXT,
    truncated INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX skill_execution_agent ON skill_execution(agent_id,created_at DESC,id);
CREATE INDEX skill_execution_task ON skill_execution(task_id,created_at DESC,id);
CREATE INDEX skill_execution_skill ON skill_execution(skill_id,agent_id,created_at DESC,id);
CREATE INDEX skill_execution_status ON skill_execution(status,agent_id,created_at DESC,id);
CREATE TABLE skill_execution_output (
    id TEXT PRIMARY KEY NOT NULL,
    execution_id TEXT NOT NULL REFERENCES skill_execution(id) ON DELETE CASCADE,
    name TEXT NOT NULL,
    size_bytes INTEGER NOT NULL,
    sha256 TEXT NOT NULL,
    UNIQUE(execution_id,name)
);

-- 审批内容保存在 approval_request，按目标和轮次关联历史。删除技能不得级联删除任务。
CREATE TABLE skill_approval (
    approval_id TEXT PRIMARY KEY NOT NULL REFERENCES approval_request(id),
    skill_id TEXT,
    skill_version INTEGER,
    round INTEGER NOT NULL CHECK(round>0)
);
CREATE INDEX skill_approval_target ON skill_approval(skill_id,approval_id);
CREATE INDEX approval_delivery_type ON approval_request(delivery_type,created_at DESC);
-- 先提交不可用状态和原始清单，文件操作完成后再短事务结算。外部路径不进入清理清单。
CREATE TABLE skill_cleanup (
    id TEXT PRIMARY KEY NOT NULL,
    agent_id TEXT REFERENCES agent(id),
    skill_id TEXT,
    status TEXT NOT NULL CHECK(status IN ('PENDING','COMPLETED','PENDING_REVIEW')),
    impact TEXT NOT NULL,
    created_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL,
    CHECK(agent_id IS NOT NULL OR skill_id IS NOT NULL)
);
CREATE INDEX skill_cleanup_status ON skill_cleanup(status,updated_at DESC);
CREATE INDEX skill_cleanup_owner ON skill_cleanup(agent_id,status);
CREATE TABLE skill_cleanup_item (
    cleanup_id TEXT NOT NULL REFERENCES skill_cleanup(id),
    skill_id TEXT,
    storage_id TEXT NOT NULL,
    directory_key TEXT,
    completed INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY(cleanup_id,storage_id)
);
PRAGMA user_version = 7;
