-- 有界排障运行账本（2026-11-28，A3 契约 plans/agent-bounded-productization-a3.md）。
-- 边界：
--   ① 编排器在网关外；本表只记录触发、步骤、预算与终态；
--   ② 同一租户同一事故同时只允许一个 running（running_key 唯一，终态置空）；
--   ③ steps_json 保存可回放步骤，不含完整答案正文；上限由服务层 64KB 强制；
--   ④ append-only：没有编辑/删除端点；90 天清扫只删终态行。
CREATE TABLE IF NOT EXISTS agent_runs (
    run_id       VARCHAR(64)  PRIMARY KEY,
    tenant       VARCHAR(64)  NOT NULL,
    incident_id  VARCHAR(64)  NOT NULL,
    status       VARCHAR(16)  NOT NULL,
    budget       INT          NOT NULL,
    used         INT          NOT NULL DEFAULT 0,
    outcome      VARCHAR(32)  NOT NULL DEFAULT '',
    case_id      VARCHAR(64),
    steps_json   TEXT         NOT NULL,
    trace_id     VARCHAR(64)  NOT NULL,
    running_key  VARCHAR(160),
    created_by   VARCHAR(64)  NOT NULL,
    created_at   TIMESTAMP    NOT NULL,
    finished_at  TIMESTAMP,
    CONSTRAINT ck_agent_runs_status
        CHECK (status IN ('running', 'done', 'escalated', 'failed')),
    CONSTRAINT ck_agent_runs_budget CHECK (budget = 2),
    CONSTRAINT ck_agent_runs_used CHECK (used >= 0 AND used <= budget)
);
CREATE UNIQUE INDEX IF NOT EXISTS uq_agent_runs_running
    ON agent_runs(running_key);
CREATE INDEX IF NOT EXISTS idx_agent_runs_incident
    ON agent_runs(tenant, incident_id, created_at);
CREATE INDEX IF NOT EXISTS idx_agent_runs_trace
    ON agent_runs(tenant, trace_id);
CREATE INDEX IF NOT EXISTS idx_agent_runs_status
    ON agent_runs(status, created_at);
