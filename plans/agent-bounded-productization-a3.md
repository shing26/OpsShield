# 有界排障 Agent 产品化（A3）验收契约（FROZEN v1）

> 状态：**FROZEN v1（2026-11-28，Lead 书面确认「按 A3 草案冻结」）**。
> 签收：**SIGNED（2026-11-29，Lead 书面确认「签收」）**。
> 基线：`main@f1868d7`。
> Task ID：`agent-bounded-productization`。
> 判定：**走链路**（新增 API、数据库 schema、权限判定、前端入口与外部进程编排）。
> 上位：`docs/adr/0013-trust-base-for-agents-not-an-agent.md`（本契约只加修订注）。

## 1. 只回答一个问题

仓库里已有的有界多步调用方（`offline/agent_upstream_demo.py`）与 MCP 工具面
（`scripts/mcp_server.py`），能否从「CLI 演示」提升为**产品面的一次可回放运行**：
触发、逐步决策、工具调用、预算消耗、失败升级、产物归档，全部可见且可审计，
同时**网关仍然没有 LLM 决策循环、没有 tool-calling、没有会话态**？

## 2. 与 A1/A2 的区别

- A1/A2 是「检测能力」研究，失败即不产品化，结论已冻结。
- A3 不是新检测机制，也不是新模型能力，而是**把已有调用方接到已有产品面上**。
- `incident-report-case`（M2/M3）提供闭环的最后一个工具 `archive_case`；
  没有它，Agent 演到「输出一段文本」就结束，仍然不是闭环。

## 3. 定位与边界（ADR-0013 修订注）

**不改**：网关侧不引入 LLM 决策循环、不做 tool-calling、无会话态、无状态单轮检索。
**新增**：仓库内保留一个有界编排器，作为**网关的调用方**，不是网关的一部分。

冻结时写入 ADR-0013 的修订注：

> 2026-11-28 修订：agent 调用方从仓外 demo 提升为仓内产品面。网关的边界不变
> （无循环 / 无 tool-calling / 无会话态）；编排器预算固定 ≤2 次网关调用，超预算升级人工；
> 唯一写动作是**人工确认后**的案例归档，不触达被监控系统。

## 4. 运行形态（冻结：方案 A）

```text
事故详情「启动有界排障」
  → 编排器读取事故快照（只读）
  → step 1: search_ops_docs / ask_ops（MCP，只读）
  → step 2: 证据不足则带标识符重问（累计 ≤2 次网关调用）
  → 预算耗尽或二次仍拒答 → 生成「升级人工」结论，停止
  → 诊断成功 → 提议 preview_report（只读）
  → 人在界面点「归档为案例」→ 调 archive_case（唯一写动作）
```

编排器选 **A：仓内 Python 进程**（复用 `agent_upstream_demo.py` 与
`mcp_server.py`），通过 JWT + `X-Trace-Id` 调 Java 产品面；Java 只负责触发、
运行记录与展示。网关请求路径不出现决策表。

## 5. 数据模型（V15）

新增 `agent_runs`：

| 列 | 类型 | 说明 |
| --- | --- | --- |
| run_id | VARCHAR(64) PK | `run_` + UUID |
| tenant | VARCHAR(64) NOT NULL | 只来自 JWT |
| incident_id | VARCHAR(64) NOT NULL | 来源事故 |
| status | VARCHAR(16) NOT NULL | `running` / `done` / `escalated` / `failed` |
| budget | INT NOT NULL | 本次允许的网关调用上限，固定 2 |
| used | INT NOT NULL DEFAULT 0 | 已消耗调用数 |
| outcome | VARCHAR(32) NOT NULL DEFAULT '' | `diagnosed` / `refused` / `clarify` / `error` / `escalated` |
| case_id | VARCHAR(64) NULL | 人工归档后的案例；单向引用 |
| steps_json | CLOB NOT NULL | 有序步骤数组；不含完整答案正文 |
| trace_id | VARCHAR(64) NOT NULL | 与审计行同一个 `X-Trace-Id` |
| running_key | VARCHAR(160) NULL | `tenant + '#' + incident_id`；仅 running 时非空 |
| created_by | VARCHAR(64) NOT NULL | 触发人 |
| created_at / finished_at | TIMESTAMP | 运行边界 |

