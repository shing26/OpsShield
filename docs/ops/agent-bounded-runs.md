# 有界排障运行账本（A3-M2）

> 契约：`plans/agent-bounded-productization-a3.md`（FROZEN v1）。
> 状态：A3-M2/M3 已实现；事故详情可直接启动、观察步骤并接管。
> 定位：网关外编排器的**运行记录面**，不是网关内的决策循环。

## 它回答什么

一次事故的「有界排障」用了什么工具、花了几次网关预算、为什么停在
`done` / `escalated` / `failed`。记录是 append-only 的步骤数组；完整答案正文不进账本。

## 端点

前缀 `/api/v1/copilot`，JWT 守卫内；tenant 只来自 JWT。

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| POST | `/incidents/{id}/agent-runs` | 触发；仅 created_by / owner / platform；同事故只允许一个 running（409） |
| GET | `/incidents/{id}/agent-runs` | 该事故运行列表（默认 20，上限 50） |
| GET | `/agent-runs/{runId}` | 完整步骤、预算与终态 |
| POST | `/agent-runs/{runId}/steps` | 编排器回调追加一步；calls 只能 0/1 |
| POST | `/agent-runs/{runId}/finish` | 写终态 done/escalated/failed |
| POST | `/agent-runs/{runId}/handoff` | 人工接管，追加 handoff 步骤并审计 |

归档仍是 `POST /incidents/{id}/case`；归档成功后单向回填 `agent_runs.case_id`。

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
- `escalated` / `failed` 且未接管：显示「接管」；点击调用 `/handoff`，重复接管 409。
- `done + diagnosed`：显示「生成复盘报告」，复用既有预览/归档路径。
- 空态、加载失败、重试与跨租户 404 都有明确文案；不新增独立路由。

## 预算与终态

- 预算固定 2：初问 + 至多一次追问。
- 第 3 次调用尝试不增加 `used`，只追加 `budget_exhausted` 并落 `escalated`。
- `/steps`、`/finish`、`/handoff` 在事务内对运行行加 `SELECT ... FOR UPDATE`：
  并发回调按锁内最新 `used` 判定，步骤不丢、重复接管必 409。
- `running` 超过 10 分钟由每 60 秒的扫描落 `failed(error)`；终态不可回 running。
- `steps_json` 上限 64KB；超出返回 413，不截断。超时收口若放不下 timeout 步骤，
  保留原步骤不动，只用运行列 `failed/error` 与 `finished_at` 表达终态。
- 终态行保留 90 天，由每日清扫删除；没有删除端点。

## 配置

| 配置 | 默认 | 说明 |
| --- | --- | --- |
| `opspilot.agent.stale-after-minutes` | 10 | running 超时阈值 |
| `opspilot.agent.retention-days` | 90 | 终态行保留期 |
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

# 完成
curl -sS -X POST "$BASE/api/v1/copilot/agent-runs/$RUN/finish" \
  -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -d '{"status":"done","outcome":"diagnosed"}'
```

## 测试

```bash
mvn -B "-Dtest=AgentRunServiceTest,AgentRunEndpointTest,AgentRunBoundaryTest,FlywayMigrationTest" test
```
