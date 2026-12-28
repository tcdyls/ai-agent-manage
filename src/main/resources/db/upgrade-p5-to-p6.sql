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
PRAGMA user_version = 6;