约束：

- 唯一索引 `(running_key)`：同一租户同一事故同时只允许一个 `running`；
  终态把 `running_key` 置空。
- 索引 `(tenant, incident_id, created_at)`、`(tenant, trace_id)`、`(status, created_at)`。
- `budget` 只能是 2；`used` 在 `[0, budget]`；超预算不得写第 3 次调用。
- 状态只允许向前：`running → done | escalated | failed`；终态不可回到 running。
- `steps_json` 上限 64KB；超出即失败，不截断。
- append-only 语义：没有编辑/删除端点。唯一例外是按 90 天保留期清扫**终态**行。
- **护栏**：不改 `V14__incident_cases.sql` 或 `incident_cases` 列语义；
  案例关联只通过 `agent_runs.case_id` 单向引用。

### 5.1 steps_json 元素

```json
{"at":"2026-11-28T10:00:00Z","phase":"triage|followup|report|handoff|timeout|finish",
 "tool":"ask_ops|search_ops_docs|preview_report|none",
 "outcome":"answered|refused|clarify|error|budget_exhausted|escalated|done",
 "calls":0,"detail":"≤500 字符的结果摘要"}
```

不含完整答案正文、不含命令原文、不含凭证。

## 6. API

所有路径前缀 `/api/v1/copilot`，JWT 守卫内；tenant 只来自 JWT。

- `POST /incidents/{id}/agent-runs`：触发一次运行；仅 `created_by`/owner/`platform`；
  同一事故已有 `running` 时 409。创建 `running` 记录，返回 201。
- `GET /incidents/{id}/agent-runs`：该事故的运行列表（摘要，默认 20、上限 50）。
- `GET /agent-runs/{runId}`：完整步骤数组、预算与终态；租户内 authLevel ≥1。
- `POST /agent-runs/{runId}/steps`：编排器回调，追加一步；仅 `created_by`/owner/`platform`。
  `calls` 只允许 0/1；`used + calls > budget` 时不加 used，追加
  `budget_exhausted` 步骤并把状态置 `escalated`，返回 200 与当前运行。
- `POST /agent-runs/{runId}/finish`：编排器回调，写终态；仅 `created_by`/owner/`platform`。
  body：`{status: done|escalated|failed, outcome: diagnosed|refused|clarify|error|escalated}`。
  终态重复提交 409。
- `POST /agent-runs/{runId}/handoff`：预算耗尽/失败时人工接管，记审计并追加
  `phase=handoff` 步骤；仅 `created_by`/owner/`platform`；重复接管 409。
- 归档仍走既有 `POST /incidents/{id}/case`，不新增第二个写入口。归档成功后把
  该事故尚未关联的 `agent_runs.case_id` 回填为本次 caseId。

## 7. 状态机与预算

```text
create → running
triage answered + actions → done(diagnosed)
triage answered 无 actions → followup → done(diagnosed)
triage refused → followup(with identifiers) → done/refused | escalated
tool timeout / process death → failed(error)
used 到 2 仍需第 3 次 → escalated(budget_exhausted)
人工接管 → handoff 步骤（不改终态，审计留痕）
```

预算固定 2：`MAX_GATEWAY_CALLS = 2`。不存在按优先级扩到 3/4 的配置。

## 8. UI（A3-M3）

- 事故详情增加「启动有界排障」；运行中显示状态与已用/预算；终态显示 steps。
- `escalated`/`failed` 显示「接管」按钮；点击调用 handoff。
- 诊断成功后显示「生成复盘报告」入口，复用 A3 之前的预览/归档路径。
- 空态/错误态完整：未接入、运行中、无步骤、预算耗尽、失败、跨租户 404。
- 不重做页面布局，不新增独立路由。

