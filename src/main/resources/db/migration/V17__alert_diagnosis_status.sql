-- OS-ALERT-1 / ADR-0058：Alertmanager webhook 入口的降级直通状态。
-- 纯加列、NOT NULL + 缺省 undiagnosed：既有行（V16 之前写入）一律诚实地视为未诊断，
-- 不伪造已诊断；取值闭集 undiagnosed | diagnosed，由 AlertIntakeService 强制。
ALTER TABLE alert_intake ADD COLUMN diagnosis_status VARCHAR(16) NOT NULL DEFAULT 'undiagnosed';
