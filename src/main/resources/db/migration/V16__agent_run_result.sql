-- B14-OS（ADR-0056）：有界排障运行的结构化结论落账。
-- 纯加列、可空、无默认：旧行 result_json = NULL，表示「无结论」而非空答案。
-- 内容契约（键固定）：answer / refs / actions / trace / finished_at；
-- 大小上限（UTF-8 ≤ 64KB）与脱敏由服务层强制，本迁移不设数据库级长度约束。
ALTER TABLE agent_runs ADD COLUMN result_json TEXT;
