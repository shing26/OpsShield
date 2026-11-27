# 有界排障 Agent 产品化（A3）验收契约（草案 v0）

> 状态：**DRAFT（2026-11-28 登记方向与门槛，未冻结）**。未冻结不得实现。
> 上位：`docs/adr/0013-trust-base-for-agents-not-an-agent.md`（本契约只加修订注，不推翻）
> Task ID：`agent-bounded-productization`；基线 `main@8a0a86b` + `incident-report-case`
> 判定：**走链路**（新增 API、数据库 schema、权限判定、前端入口与外部进程编排）。

## 1. 只回答一个问题

仓库里已有的有界多步调用方（`offline/agent_upstream_demo.py`）与 MCP 工具面
（`scripts/mcp_server.py`），能否从「CLI 演示」提升为**产品面的一次可回放运行**：
触发、逐步决策、工具调用、预算消耗、失败升级、产物归档，全部可见且可审计，
同时**网关仍然没有 LLM 决策循环、没有 tool-calling、没有会话态**？

## 2. 为什么现在做（与 A1/A2 的区别）

- A1/A2 是「检测能力」研究，失败即不产品化，结论已冻结。
- A3 不是新检测机制，也不是新模型能力，而是**把已有调用方接到已有产品面上**。
- `incident-report-case`（M2/M3）提供闭环的最后一个工具 `archive_case`；
  没有它，Agent 演到「输出一段文本」就结束，仍然不是闭环。

## 3. 定位与边界（ADR-0013 修订注）

**不改**：网关侧不引入 LLM 决策循环、不做 tool-calling、无会话态、无状态单轮检索。
**新增**：仓库内保留一个有界编排器，作为**网关的调用方**，不是网关的一部分。

修订注拟文（冻结时写入 ADR-0013）：

> 2026-11-28 修订：agent 调用方从仓外 demo 提升为仓内产品面。网关的边界不变
> （无循环 / 无 tool-calling / 无会话态）；编排器预算 ≤2 次网关调用，超预算升级人工；
> 唯一写动作是**人工确认后**的案例归档，不触达被监控系统。

## 4. 运行形态

```text
事故详情「启动有界排障」
  → 编排器读取事故快照（只读）
  → step 1: search_ops_docs / ask_ops（MCP，只读）
  → step 2: 证据不足则带标识符重问（累计 ≤2 次网关调用）
  → 预算耗尽或二次仍拒答 → 生成「升级人工」结论，停止
  → 诊断成功 → 提议 preview_report（只读）
  → 人在界面点「归档为案例」→ 调 archive_case（唯一写动作）
```

编排器位置（**待冻结时二选一**，默认 A）：

- **A. 仓内 Python 进程**（复用 `agent_upstream_demo.py` 与 `mcp_server.py`），
  通过 JWT + `X-Trace-Id` 调 Java 产品面；Java 只负责触发、运行记录与展示。
- **B. Java 进程内状态机**，复用同一决策表；MCP 工具面仅保留给外部调用方。

选择 A 的理由：保持「网关零改动即被多步编排」的可复核性；选择 B 的理由：单进程部署更简单。
两者都不得把决策表写进网关请求路径。

## 5. 数据模型（V15）

新增 `agent_runs`，append-only：

| 列 | 类型 | 说明 |
| --- | --- | --- |
| run_id | VARCHAR(64) PK | `run_` + UUID |
| tenant | VARCHAR(64) NOT NULL | 只来自 JWT |
| incident_id | VARCHAR(64) NOT NULL | 来源事故 |
| status | VARCHAR(16) NOT NULL | `running` / `done` / `escalated` / `failed` |
| budget | INT NOT NULL | 本次允许的网关调用上限（≤2） |
| used | INT NOT NULL DEFAULT 0 | 已消耗调用数 |
| outcome | VARCHAR(32) NOT NULL DEFAULT '' | `diagnosed` / `refused` / `clarify` / `error` / `escalated` |
| case_id | VARCHAR(64) NULL | 人工归档后的案例 |
| steps_json | CLOB NOT NULL | 逐步决策、工具、耗时、结果摘要（不含完整答案正文） |
| trace_id | VARCHAR(64) NOT NULL | 与审计行同一个 `X-Trace-Id` |
| created_by | VARCHAR(64) NOT NULL | 触发人 |
| created_at / finished_at | TIMESTAMP | 运行边界 |

