# 有界排障运行账本（A3-M2 + B14-OS 结果落账）

> 契约：`plans/agent-bounded-productization-a3.md`（FROZEN v1）与
> `plans/b14-os-run-result.md`（FROZEN v1.0）；决策 [ADR-0056](../adr/0056-agent-run-result-trust-closure.md)。
> 状态：A3-M2/M3 已实现；事故详情可直接启动、观察步骤并接管；B14-OS 起运行结果落账并贯通复盘报告。
> 定位：网关外编排器的**运行记录面**，不是网关内的决策循环。

## 它回答什么

一次事故的「有界排障」用了什么工具、花了几次网关预算、为什么停在
`done` / `escalated` / `failed`，以及**得出了什么可核对的结论**。记录是 append-only 的
步骤数组 + 终态时写入一份结构化结果（`result_json`）；完整答案正文只在 `result_json`
里按上限与脱敏规则保存（A3 原护栏「不保留完整答案正文」由 ADR-0056 显式修订——
闭环需要可核对结论）。

## 端点

前缀 `/api/v1/copilot`，JWT 守卫内；tenant 只来自 JWT。

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| POST | `/incidents/{id}/agent-runs` | 触发；仅 created_by / owner / platform；同事故只允许一个 running（409） |
| GET | `/incidents/{id}/agent-runs` | 该事故运行列表（默认 20，上限 50） |
| GET | `/agent-runs/{runId}` | 完整步骤、预算与终态 |
| POST | `/agent-runs/{runId}/steps` | 编排器回调追加一步；calls 只能 0/1 |
| POST | `/agent-runs/{runId}/finish` | 写终态 done/escalated/failed；可选 `answer/refs/actions/trace` 同事务落 `result_json` |
| POST | `/agent-runs/{runId}/handoff` | 人工接管，追加 handoff 步骤并审计 |

归档仍是 `POST /incidents/{id}/case`；归档成功后单向回填 `agent_runs.case_id`。

## 运行结果（result_json，V16）

`finish` 可携带结构化结论，键固定（缺省字段用 `null`/`[]`，不省略键）：

| 键 | 类型 | 来源 | 约束 |
| --- | --- | --- | --- |
| `answer` | string | 编排器 `ParsedAnswer.text` | `done` 必填非空；UTF-8 ≤ 32KB |
| `refs` | array | `ParsedAnswer.refs` | 每项含 `breadcrumb`/`service`；≤ 50 项且总 ≤ 32KB |
| `actions` | array | `ParsedAnswer.actions` | 每项 `{step,command}`；≤ 20 项；只展示不执行 |
| `trace` | string | 请求 `trace` 或 run.traceId | `^[A-Za-z0-9_-]{8,64}$` |
| `finished_at` | string | 服务端时间 | 与外层 `finishedAt` 一致 |

- **失败语义**：`status=done` 必须 answer 非空且 refs 非空，否则 400；`refs`/`actions`
  数组里的 null 元素是畸形请求，服务端显式 400（不能靠调用方保证）；超时 / 进程异常 /
  预算耗尽 / 上游异常帧保持 `failed|escalated`，可带部分结果但绝不为 `done`。编排器在
  `/v1` 面解析不出 refs/actions（fidelity 失败）时升级 `escalated`，不静默 `done`。
- **治理**：`result_json` 只经 `AgentRunStore.find/lock` 按 tenant 读写；`GET /agent-runs/{id}`
  的 `result` 字段按 owner 遮蔽（非触发人/createdBy/owner/platform 的读者为 `null`）；
  落账前服务端脱敏（JWT / 口令 / Authorization / `.env` 值 / 完整 PII）；UTF-8 总量
  ≤ 64KB，超限 413 且行不变；审计 detail 只记 `result=present|none`，不记正文。
- **保留期**：随终态行 90 天清扫，`running` 行不受影响；不新增删除端点。
- **回放**：`RunView.result` 与 `steps` 一并返回；`result=null` 表示「无结论」。
- **复盘报告回退**：事故闭单后，若聊天 `diagnosis_json` 缺失/为空且存在 `done+diagnosed`
  运行结果，`preview/archive` 以其构造等价诊断快照（`meta.gate=none`），报告正文首行
  标注「来源：有界运行结果（非聊天诊断）」；聊天快照存在时优先，行为与现状一致。

## 编排器如何被触发

`POST /incidents/{id}/agent-runs` 插入 `running` 记录后，网关用固定参数拉起
`offline/agent_upstream_demo.py --run-id <id> --base <local>`：

- 触发人的短时 JWT 只放在子进程环境变量 `OPSPILOT_AGENT_TOKEN`，不出现在命令行、
  运行步骤或日志里；TTL 默认 300 秒。
- 子进程环境在拉起前清空，只保留 `PATH`/`SystemRoot` 等启动解释器所需的系统变量，
  再注入 `OPSPILOT_AGENT_TOKEN`、`OPSPILOT_BASE`、`PYTHONIOENCODING`；
  `JWT_SECRET`、数据库口令、模型 Key 不进入编排器。
