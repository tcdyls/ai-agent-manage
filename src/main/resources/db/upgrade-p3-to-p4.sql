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
