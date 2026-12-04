-- 事故复盘案例库（2026-11-28，ADR-0050；契约 plans/incident-report-case-accept.md）。
-- 设计约束：
--   ① 案例库是**独立表**，不是 ES/Qdrant/corpus：运行期没有任何「结论 → 语料」写路径；
--   ② tenant 是硬隔离维度，所有查询必须带 tenant 条件；
--   ③ 一个结单周期一个案例：唯一键 (tenant, incident_id, source_closed_at)，
--      重开再结单产生新的 closed_at，旧案例原样保留；
--   ④ append-only：只 INSERT，不提供编辑/删除/软删除；
--   ⑤ report_md 是事故快照的确定性渲染，report_sha256 用于独立核对完整性。
CREATE TABLE IF NOT EXISTS incident_cases (
    case_id          VARCHAR(64)   PRIMARY KEY,
    tenant           VARCHAR(64)   NOT NULL,
    incident_id      VARCHAR(64)   NOT NULL,
    source_closed_at TIMESTAMP     NOT NULL,
    title            VARCHAR(200)  NOT NULL,
    service          VARCHAR(128)  NOT NULL DEFAULT '',
    error_code       VARCHAR(64)   NOT NULL DEFAULT '',
    env              VARCHAR(32)   NOT NULL DEFAULT '',
    symptom          VARCHAR(8192) NOT NULL,
    root_cause       VARCHAR(2000) NOT NULL DEFAULT '',
    resolution       VARCHAR(4000) NOT NULL DEFAULT '',
    report_md        TEXT          NOT NULL,
    report_sha256    VARCHAR(64)   NOT NULL,
    tags_json        TEXT,
    created_by       VARCHAR(64)   NOT NULL,
    created_at       TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE UNIQUE INDEX IF NOT EXISTS uq_incident_cases_period
    ON incident_cases(tenant, incident_id, source_closed_at);
CREATE INDEX IF NOT EXISTS idx_incident_cases_tenant_created
    ON incident_cases(tenant, created_at);
CREATE INDEX IF NOT EXISTS idx_incident_cases_match
    ON incident_cases(tenant, service, error_code);
