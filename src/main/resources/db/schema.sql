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
CREATE TABLE IF NOT EXISTS "task" (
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

-- 一项来源任务只维护一份经验。编辑后回到草稿，确认必须绑定本条记录与当前版本。
CREATE TABLE agent_experience (
    id TEXT PRIMARY KEY NOT NULL,
    agent_id TEXT NOT NULL REFERENCES agent(id),
    source_task_id TEXT NOT NULL UNIQUE REFERENCES task(id),
    advice_id TEXT REFERENCES monitor_advice(id),
    adoption TEXT NOT NULL CHECK(adoption IN ('ADOPTED','PARTIALLY_ADOPTED','NOT_ADOPTED')),
    actual_result TEXT NOT NULL,
    conclusion TEXT NOT NULL,
    status TEXT NOT NULL CHECK(status IN ('DRAFT','CONFIRMED')),
    version INTEGER NOT NULL CHECK(version>0),
    created_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL,
    confirmed_at INTEGER,
    CHECK ((status='CONFIRMED')=(confirmed_at IS NOT NULL))
);
-- 每项任务只保留当前结构化进度。目标、旧进度摘要、审批产物按原记录读取。
CREATE TABLE task_checkpoint (
    task_id TEXT PRIMARY KEY NOT NULL REFERENCES task(id),
    completed_steps TEXT NOT NULL,
    pending_decisions TEXT NOT NULL,
    next_step TEXT NOT NULL,
    updated_at INTEGER NOT NULL
);
-- 只有确认成功的预览会进入本表。保留当时授权的材料，后续不引用源会话全文。
CREATE TABLE task_continuation (
    id TEXT PRIMARY KEY NOT NULL,
    source_task_id TEXT NOT NULL REFERENCES task(id),
    target_task_id TEXT NOT NULL UNIQUE REFERENCES task(id),
    artifact_id TEXT REFERENCES task_artifact(id),
    content TEXT NOT NULL,
    sha256 TEXT NOT NULL,
    created_at INTEGER NOT NULL,
    confirmed_at INTEGER NOT NULL,
    CHECK(source_task_id<>target_task_id)
);
PRAGMA user_version = 4;

-- 不设置项目的历史会话仍然使用原文本模式，绝不自动推断源代码目录。
CREATE TABLE project (
    id TEXT PRIMARY KEY NOT NULL,
    name TEXT NOT NULL,
    root_path TEXT NOT NULL,
    root_key TEXT NOT NULL,
    created_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL,
    last_used_at INTEGER,
    deleted_at INTEGER
);
CREATE UNIQUE INDEX project_active_root ON project(root_key) WHERE deleted_at IS NULL;
CREATE TABLE model_setting (
    scope TEXT NOT NULL CHECK(scope IN ('PLATFORM','AGENT','CONVERSATION')),
    owner_id TEXT NOT NULL,
    model TEXT,
    reasoning_effort TEXT,
    PRIMARY KEY(scope,owner_id)
);
ALTER TABLE conversation ADD COLUMN project_id TEXT REFERENCES project(id);
-- 保存提交时的选择，历史任务未知的字段保持空值。
ALTER TABLE task ADD COLUMN project_id TEXT REFERENCES project(id);
ALTER TABLE task ADD COLUMN project_name TEXT;
ALTER TABLE task ADD COLUMN model TEXT;
ALTER TABLE task ADD COLUMN reasoning_effort TEXT;
ALTER TABLE task ADD COLUMN model_source TEXT;
ALTER TABLE task ADD COLUMN reasoning_effort_source TEXT;
ALTER TABLE approval_request ADD COLUMN execution_result TEXT;
PRAGMA user_version = 5;

-- 审批版本是一次性执行的边界。重复审批不会生成新的步骤或命令。
CREATE TABLE task_step (
    task_id TEXT NOT NULL REFERENCES task(id),
    step_no INTEGER NOT NULL,
    approval_id TEXT NOT NULL UNIQUE REFERENCES approval_request(id),
    kind TEXT NOT NULL,
    status TEXT NOT NULL,
    auto_continue INTEGER NOT NULL DEFAULT 0,
    continued INTEGER NOT NULL DEFAULT 0,
    previous_message INTEGER,
    summary TEXT,
    error_code TEXT,
    created_at INTEGER NOT NULL,
    finished_at INTEGER,
    PRIMARY KEY(task_id,step_no)
);
CREATE TABLE command_execution (
    id TEXT PRIMARY KEY NOT NULL,
    project_id TEXT NOT NULL REFERENCES project(id),
    task_id TEXT NOT NULL REFERENCES task(id),
    approval_id TEXT NOT NULL UNIQUE REFERENCES approval_request(id),
    program TEXT NOT NULL,
    operation TEXT NOT NULL,
    status TEXT NOT NULL CHECK(status IN ('QUEUED','RUNNING','CANCELLING','SUCCEEDED','FAILED','TIMED_OUT','CANCELLED','PENDING_REVIEW')),
    created_at INTEGER NOT NULL,
    started_at INTEGER,
    finished_at INTEGER,
    exit_code INTEGER,
    error_code TEXT,
    truncated INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX command_project_created ON command_execution(project_id,created_at DESC);
CREATE INDEX command_task ON command_execution(task_id);
CREATE TABLE project_change_set (
    approval_id TEXT PRIMARY KEY NOT NULL REFERENCES approval_request(id),
    file_count INTEGER NOT NULL,
    created_at INTEGER NOT NULL
);
CREATE TABLE project_change (
    approval_id TEXT NOT NULL REFERENCES approval_request(id),
    position INTEGER NOT NULL,
    path TEXT NOT NULL,
    before_sha256 TEXT,
    after_sha256 TEXT NOT NULL,
    status TEXT NOT NULL,
    error_code TEXT,
    updated_at INTEGER NOT NULL,
    PRIMARY KEY(approval_id,position),
    UNIQUE(approval_id,path)
);
CREATE TABLE model_verification_job (
    id TEXT PRIMARY KEY NOT NULL,
    status TEXT NOT NULL CHECK(status IN ('QUEUED','RUNNING','COMPLETED','STOPPED','INTERRUPTED')),
    error_code TEXT,
    created_at INTEGER NOT NULL,
    started_at INTEGER,
    finished_at INTEGER
);
CREATE TABLE model_verification_item (
    job_id TEXT NOT NULL REFERENCES model_verification_job(id),
    position INTEGER NOT NULL,
    model TEXT NOT NULL,
    status TEXT NOT NULL CHECK(status IN ('PENDING','RUNNING','AVAILABLE','UNAVAILABLE','TEMPORARILY_UNAVAILABLE','SKIPPED','INTERRUPTED')),
    error_code TEXT,
    finished_at INTEGER,
    PRIMARY KEY(job_id,position),
    UNIQUE(job_id,model)
);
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
