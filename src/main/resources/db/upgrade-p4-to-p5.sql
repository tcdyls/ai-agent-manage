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
