# Alertmanager 标准 webhook 原生入口（ADR-0058 / OS-ALERT-1）

本文说明如何把 Alertmanager（或兼容标准 webhook 负载的告警源）直接投递到 OpsPilot 网关。
默认关闭；未配置 `token` 与 `tenant` 时端点返回 404 且零写入。

## 1. 配置

环境变量（见 `.env.example`，值不入库）：

| 变量 | 默认 | 说明 |
| --- | --- | --- |
| `ALERT_WEBHOOK_TOKEN` | 空 | 机器鉴权 Bearer token；为空则端点未启用（404） |
| `ALERT_WEBHOOK_TENANT` | 空 | 告警落库与诊断所属租户；**只来自配置**，不读 payload/query |
| `ALERT_WEBHOOK_SUBJECT` | `alertmanager` | 诊断主体名（进审计/配额键） |
| `ALERT_WEBHOOK_AUTH_LEVEL` | `1` | 诊断检索密级（1..3），决定能检索到哪些文档 |

等价 `application.yml`：

```yaml
opspilot:
  alert:
    webhook:
      token: ${ALERT_WEBHOOK_TOKEN:}
      tenant: ${ALERT_WEBHOOK_TENANT:}
      subject: ${ALERT_WEBHOOK_SUBJECT:alertmanager}
      auth-level: ${ALERT_WEBHOOK_AUTH_LEVEL:1}
```

端点：`POST /api/v1/integrations/alertmanager/webhook`（不经 JWT 守卫，由端点自带
Bearer token 校验；token 常量时间比较，缺失/错误返回 401 并落 `ev=auth outcome=denied`）。
请使用高强度随机 token，并通过环境变量注入；不要把真实 token 写入仓库或证据。

## 2. Alertmanager 侧配置

```yaml
receivers:
  - name: opspilot-gateway
    webhook_configs:
      - url: http://host.docker.internal:8081/api/v1/integrations/alertmanager/webhook
        send_resolved: true
        http_config:
          authorization:
            type: Bearer
            credentials_file: /etc/alertmanager/secrets/opspilot-webhook-token
```

`send_resolved: true` 必须开启，否则 resolved 不会到达，台账中的告警不会关闭。
`credentials_file` 内容即 `ALERT_WEBHOOK_TOKEN`，由部署侧挂载；不要放在 Git 里。

## 3. 协议与映射

接收标准 Alertmanager webhook JSON：顶层 `version`、`groupKey`、`status`、`receiver`、
`groupLabels`、`commonLabels`、`commonAnnotations`、`externalURL`、`alerts[]`；
每条含 `status`、`labels`、`annotations`、`startsAt`、`endsAt`、`generatorURL`、
`fingerprint`。未知字段忽略。

- **身份**：合法 `fingerprint`（≤64 且 `[A-Za-z0-9]`）→ `alertId = am-<fingerprint>`；
  缺失/非法时按清洗后的 `labels` 字典序派生 SHA-256 前 32 位 → `am-<32hex>`（响应
  `degraded=true`、`derivedFingerprint` 计数）；labels 也为空则退到
  `alertname/job/error_code`，仍空落 `am-unlabeled` 桶。显式 `fingerprint` 但
  `labels` 缺失/为空、`annotations` 缺失摘要（`summary`/`description` 均空）或字段
  类型异常同样在响应置 `degraded=true`（不 500、不写脏值）。`status` 不参与身份，
  所以 firing/resolved 命中同一 `(tenant, alert_id)` 行。
- **收敛键**：复用 `FingerprintService.identity(alertId)` 进入既有 L1 / SingleFlight /
  滑窗 / 审计，不新造哈希。
- **组关联**：`groupKey + 组内最早 startsAt` → `am-<32hex>` 作为 `trace_id`，
  同组告警共用；不同 groupKey 不共用。
- **状态**：逐条 `status` 优先，缺失/非法回退组级 `status`；都无法识别则跳过并计入
  `skipped`。`resolved` 只关闭既有行、不新建；重复 resolved 幂等返回
  `already_resolved`；未知 alertId 返回 `unknown` 零插入；resolved 后再 firing 重开同一行，
  并分配新的诊断世代：世代号进入 SingleFlight 组键，旧世代在途结果（成功或失败）
  不会回填或阻断新世代，同世代并发重复 firing 仍合流；L1 缓存键带世代
  （`fp:gen=<N>`），webhook 告警世代跳过共享 L2 语义缓存读写，旧成功答案不会被
  新世代回放（非告警 chat 的 L1/L2 行为不变）。