- Python 读取事故快照（只读），按确定性状态机调用 `/v1`（`ask_ops` 工具面）至多
  2 次，逐步回写 `/steps`，最后写 `/finish`。
- 子进程异常退出或退出但未写终态时，网关把仍为 `running` 的运行落 `failed(error)`；
  已终态的运行不受影响。
- `opspilot.agent.orchestrator-enabled=false` 时不自动拉起，运行保持 `running` 供
  外部调用方手动接管（测试/独立 worker 场景）。

## 事故详情运行卡

- 运行中每 2 秒刷新：状态、`used / budget`、trace、逐步 `phase / tool / outcome / calls / detail`。
- 结果三态：`done` 且 answer/refs 非空 →「有结论」；`done` 但结果不完整 →「未采信（部分）」；
  其余 →「暂无结论」。
- `escalated` / `failed` 且未接管：显示「接管」；点击调用 `/handoff`，重复接管 409。
- 「生成复盘报告」只在**事故已闭单且运行结果可信**时出现；否则显示不可用原因（未结单 /
  未采信 / 无结论），不发必然 409 的请求。按钮复用既有预览/归档路径。
- 空态、加载失败、重试与跨租户 404 都有明确文案；不新增独立路由。

## 预算与终态

- 预算固定 2：初问 + 至多一次追问。
- 第 3 次调用尝试不增加 `used`，只追加 `budget_exhausted` 并落 `escalated`。
- `/steps`、`/finish`、`/handoff` 在事务内对运行行加 `SELECT ... FOR UPDATE`：
  并发回调按锁内最新 `used` 判定，步骤不丢、重复接管必 409。
- `running` 超过 10 分钟由每 60 秒的扫描落 `failed(error)`；终态不可回 running。
- `steps_json` 上限 64KB；`result_json` 同为 UTF-8 64KB，超限返回 413，不截断。超时收口若
  放不下 timeout 步骤，保留原步骤不动，只用运行列 `failed/error` 与 `finished_at` 表达终态。
- 终态行保留 90 天，由每日清扫删除（连同 `result_json`）；没有删除端点。

## 配置

| 配置 | 默认 | 说明 |
| --- | --- | --- |
| `opspilot.agent.stale-after-minutes` | 10 | running 超时阈值 |
| `opspilot.agent.retention-days` | 90 | 终态行保留期 |
| `opspilot.agent.result-max-bytes` | 65536 | `result_json` UTF-8 上限（超限 413） |
| `opspilot.agent.scan-interval-ms` | 60000 | 维护扫描间隔 |
| `opspilot.agent.scan-initial-delay-ms` | 60000 | 首次扫描延迟 |
| `opspilot.agent.orchestrator-enabled` | true | 是否自动拉起仓内 Python 编排器 |
| `opspilot.agent.orchestrator-token-ttl-seconds` | 300 | 注入子进程的短时 JWT TTL |
| `OPSPILOT_AGENT_PYTHON` | 空（自动找 `offline/.venv`） | Python 解释器路径 |
| `OPSPILOT_AGENT_SCRIPT` | `offline/agent_upstream_demo.py` | 编排器脚本路径 |
| `OPSPILOT_AGENT_BASE` | `http://127.0.0.1:<server.port>` | 脚本回调节点 |

## 手工验证

```bash
# 触发（token 为普通登录 JWT）
curl -sS -X POST "$BASE/api/v1/copilot/incidents/$INCIDENT/agent-runs" \
  -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -H "X-Trace-Id: agent-manual-01" -d '{}'

# 追加一步（模拟编排器）
curl -sS -X POST "$BASE/api/v1/copilot/agent-runs/$RUN/steps" \
  -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -d '{"phase":"triage","tool":"ask_ops","outcome":"answered","detail":"命中 2 条 runbook","calls":1}'

# 完成（带结构化结果；done 必须 answer 非空且 refs 非空）
curl -sS -X POST "$BASE/api/v1/copilot/agent-runs/$RUN/finish" \
  -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -d '{"status":"done","outcome":"diagnosed","answer":"连接池耗尽，扩容并回滚。",
       "refs":[{"breadcrumb":"ops/db-pool#c1","service":"payment-service","chunkId":"chunk-1","staleness":"fresh"}],
       "actions":[{"step":"查看连接数","command":"kubectl exec pod -- jcmd 1 VM.native_memory"}],
       "trace":"agent-manual-01"}'

# 读回：result 只在触发人/createdBy/owner/platform 身份下非 null
curl -sS "$BASE/api/v1/copilot/agent-runs/$RUN" -H "Authorization: Bearer $TOKEN"
```

失败/降级口径：`done` 缺 answer 或 refs → 400；结果超 64KB → 413；网关异常帧 /
fidelity 解析失败 → `escalated`（可带部分结果），`result=null` 或 `status!=done`，
绝不写成 `done`。跨租户 runId → 404。

## 测试

```bash
mvn -B "-Dtest=AgentRunServiceTest,AgentRunEndpointTest,AgentRunBoundaryTest,FlywayMigrationTest" test
```