约束：

- `(tenant, incident_id, created_at)` 索引；`(tenant, trace_id)` 索引；
- 不设 `updated_at`、不设删除；状态跃迁只允许向前（不可回到 `running`）；
- `steps_json` 上限 64KB，超出即失败而不是截断（截断会伪造运行记录）。

**护栏**：A3 不得修改 `V14__incident_cases.sql` 或 `incident_cases` 列语义；
案例关联只通过 `agent_runs.case_id` 单向引用。

## 6. API（草案）

- `POST /incidents/{id}/agent-runs`：触发一次运行；仅 `created_by`/owner/`platform`；
  同一事故同一时刻只允许一个 `running` 运行（409）。
- `GET /incidents/{id}/agent-runs`：该事故的运行列表（摘要）。
- `GET /agent-runs/{runId}`：完整步骤，租户内可读（authLevel ≥1）。
- `POST /agent-runs/{runId}/handoff`：预算耗尽/失败时人工接管，记审计。
- 复用 `POST /incidents/{id}/case` 完成归档，不新增第二个写入口。

## 7. 验收门槛（草案，冻结时定稿）

- **AC-A3-1 预算**：任何路径下网关调用数 ≤ budget；超预算分支必须产生
  `escalated` 记录，且不得出现第 3 次调用。
- **AC-A3-2 网关零循环**：状态机与 MCP 均在网关之外；`src/main/java` 的请求路径
  不新增 `tools` 字段、不新增会话存储。
- **AC-A3-3 可回放**：同一事故快照 + 同一决策路径 → 步骤序列一致；
  运行记录足以回答「为什么停在这里」。
- **AC-A3-4 唯一写动作**：运行过程不写案例；只有人工确认的归档写入。
- **AC-A3-5 租户隔离**：跨租户 run 404；`tenant` 只来自 JWT。
- **AC-A3-6 失败可见**：工具超时、拒答、预算耗尽、进程中断各有一条明确终态，
  不允许 `running` 悬挂（超时扫描落到 `failed`）。
- **AC-A3-7 UI**：事故详情可见运行进度与终态；升级按钮可用；空态/错误态完整。
- **AC-A3-8 回归**：既有测试、E2E、文档数字门闩全绿；不删除/弱化断言。

## 8. 不做

- 不引入 ReAct / Plan-Execute-Replan / LangGraph 作为运行时依赖。
- 不做自主重试循环、不做动态工具发现、不做多 Agent 协作。
- 不执行任何对被监控系统的写操作（处置闭环仍按 `OPS.md` §5 触发线挂起）。
- 不把运行记录写进主知识库，不改 `offline/corpus/**`、ES/Qdrant。

## 9. 里程碑（待冻结）

| 阶段 | 交付 | 门槛 |
| --- | --- | --- |
| A3-M1 | 本契约冻结 + ADR-0013 修订注 | Lead 书面冻结 |
| A3-M2 | V15 + run store/service + 触发/查询 API + 单测 | AC-A3-1..6 |
| A3-M3 | 编排器接线（A 或 B）+ 前端运行面板 + E2E | AC-A3-3/7 |
| A3-M4 | 独立 Verifier | AC-A3-1..8 |

## 10. 未决问题（冻结前必须回答）

1. 编排器放 A（Python 进程）还是 B（Java 进程内）？
2. 预算固定 2，还是允许按事故优先级配 2..4？
3. 运行记录保留期（建议 90 天，与通知一致）？
4. 进程中断后的 `running` 回收：启动扫描还是查询时惰性判定？

## 11. 签收记录

**未冻结（草案 v0，2026-11-28，仅登记方向与门槛）。**