## 9. 验收门槛

- **AC-A3-1 预算**：任何路径下网关调用数 ≤2；第 3 次尝试必须产生 `escalated`
  记录且 `used` 不增加；不得出现第 3 次调用。
- **AC-A3-2 网关零循环**：状态机与 MCP 均在网关之外；`src/main/java` 的请求路径
  不新增 `tools` 字段、不新增会话存储、不新增 LLM 客户端。
- **AC-A3-3 可回放**：同一事故快照 + 同一决策路径 → 步骤序列一致；
  运行记录足以回答「为什么停在这里」。
- **AC-A3-4 唯一写动作**：运行过程不写案例；只有人工确认的归档写入；
  `archive` 不在 agent 包内被调用。
- **AC-A3-5 租户隔离**：跨租户 run 404；`tenant` 只来自 JWT；跨租户创建/查询/回调全拒。
- **AC-A3-6 失败可见**：工具超时、拒答、预算耗尽、进程中断各有一条明确终态；
  `running` 超过 10 分钟由扫描落 `failed(error)`，不允许悬挂。
- **AC-A3-7 UI**：事故详情可见运行进度与终态；接管按钮可用；空态/错误态完整。
- **AC-A3-8 回归**：既有测试、E2E、文档数字门闩全绿；不删除/弱化断言。

## 10. Allowed paths

- `plans/agent-bounded-productization-a3.md`（本文件）
- `plans/agent-bounded-productization-verify.md`（独立验收证据）
- `docs/adr/0013-trust-base-for-agents-not-an-agent.md`（仅修订注）
- `docs/CONTEXT.md`（仅新增 A3 术语）
- `README.md`、`docs/repo-map.md`（仅 ADR/测试计数与一条能力说明）
- `src/main/java/com/opspilot/agent/**`
- `src/main/java/com/opspilot/incident/IncidentCaseService.java`（仅回填 `case_id`）
- `src/main/resources/db/migration/V15__agent_runs.sql`
- `src/main/resources/static/index.html`
- `src/test/java/com/opspilot/agent/**`
- `src/test/java/com/opspilot/auth/FlywayMigrationTest.java`（迁移计数断言）
- `scripts/check_panel_contract.sh`（新增面板键时同步）
- `offline/agent_upstream_demo.py`、`offline/tests/test_agent_upstream_demo.py`
- `docs/ops/agent-upstream-demo.md`、`docs/ops/agent-bounded-runs.md`（新增运行说明）
- `e2e/**`

**禁止修改**：`offline/corpus/**`、`offline/eval/**`、ES/Qdrant 写入路径、
`IngestionRunner`、`V14__incident_cases.sql`、既有 `incidents`/`incident_cases`
列语义、v1–v3/B0/A1/A2/incident-report-case 的已签收报告与断言、
`src/main/resources/policy/**`。

## 11. Verification commands（Verifier 亲自重跑）

```bash
mvn -B test
pytest e2e
pytest offline/tests
python offline/doc_numbers.py --check
bash scripts/check_panel_contract.sh
git diff --check
```

## 12. Forbidden

- 不引入 ReAct / Plan-Execute-Replan / LangGraph 作为运行时依赖。
- 不做自主重试循环、不做动态工具发现、不做多 Agent 协作。
- 不执行任何对被监控系统的写操作。
- 不把运行记录写进主知识库，不改 `offline/corpus/**`、ES/Qdrant。
- 不让网关请求路径持有决策表或会话态。

## 13. 里程碑

| 阶段 | 交付 | 门槛 |
| --- | --- | --- |
| A3-M1 | 本契约冻结 + ADR-0013 修订注 | Lead 书面冻结 |
| A3-M2 | V15 + run store/service + 触发/查询/步骤/完成/接管 API + 扫描/清扫 + 单测 | AC-A3-1..6 |
| A3-M3 | Python 编排器接线 + 前端运行面板 + E2E | AC-A3-3/7 |
| A3-M4 | 独立 Verifier | AC-A3-1..8 |
| A3-M5 | Lead 签收 + 合并 | 全部 PASS |