- **文本清洗**：摘要取 `annotations.summary`（缺失取 `description`），去控制字符/折叠空白，
  按既有台账列宽截断（summary 200 / service 128 / env 32 / error_code 64 /
  trace_id 64）；永不因脏字段 500。

响应固定形状：

```json
{"processed":1,"firing":1,"resolved":0,"skipped":0,"diagnosisSubmitted":1,
 "degraded":false,"derivedFingerprint":0,
 "results":[{"alertId":"am-a1b2c3d4e5f60718","status":"firing","outcome":"accepted"}]}
```

`outcome` 取值：firing 为 `accepted`（已提交诊断）或 `accepted_undiagnosed`
（已落库但准入/配额/编排提前拒绝，稍后可由重复 firing 重试）；resolved 为
`resolved` / `already_resolved` / `unknown`。

## 4. 降级直通（不丢告警、不假装已诊断）

每条 firing **先落库**为 `alert_status=firing`、`diagnosis_status=undiagnosed`，
再异步进入既有 `ChatOrchestrator` 诊断链：

- 准入满 / 配额 429 / 检索异常 / LLM 异常或 429 / L2 SOP 兜底 / 低置信拒答或澄清：
  告警仍在台账，`diagnosis_status` 保持 `undiagnosed`，webhook 仍返回 200。
- 只有真实非拒答、非 SOP 的答案（含缓存/单飞回放）才把该行回填为 `diagnosed`。
- 已诊断行不会因一次重试失败被降级。
- 诊断恢复后，Alertmanager 的后续重复 firing（同 fingerprint）会再次进入诊断链，
  在同一 `(tenant, alert_id)` 行回填 `diagnosed`。

查看台账（平台管理员 JWT，`role=platform` 且 `auth_level>=3`）：

```bash
curl -s -H "Authorization: Bearer $PLATFORM_JWT" \
  "http://127.0.0.1:8081/api/v1/admin/alerts/history?limit=50"
```

每行含 `alertStatus`（`firing` / `resolved`）、`diagnosisStatus`
（`undiagnosed` / `diagnosed`）与 `seenCount`；面板「告警入口」表格同步展示
「状态 · 诊断」列。

## 5. 回放验证

仓内真实格式样本位于 `src/test/resources/alertmanager/replay/`：
`duplicate-firing-01.json`、`duplicate-firing-02.json`、`resolved.json`、
`resolved-explicit.json`、`resolved-unknown.json`、`empty-alerts.json`、
`dirty-missing.json`、`multi-alert-mixed.json`、`multi-group-second.json`。

Java 回放测试（默认无需 Docker）：

```powershell
E:/java/apache-maven-3.9.14/bin/mvn.cmd -o -B `
  -Dtest="AlertmanagerPayloadParserTest,AlertmanagerWebhookAuthTest,AlertmanagerWebhookReplayTest" test
```

覆盖：同 fingerprint 收敛为一行；resolved 关闭/幂等/未知零插入/resolved 后重开；
脏字段、缺失/类型异常/空数组/超长/未知字段不崩；多组多告警摊平；未授权零写入与 payload
租户无效；LLM/RAG/准入/配额不可用时落库未诊断 + webhook 200，恢复后回填 diagnosed。

进程级手工回放（隔离内存实例，不把 token 写入仓库或证据）：

```powershell
$env:OPSPILOT_STORAGE_MODE = "memory"
$env:OPSPILOT_DASHSCOPE_MODE = "mock"
$env:SPRING_DATASOURCE_URL = "jdbc:h2:mem:alertmanager-replay;MODE=PostgreSQL;DB_CLOSE_DELAY=-1"
$env:ALERT_WEBHOOK_TOKEN = "<local-ephemeral-token>"
$env:ALERT_WEBHOOK_TENANT = "tenant-replay"
# 启动网关后（端口以实际为准）：
curl.exe -s -X POST "http://127.0.0.1:8081/api/v1/integrations/alertmanager/webhook" `
  -H "Authorization: Bearer $env:ALERT_WEBHOOK_TOKEN" `
  -H "Content-Type: application/json" `
  --data-binary "@src/test/resources/alertmanager/replay/duplicate-firing-01.json"
```

## 6. 迁移与回滚

V17（`src/main/resources/db/migration/V17__alert_diagnosis_status.sql`）只新增
`alert_intake.diagnosis_status VARCHAR(16) NOT NULL DEFAULT 'undiagnosed'`；
既有行自动获得 `undiagnosed`，不修改 V1..V16。
停用入口只需清空 `ALERT_WEBHOOK_TOKEN` 或 `ALERT_WEBHOOK_TENANT` 并重启（端点回到 404
零写入）；既有台账数据保留。清理/回滚由发布侧另案处理，本批不自动删除数据。