## 14. 冻结决定（回答草案 §10）

1. **编排器**：A，仓内 Python 进程；网关零决策循环。
2. **预算**：固定 2，不允许按优先级扩到 3/4。
3. **保留期**：90 天；每日清扫终态行；没有删除端点。
4. **中断回收**：`@Scheduled` 每 60 秒扫描；`running` 超过 10 分钟落
   `failed(error)`；查询不做惰性改写。

| 判定 | 结论 |
| --- | --- |
| AC-A3-1..8 全部 PASS | 切片成立，可进入合并签收 |
| 任一 AC FAIL | 不合并；按负结果记录，不靠放宽门槛或补 UI 掩盖 |
| 运行记录可生成但无法回放 | 仍判 FAIL：可回放是核心产物 |

## 15. 签收记录

**冻结：2026-11-28，Lead 书面确认「按 A3 草案冻结」。**

- 冻结范围：§4 运行形态、§5 数据模型、§6 API、§7 状态机、§8 UI、
  §9 AC-A3-1..8、§10 Allowed paths、§12 Forbidden、§14 冻结决定。
- 基线：`main@f1868d7`；实现分支 `codex/agent-bounded-orchestration`。

**签收：2026-11-29，Lead 书面确认「签收」（A3-M5）。**

- 被签收 HEAD：`9eeb100`（实现修复 `dbd1706`；M3 `309b15d`）。
- 独立验收：`plans/agent-bounded-productization-verify.md` 第四轮 PASS，
  P0=0 / P1=0；上轮 P1（子进程继承网关密钥）CLOSED。
- 验证证据：`mvn -B test` 680/0/0/0；`pytest e2e` 9 passed；
  `pytest offline/tests` 710 passed；`doc_numbers --check` OK 34 条 / 53 处；
  `check_panel_contract.sh` 十层一致；`git diff --check` 无输出。
- **人审四问**（签收即表示无异议）：
  1. **证据充分性**：无异议——Verifier 亲自重跑全部命令，真实子进程 envdump
     与伪造 token 攻击均留证，未采信实现方日志或自评。
  2. **判据纪律**：无异议——AC-A3-1..8 未放宽；P1 修复只收紧子进程环境白名单，
     未改预算、终态或 UI 判据；未删除/弱化/跳过断言。
  3. **变更面封闭**：无异议——`5269f2d..dbd1706` 仅 5 个路径，全在 §10；
     Forbidden 面零 diff，`pom.xml` 零 diff。
  4. **遗留边界**：接受为已知项——见下。
- **登记的遗留边界**：
  - 编排器是仓内 Python 进程（方案 A）；网关仍无 LLM 循环、tool-calling 与会话态，
    本切片不是通用 Agent 平台。
  - 依赖显式 Python 解释器（默认 `offline/.venv`）；生产部署需设置
    `OPSPILOT_AGENT_PYTHON`，否则启动即落 `failed(error)`。
  - 子进程环境为白名单最小集；需要代理、自定义 CA 等额外变量时必须显式加入白名单，
    不做隐式继承。
  - 运行日志落本地 `logs/agent-runs/<runId>.log`，未接集中日志；回放依据是步骤账本
    与审计 trace，不保留完整答案正文。
  - 同一事故同时只允许一个 `running`；`orchestrator-enabled=false` 时运行留给外部
    worker，超过 10 分钟由扫描落 `failed(error)`。
  - 终态行按 90 天保留期清扫；没有编辑/删除端点。
- **禁令复核**：未以改/删/弱化断言换通过、未跳测试不记录、未关检查消警、
  实现方未自宣通过、未绕过人审；本次签收为书面签收。
- 合并/推送状态：**未合并、未推送**，等待 Lead 明确指令。
