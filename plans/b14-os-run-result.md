# B14-OS 契约（已冻结）：有界排障运行结果落账，贯通复盘报告与案例

> 状态：**已冻结 v1.0（2026-12-13，Cc 已裁决 §11 五问；冻结前经 Cc 复核修正 §3.3 治理第 1 条与 §5 AC4 的代码引用）。**
> Task ID：`b14-os-run-result`；owner 选定范围：第十四批「助手可信闭环」中 OpsShield 承担的一条。
> 基线：`main` @ `dbe34f658c7e00d5deb3f30a82d4faa5126fe46e`（= 审计基准 `dbe34f6`）；`git fetch origin main` 成功，`origin/main` 同 SHA；契约分支 `shing26/b14-os`；冻结时 `git status --short` 为空；冻结内容基于契约提交 `29c78127f8b84eb3df4532edb0aab8a277a6d39f`（draft-v3）。
> 判定：**必须走验收链路**——新增对外响应字段、数据库 schema、事故诊断数据来源，按高一档处理。实现与裁决须按全局规则分离（Implementer 在独立 worktree / subagent，Verifier 全新会话亲跑 Verification）。
> 冻结声明：自此刻起本文件是实现与独立验证的唯一契约。任何口径、路径或 AC 变更必须追加 §12 修订行并写明原因与影响，不得静默改写。所有「当前」读数均为 2026-12-13 在上述 HEAD 静态读码与只读命令实测，已逐条标注来源；原 §11 五个开放问题已由 Cc 于 2026-12-13 全部裁决（见 §11「已裁决」），条件措辞已在 §3/§5/§8/§9 转为正式条款。
> 本阶段边界：冻结动作只写本文件；未改源码、测试、配置、其他文档；未构建、未安装依赖、未启长驻服务、未推送、未开 PR。

## 1. 一句话

把有界排障运行从「只留下步骤与终态」推进为「留下**可核对的结构化结论**」：编排器把 answer / refs / actions（必要时 trace）随 finish 写进 `agent_runs.result_json`，复盘报告与案例从**运行结果**而非仅聊天流取诊断快照，让「跑完一次排障 → 生成复盘报告 → 归档案例」成为一条端到端可复现的纵切；空结果与失败运行必须诚实落账，不得写成成功。

## 2. 背景与问题

### 2.1 为什么现在做

A3（`plans/agent-bounded-productization-a3.md`）把有界排障做成了**账本**：预算 2、步骤可回放、状态单向向前，架构上正确。但账本只记「做了什么」，不记「得出了什么」。结果产生在两处、都不在账本里：

- 面板聊天流：SSE `done` 帧带 `refs`/`actions`，浏览器把它写进 `incident.diagnosis`，再由 `PATCH /incidents/{id}` 落到 `incidents.diagnosis_json`——`src/main/resources/static/index.html:2192`、`:2256-2263`、`:2289`、`:1969-1970`。
- 上游编排器：把结论渲染成 markdown **只打印到 stdout**（`offline/agent_upstream_demo.py:365-395`、`:472`），bounded 模式 finish 只发 `{status,outcome}`（`:268-271`、`:433-439`）。

于是「示例演示里 agent 真的排障完成」和「产品里复盘报告能引用这次排障」是两件事：**演示中链断在 finish 与 diagnosis_json 之间**。静态审计的四条线索已逐条在当前 HEAD 复核（见 §2.3）；本契约要把这条链打通，同时不扩大只读底座的产品边界。

### 2.2 证据（path:line，当前 HEAD 实测）

**A. 运行账本只存步骤、终态，不存结论**

- `AgentRunService.finish()` 校验 status/outcome，追加一条 `finish` 步骤，调用 `runs.finish(status,outcome,steps,finishedAt)`；不接收也不写结论：`src/main/java/com/opspilot/agent/AgentRunService.java:199-225`。
- `RunView` 字段仅 `runId/incidentId/status/budget/used/outcome/caseId/traceId/createdBy/createdAt/finishedAt/steps`，无 answer/refs/actions：`AgentRunService.java:96-99`；装配函数 `view()`：`:429-435`。
- `Finish` 请求 DTO 仅 `{status,outcome}`：`src/main/java/com/opspilot/agent/AgentRunRequests.java:15`。
- `AgentRun` 实体 14 列，无结果列：`src/main/java/com/opspilot/agent/AgentRun.java:11-25`；`AgentRunStore.finish()` 只 UPDATE `status/outcome/steps_json/finished_at/running_key`：`src/main/java/com/opspilot/agent/AgentRunStore.java:98-104`；V15 建表 14 列且注释明写「不含完整答案正文」：`src/main/resources/db/migration/V15__agent_runs.sql:5`、`:7-26`。
- A3 契约把「不保留完整答案正文」当护栏：`plans/agent-bounded-productization-a3.md:249`。本契约**显式修订这一护栏**，理由见 §3.1 / §9 风险。

**B. 编排器不产出可落账的结论字段**

- `parse_answer()` 已从 OpenAI 面 markdown 解析出 `ParsedAnswer(text, refs, actions, refusal, failed)`：`offline/agent_upstream_demo.py:67-76`、`:170-200`；但 bounded 模式只把「引用 N 条、契约 N 条」写进 step detail（`:316-317`、`:354-355`），结论本体只进 `render()` 的 stdout（`:365-395`、`:472`）。
- `BoundedLedger.finish()` 只 POST status/outcome：`:268-271`；成功/升级分支也只 print 状态：`:433-439`。
- **额外发现（对抗复核）**：编排器调用的是 `/v1/chat/completions`（OpenAI 兼容面）。该面按设计**没有结构化的 refs/actions 帧位**，`OpenAiChatSink` 把它们以 markdown 注入正文尾部，meta/ttft 直接丢弃：`src/main/java/com/opspilot/gateway/OpenAiChatSink.java:16-21`、`:104-115`。结构化 refs/actions **只存在于 `/api/v1/copilot/chat/stream` 的 `done` 帧**（`SseEvents.java:67-80`），面板正是消费这一帧（`index.html:2256-2263`）。而 markdown 注入的 `refLine()` 格式是 `[N] breadcrumb · service · 文档 …`，`actionMarkdown()` 是 `N. step\n   \`cmd\``（`OpenAiChatSink.java:142-165`、`:167-177`），与编排器的解析正则（`- …（…）`、`N. …\n  \`cmd\``，`agent_upstream_demo.py:194-198`）**并不完全同构**。因此当前 demo 的 refs 解析在真网关上很可能得到空表——这是一个**必须在实现阶段先证伪或证实的 fidelity 风险**，契约在 §5 AC2 把它变成硬门槛，不允许靠「把空 refs 写成成功」蒙混过关。

**C. 复盘报告依赖 `incident.diagnosisJson`，运行完成到报告在演示中断链**

- `IncidentCaseService.preview()` / `archive()` 都先取 `eligibleDiagnosis(inc, …)`，后者要求 `incidents.diagnosis_json` 非空且含 answer 与 refs，否则 409：`src/main/java/com/opspilot/incident/IncidentCaseService.java:70-80`、`:83-100`、`:194-226`（`:204-206`、`:218-224`）。
- 报告渲染器从 `diagnosis` 读 `meta.gate`/`answer`/`refs`/`actions`：`src/main/java/com/opspilot/incident/IncidentReportRenderer.java:36-38`、`:58`、`:63`、`:65-95`、`:97-116`；报告上限 128KB：`:24`。
- `diagnosis_json` 当前写入路径是事故 PATCH API（`IncidentService.java:470`、`:578`），调用方是面板：聊天流把 SSE `done` 帧的 answer/refs/actions 存进 `incident.diagnosis` 后再 PATCH 落库（`index.html:2289`、`:1969-1970`、`:1998`）。bounded 运行路径不写它。
- 面板「生成复盘报告」按钮在事故关闭后出现（`index.html:3272-3275` 附近，`data-act="previewreport"`），e2e 断言完成运行后可见该按钮（`e2e/test_agent_bounded_run.py:59-89`，`:78`、`:82`）——**按钮可见 ≠ 点击可用**：若 `diagnosis_json` 从未由聊天流写入，点击会拿到 409。本契约要求消除这个「可见但不可用」的缺口。

**D. 案例准入要求诊断快照**

- `eligibleDiagnosis()` 的门槛：事故闭单、闭单时刻存在、`diagnosis_json` 非空且可解析、非 `refuse`/`clarify`、`answer` 非空、`refs` 为非空数组；归档额外要求 `closeNote`：`IncidentCaseService.java:194-226`。
- 案例确定性渲染 + 人工确认 + append-only 的边界见 `docs/adr/0050-incident-report-case-archive.md:17-38`。

### 2.3 审计线索逐条复核结论

| 线索 | 复核结论 | 当前 HEAD 证据 |
| --- | --- | --- |
| 1. `finish()` 只写 status/outcome/steps；`RunView` 无 answer/refs/actions | **已复核（为真）** | `AgentRunService.java:199-225`、`:96-99`；`AgentRunRequests.java:15`；`AgentRunStore.java:98-104` |
| 2. `agent_upstream_demo.py` 只把 answer 打印到 stdout | **已复核（为真）** | `offline/agent_upstream_demo.py:268-271`、`:365-395`、`:433-439`、`:472` |
| 3. 面板「生成复盘报告」依赖 `incident.diagnosisJson`，运行完成到报告在演示中断链 | **已复核（为真，且比描述更严重：按钮可见但数据可能缺失 → 409）** | `IncidentCaseService.java:204-206`；`index.html:3272-3275`；`e2e/test_agent_bounded_run.py:78` |
| 4. `IncidentCaseService.preview` 要求诊断快照 | **已复核（为真）** | `IncidentCaseService.java:70-80`、`:194-226` |

无「已修正 / 已不存在」项：四条线索在 `dbe34f6` 全部成立。额外发现见 §2.2-B（OpenAI 面 refs 语义降级）与 §11-Q3。

### 2.4 现状盘点（起草时只读探测）

- 技术栈、租户与鉴权、审计链、面板契约门禁等基线事实沿用 `plans/o-p1-monitoring-slo.md:29-45`、`:109-115`（本契约不重复抄录，引用其证据）。
- 当前真值计数（`python offline/doc_numbers.py --show` 实跑）：`java_test_declarations=770`、`python_test_declarations=697`、`e2e_test_declarations=18`、`adr_count=55`；`--check` 退 0（34 条登记、53 处引用）。**这些是 CI 门闩，新增测试/ADR 后必须现算更新**，不得写死快照。
- 覆盖率地板 `LINE_FLOOR=46.0`：`scripts/check_coverage.py:27`。
- 迁移路径：Flyway 版本化，当前 15 个迁移（`V1__users.sql` … `V15__agent_runs.sql`）；PG 16 全量迁移 IT 断言 `CONTRACT_MIGRATIONS=15`：`src/test/java/com/opspilot/store/it/PostgresMigrationStorageIT.java:35`；H2 侧 V15 列数断言 14：`src/test/java/com/opspilot/auth/FlywayMigrationTest.java:178-188`。**任何新列/新表必须走 V16+，不接受手工 SQL**；已发布迁移不得就地改（ADR-0052 是一次性例外，不可复用，`docs/adr/adr-0052-historical-migration-portability-fix.md:9-30`）。
- 鉴权：运行端点在 `/api/v1/copilot` 守卫内（`src/main/java/com/opspilot/auth/JwtAuthFilter.java:51-52`），所有读写带 tenant（`AgentRunStore.java:48-52`、`:67-70`），审计是哈希链（`src/main/java/com/opspilot/metrics/AuditService.java:42-49`、`:359-363`）。
- 编排器由 `AgentRunLauncher` 以短时 JWT 拉起仓内 Python（默认 `offline/agent_upstream_demo.py`），进程退出回调用 `failRun` 收口（`AgentRunLauncher.java:17-26`、`:66-82`；`AgentRunService.java:305-331`）。
- 失败/超时语义已有骨架：预算耗尽写 `escalated`（`AgentRunService.java:175-186`）；超时扫描写 `failed/error` 且 64KB 满时保留原 steps（`AgentRunService.java:270-297`）；90 天清扫只删终态行（`:79`、`:300-301`，`AgentRunStore.java:112-115`）。

## 3. 范围与产品设计

### 3.1 做（一条纵切）

1. **finish 契约扩展（Q1 已裁决）**：`Finish` DTO 与 `AgentRunService.finish()` 接收**可选** `answer`（字符串）、`refs`（结构化引用数组）、`actions`（只读契约数组）、`trace`（可选，缺省沿用 run.traceId）。实体与 V16 迁移新增 `result_json TEXT NULL`（**裁决：单列承载四字段，不拆 answer/refs/actions 多列**），`RunView` 暴露 `result`，既有 DTO 终态字段不变。读取端必须按 run 的 tenant 与 owner 过滤（见 §3.3 治理第 1 条），`result_json` 的保留期与脱敏按 §3.3 第 3/4 条既有条款执行，不另设口径。
2. **Python 编排器真的产出这些字段（Q3 已裁决按 B 收口）**：`TriageAgent.run()` 已构造 `report["answer"]`（`ParsedAnswer`），bounded 模式在 finish 时把 answer.text、refs、actions 一并落账；先把解析正则对齐 `OpenAiChatSink.refLine()` / `actionMarkdown()` 的真实格式并有正向 fixture 用例，真实网关仍解析不出 refs/actions 时运行升级 `escalated`/`failed`，绝不静默 `done`；**不得只改 Java 接收**。
3. **result_json 治理（Q1 裁决附带）**：租户/owner 读取过滤、读取鉴权、大小上限、保留期、脱敏，见 §3.3。
4. **贯通复盘报告与案例（Q2 已裁决）**：closed 事故且有 `done/diagnosed` 运行结果时，`preview`/`archive` 可用运行结果构造**等价 diagnosis 快照**（schema 兼容 `IncidentReportRenderer` 与 `eligibleDiagnosis`），不绕开既有门槛；**裁决：聊天 `diagnosis_json` 优先、运行结果回退**，报告默认呈现用户当场所见，二者冲突时按 §5 AC6 执行。
5. **面板最小接线**：运行卡展示「有结论 / 暂无结论 / 未采信（部分）」，闭环按钮在可用时可见可点，不可用给出原因，不发新写端点。
6. ADR（新编号，见 §4.1）、CONTEXT 词条、README/repo-map 计数、运维说明、测试与门禁同步。

### 3.2 不做（明确边界）

- 不扩 L1 受控动作面（`docs/ops/l1-action-contract.md`、`ADR-0028`）、不改只读定位（`ADR-0013`）、不碰 SLO 看板端点或 `OpsMetrics` 的 SLO 直方图。
- **不把编排器改走 `chat/stream` done 帧（Q3 裁决的选项 A）纳入本契约**：该路线记为后续独立项，若 demo 确实需要再另开票；本契约只在 `/v1` 面做同形解析 + 失败收口（选项 B）。
- 不写 `offline/corpus/**`、ES、Qdrant、`IngestionRunner`，不改 `incidents`/`incident_cases` 既有列语义，不改 V14/V15 已发布迁移（只加 V16）。
- 不改 `budget=2`、`used` 上限、`running_key` 唯一约束、90 天保留语义。
- 不新增对外写端点；案例归档仍是人工 `confirm=true` 的既有 `POST /incidents/{id}/case`。
- 不改 dashboard 端点、不改 `ChatOrchestrator` 告警台账接线、不改 `ops/alerting/**`。
- 不引入新 Maven/npm/前端库依赖。

### 3.3 result_json 的数据契约与治理

**字段**（`result_json` JSON 对象，键固定；缺省字段用 `null`/`[]`，不省略键以便区分「无结果」与「字段缺失」）：

| 键 | 类型 | 来源 | 约束 |
| --- | --- | --- | --- |
| `answer` | string | `ParsedAnswer.text` | 必填非空（done/diagnosed）；UTF-8 ≤ 32KB |
| `refs` | array | `ParsedAnswer.refs` → 对象数组 | 每项至少含 `breadcrumb`/`service`；保留可做 provenance 的字段；数组 ≤ 50 项、总 UTF-8 ≤ 32KB |
| `actions` | array | `ParsedAnswer.actions` → 对象数组 | 每项 `{step,command}`，逐字来自网关；数组 ≤ 20 项；**只展示不执行** |
| `trace` | string \| null | 请求 `trace` 或 run.traceId | 匹配 `^[A-Za-z0-9_-]{8,64}$`（复用 `AgentRunService.TRACE`） |
| `finished_at` | string | 服务端时间 | 与外层 `finishedAt` 一致，作为落账时刻证据 |

结构兼容 `IncidentReportRenderer` 对 `answer`/`refs`/`actions` 的读取（`IncidentReportRenderer.java:63-116`）与 `eligibleDiagnosis` 对 `answer`/`refs`/`meta.gate` 的门槛（`IncidentCaseService.java:213-225`）；运行时快照可注入 `meta.gate="none"` 与 `refs[].staleness` 等字段，使其与聊天快照可互认。

**治理**：

1. **租户/鉴权读取过滤（Q1 裁决附带，正式条款）**：`result_json` 只能通过 `runId` 经 `AgentRunStore.find(tenant,runId)` / `lock()` 读写，SQL 永远带 `tenant=?`（`AgentRunStore.java:48-65`）；读取端必须按 run 的 **tenant 过滤，并在结果字段上按 owner 遮蔽**——`get` 走 `requireReader` + `loadRun`（租户内已认证读者均可读运行元数据，`AgentRunService.java:143-146`），`result` 字段只对触发人/createdBy/owner/platform 可见，其他已认证读者 `result=null`；`step/finish/handoff` 等推进路径继续复用 `requireReader` + `loadManagedRun` 的 createdBy/owner/platform 判定（`AgentRunService.java:374-386`），不变。禁止新增跨租户查询或仅凭 runId 的查询路径；违例按 403/404 处理并落审计。
2. **大小上限**：`result_json` UTF-8 ≤ 64KB（`steps_json` 已是 64KB，`AgentRunService.java:48`），超限返回 `413`，**不截断、不降级为部分结果**；逐字段上限见上表。
3. **保留期**：随 `agent_runs` 终态行走既有 90 天清扫（`AgentRunService.java:79`、`:300-301`），不单独延长，不新增删除端点。
4. **脱敏**：落账前对 answer/refs/actions 做服务端脱敏——禁止落 JWT、口令、`Authorization` 头、`.env` 值、完整信用卡/手机号等 PII；最小实现可复用仓库既有 redaction 思路，但**必须新增定向测试断言这些标记不出现在 `result_json`**。审计日志沿用现有摘要口径（`AgentRunService.java:222-223` 的 detail 不含正文）。
5. **审计**：finish 成功/拒绝继续走 `audit.logIncident`，detail 只记 runId/traceId/outcome 与 result 有无，不记正文（`AgentRunService.java:222-223`）。
6. **可回放**：`result_json` 与 `steps_json` 一并进入回放视图；`RunView.result` 为 `null` 表示「无结论」，不得与 `answer=""` 混同。

### 3.4 失败语义（硬性）

- `done` **必须**带非空 `answer.text` 且 `refs` 非空数组（Q4 裁决：保持严格，与案例准入门槛一致，`IncidentCaseService.java:218-224`）；空 answer/空 refs 的 `done` 一律 400 拒绝，**不得把空结果写成成功**；案例准入继续拒绝空引用，不为运行结果开例外。
- 超时（`recoverOne`）、进程异常（`failRun`）、预算耗尽（escalated）、上游异常中断（ParsedAnswer.failed）等失败路径：外层 status/outcome 保持 `failed/error` 或 `escalated/escalated`，`result_json` 可为 `null`；若已产生部分结果，可落 `result_json` 但 **`status` 不得为 `done`**，`preview` 仍按 `eligibleDiagnosis` 拒绝。部分结果在面板上标记「未采信」，与成功结论视觉区分。
- 编排器「有 answer 但 refs/actions 解析为空」属于 fidelity 失败（§2.2-B；Q3 裁决按 B 收口）：实现阶段先把解析正则对齐 `OpenAiChatSink.refLine()` / `actionMarkdown()` 的真实格式并落正向 fixture 用例；**真实网关仍解析不出 refs/actions 时，运行必须升级为 `escalated`/`failed`，绝不静默 `done`**。改走 `chat/stream` done 帧（选项 A）不在本契约范围，记为后续独立项。
- 并发终结：finish 仍以 `runs.finish()` 返回 0 表示已被并发终结 → 409（`AgentRunStore.java:98-104`，`AgentRunService.java:218-221`），`result_json` 与 status 在同一 UPDATE 内落，不允许分两次写。

### 3.5 数据流（端到端）

```
事故关闭 → 触发有界运行 → 编排器 /v1 或 chat/stream 得 answer+refs+actions
        → POST .../finish {status,outcome,answer,refs,actions,trace}
        → AgentRunStore.finish 同事务写 status/outcome/result_json/finished_at
        → RunView.result 暴露 → 面板「有结论」
        → GET /incidents/{id}/report：preview 优先读聊天 diagnosis_json；
          缺失/为空时若存在 done+diagnosed 运行结果，以其构造等价 diagnosis 快照
        → 门槛（闭单/非拒答/answer/refs）复用 eligibleDiagnosis → 确定性 Markdown
        → 人工 confirm → archive（唯一写动作）→ linkCase 回填 case_id
```

## 4. Allowed paths

> 窄范围、逐文件/目录。CI 真值门禁强制的**文档计数文件预先列入**（§4.1），否则新增测试/ADR 后 `doc_numbers --check` 必红。

### 4.1 契约与文档（含 CI 计数门闩）

- `plans/b14-os-run-result.md`（本契约）
- `docs/adr/0056-agent-run-result-trust-closure.md`（**新增；Q5 裁决采用 0056**，已复核未被占用，无需顺延）
- `docs/CONTEXT.md`（新增词条：运行结果 / result_json / 诊断快照来源；含 `_对外_` 行）
- `README.md`（测试计数、ADR 计数、一句能力说明）
- `docs/repo-map.md`（模块表、ADR 计数、测试计数）
- `docs/ops/agent-bounded-runs.md`（新增 result_json 字段、故障/降级口径、手工验证）
- `docs/ops/agent-upstream-demo.md`（同步编排器落账说明）
- `docs/ops/evidence/b14-os-run-result-<UTC-stamp>/`（新增证据产物：`report.md` / `result.json` / `summary.txt`，提交前脱敏检查）

### 4.2 后端

- `src/main/java/com/opspilot/agent/AgentRunService.java`（finish 契约、view、脱敏、校验、审计摘要）
- `src/main/java/com/opspilot/agent/AgentRun.java`（实体增 `resultJson`，补 `withResult`）
- `src/main/java/com/opspilot/agent/AgentRunRequests.java`（`Finish` 增字段）
- `src/main/java/com/opspilot/agent/AgentRunStore.java`（MAPPER/insert/finish 读写 `result_json`；SQL 仍带 tenant）
- `src/main/java/com/opspilot/incident/IncidentCaseService.java`（仅：preview/archive 从运行结果构造诊断快照的回退分支；不改案例准入门槛）
- `src/main/resources/db/migration/V16__agent_run_result.sql`（**新增迁移**，禁止改 V1–V15）
- `src/main/resources/application.yml`（仅新增 `opspilot.agent.result-max-bytes` 等配置默认值；不改其他段）

### 4.3 Python 编排器

- `offline/agent_upstream_demo.py`（`BoundedLedger.finish` 携带结果；`TriageAgent` 传递 ParsedAnswer；ref/action fidelity 修复或显式升级；stdout demo 路径不变）
- `scripts/check_panel_contract.sh`（仅当新增运行卡/报告按钮字面量契约时加层；否则不改）
- `scripts/verify_audit_chain.py`（**仅当**需要把 result 落账写入审计证据链时；否则不改）

### 4.4 前端（最小接线）

- `src/main/resources/static/index.html`（运行卡 result 状态；报告按钮可用/不可用原因；不改 SLO 段）

### 4.5 测试

- `src/test/java/com/opspilot/agent/AgentRunServiceTest.java`（finish 成功/失败/边界/脱敏/租户矩阵）
- `src/test/java/com/opspilot/agent/AgentRunEndpointTest.java`（新 Finish 字段的 401/403/200/413/400 矩阵）
- `src/test/java/com/opspilot/auth/FlywayMigrationTest.java`（V16 列数与默认值断言；现 14 列断言需同步）
- `src/test/java/com/opspilot/store/it/PostgresMigrationStorageIT.java`（`CONTRACT_MIGRATIONS` 15→16 与表/列清单同步）
- `src/test/java/com/opspilot/incident/IncidentCaseServiceTest.java`（运行结果回退构造诊断快照；门槛不放松）
- `src/test/java/com/opspilot/incident/IncidentReportRendererTest.java`（若回退快照需兼容字段）
- `src/test/java/com/opspilot/gateway/StaticUiContractTest.java`（运行卡/报告按钮状态契约）
- `offline/tests/test_agent_upstream_demo.py`（finish 携带 answer/refs/actions；失败/空结果不写 done；fidelity 用例）
- `e2e/test_agent_bounded_run.py`（端到端：完成 → 报告 → 案例；含失败/降级路径）
- `e2e/conftest.py`（**仅当**需共享 fake 网关 fixture；不得改其他 e2e 行为）

### 4.6 明确不在 Allowed paths（本次不得改）

`ops/alerting/**`、`docker-compose.yml`、`offline/slo_report.py`、`scripts/check_observation.py`、`src/main/java/com/opspilot/slo/**`、`src/main/java/com/opspilot/metrics/OpsMetrics.java`、`src/main/java/com/opspilot/gateway/ChatOrchestrator.java`、`src/main/java/com/opspilot/alert/**`、`src/main/resources/db/migration/V1__* … V15__*`、`src/main/resources/policy/**`、`offline/corpus/**`、`offline/eval/**`、`IncidentPushOutbox*`、`pom.xml`、`docs/ops/slo-*.{md,json}`。

## 5. Acceptance criteria

> 原则：AC 不要求「所有运行都有结论」；当前失败/降级路径必须诚实。任何一条 AC 不得用改/删/弱化断言换通过。

**AC1 finish 契约扩展（实体/DTO/列/迁移一套打通）。** `AgentRunRequests.Finish` 含可选 `answer/refs/actions/trace`；`AgentRun` 含 `resultJson`；`AgentRunStore` MAPPER/insert/finish 读写 `result_json`；`RunView` 暴露 `result`；新增 `V16__agent_run_result.sql` 用 `ALTER TABLE agent_runs ADD COLUMN result_json TEXT`（可空、无默认值/默认 NULL），不改 V1–V15。证据：`git diff --name-only origin/main...HEAD -- src/main/resources/db/migration/ | grep -vE '/V16__agent_run_result\.sql$'` 为空；`FlywayMigrationTest`/`PostgresMigrationStorageIT` 断言 16 个迁移、V16 列存在且旧行 `result_json IS NULL`；代码审查 finish 与 status 同一 UPDATE。

**AC2 编排器真的产出结果字段（Q3/Q4 裁决已固化）。** `bounded_main` 在 done/escalated/failed 各分支把 `report["answer"]`（ParsedAnswer）映射为 `{answer,refs,actions,trace}`，经 `BoundedLedger.finish` POST；`answer.text` 非空、`refs` 非空数组才允许 `status=done`（Q4 严格口径，案例准入不放松）。**Q3 按 B 收口的三条硬门槛**：(1) 解析正则必须先对齐 `OpenAiChatSink.refLine()` / `actionMarkdown()` 的真实格式（`[N] breadcrumb · service …`、`N. step\n   \`cmd\``），并有一个以真实网关格式字符串为输入的**正向 fixture 用例**，断言解析出非空 refs 与 actions；(2) 真实网关仍解析不出 refs/actions 时运行必须升级 `escalated`/`failed`，不得静默 `done`；(3) 改走 `chat/stream` done 帧（选项 A）不在本契约范围（§3.2、§11-Q3）。证据：`offline/tests/test_agent_upstream_demo.py` 新增用例覆盖网关同形解析正向、done 落账、空 refs 不 done、失败帧不 done；`python -m pytest offline/tests/test_agent_upstream_demo.py -q` 全绿；禁止只改 Java 接收端。

**AC3 空结果/失败不得写成成功。** `status=done` 且（`answer` 为空或 `refs` 为空数组）→ 400；超时 `recoverOne`、进程异常 `failRun`、预算耗尽保持 `failed/error` 或 `escalated/escalated`，`result_json=null` 或带 `status!=done` 的部分结果；`result_json` UTF-8 > 64KB → 413 且行不变；字段级上限（answer 32KB、refs 50 项/32KB、actions 20 项）越界 → 400。证据：`AgentRunServiceTest` 参数化覆盖这些失败路径，断言 DB 行 status 与 result_json；不存在「空 answer 的 done」行。

**AC4 治理：租户、鉴权、脱敏、保留（Q1 裁决已固化）。** 跨租户 runId → 404；无 token → 403/401；**读取端按 run 的 tenant 过滤，并在结果字段上按 owner 遮蔽**：`get` 走 `requireReader` + `loadRun`，租户内已认证读者可读运行元数据，但非触发人/createdBy/owner/platform 的读者 `result=null`（`AgentRunService.java:143-146`）；`step/finish/handoff` 等推进路径仍走 `loadManagedRun`，非触发人/owner/platform 推进 → 403 且审计有 `forbidden`（`AgentRunService.java:374-386`）；`result_json` 不出现 JWT/Authorization/口令/`.env` 值/PII（定向 fixture），脱敏按 §3.3 第 4 条执行；保留期按 §3.3 第 3 条为既有 90 天，`cleanup` 删除终态行连同结果，`running` 行不受影响，不另设口径。证据：`AgentRunEndpointTest`/`AgentRunServiceTest` 断言（含两种身份读同一 run 的 `result` 差异、推进路径 403）；`grep` 正则断言证据目录无敏感串；`git diff -- ...AgentRunStore.java` 审查所有 SQL 带 tenant。

**AC5 报告/案例贯通且不降门槛（Q2/Q4 裁决已固化）。** 对已闭单事故：**Q2 正式口径——聊天 `diagnosis_json` 优先、运行结果回退，报告默认呈现用户当场所见**；若 `diagnosis_json` 非空且合法，preview/archive 行为与现状字节一致（回归）；若缺失/为空但存在 `done`+`diagnosed` 且 `result_json` 满足 answer/refs 门槛的运行，则以其构造 diagnosis 快照（含 `meta.gate=none`）渲染报告，且 `reportSha256` 与同快照确定性一致；`refuse`/`clarify`/空 answer/空 refs/未闭单/无 closeNote(归档) 仍按原门槛 409（Q4：案例准入继续拒绝空引用，不为运行结果开例外）。证据：`IncidentCaseServiceTest` 双路径 + 负向门槛用例；`IncidentReportRendererTest` 快照兼容；e2e 端到端断言报告与案例产生。

**AC6 来源优先级与冲突处理（Q2 裁决已固化，正式条款）。** 聊天 `diagnosis_json` 与运行结果并存时，**默认优先聊天快照**（它是用户当场看到的结论，报告默认呈现用户当场所见）；仅当聊天快照缺失/为空时回退运行结果；回退得到的报告必须在元数据/边界声明中标明「来源：有界运行结果（非聊天诊断）」，让人可核对。证据：单测构造两者冲突，断言选源与标注；文档说明。

**AC7 面板最小接线。** 运行卡显示「有结论 / 暂无结论 / 未采信（部分）」三态；闭单且有可用结论时「生成复盘报告」可点，否则显示原因且不发无效请求；不新增写端点、不改 SLO 页签。证据：`StaticUiContractTest` + `e2e/test_agent_bounded_run.py`；`grep` 断言 `index.html` 无新增对 SLO/admin 写路径的调用。

**AC8 全量测试与门禁。** `mvn -B test` 全绿；`python -m pytest offline/tests -q` 全绿；`python -m pytest e2e -q` 全绿（Playwright/Chromium）；`python offline/doc_numbers.py --check`、`(cd offline && python provenance.py --check)`、`python scripts/check_public_copy.py`、`python scripts/check_domain_words.py`、`bash scripts/check_panel_contract.sh`、`python scripts/check_coverage.py`、`bash scripts/production_gate.sh --fast` 全退 0；覆盖率 ≥ 46.0。证据：Verifier 亲跑（实现方日志与自评不算证据）。

**AC9 文档同步与计数真值。** `docs/adr/0056-*.md` 记录「结果落账字段、脱敏/保留/失败语义、来源优先级、与否决项（不扩动作面/不写语料）」；CONTEXT 新增词条且带 `_对外_` 行；README/repo-map 的 ADR 与测试计数按 `doc_numbers --show` 现算更新（`--check` 退 0）。证据：`doc_numbers --check` + 文档审查。

**AC10 变更面封闭。** `git diff --name-only origin/main...HEAD` 只含 Allowed paths；`ops/alerting/**`、`offline/corpus/**`、`offline/eval/**`、`src/main/java/com/opspilot/slo/**`、`pom.xml`、V1–V15 零改动；无新生产依赖；无新写端点。证据：Verifier 亲跑 `git diff --name-only` / `--stat`。

## 6. Verification commands

> 环境前置：Java 21、Maven、Python 3.11+（`offline/requirements-dev.txt`）、Node/Playwright+Chromium（e2e）；Docker（PG16 `PostgresMigrationStorageIT` 用 Testcontainers，非默认 surefire）。Windows 用 Git Bash；在独立 worktree 执行；所有命令由 **Verifier 全新会话亲跑**。

```bash
set -euo pipefail

# ---------- 0. 基线绑定 ----------
git fetch origin
git rev-parse HEAD
git status --short                                   # 须为空
git log -1 --format='%H %s'
git diff --name-only origin/main...HEAD | sort

# ---------- 1. 变更面：禁改路径必须为空 ----------
git diff --name-only origin/main...HEAD -- \
  ops/alerting offline/corpus offline/eval \
  src/main/java/com/opspilot/slo \
  src/main/java/com/opspilot/gateway/ChatOrchestrator.java \
  src/main/resources/db/migration/V1__users.sql \
  src/main/resources/db/migration/V15__agent_runs.sql \
  pom.xml | wc -l                                    # 期望 0

# ---------- 2. Java 全量 + 覆盖率 ----------
mvn -B test
python scripts/check_coverage.py                    # 期望 LINE >= 46.0

# ---------- 3. Python 全量 ----------
python -m pytest offline/tests -q
grep -c '^def test_' offline/tests/*.py | awk -F: '{s+=$2} END {print "python_tests=" s}'

# ---------- 4. 定向测试（失败/边界/迁移） ----------
python -m pytest offline/tests/test_agent_upstream_demo.py -q
mvn -B -Dtest='AgentRunServiceTest,AgentRunEndpointTest,IncidentCaseServiceTest,IncidentReportRendererTest,FlywayMigrationTest' test
mvn -B -Dtest=PostgresMigrationStorageIT test        # 需 Docker；无 Docker 时记「未核实」，不得跳过不写

# ---------- 5. 文档/面板/生产门禁 ----------
python offline/doc_numbers.py --check
(cd offline && python provenance.py --check)
python scripts/check_public_copy.py
python scripts/check_domain_words.py
bash scripts/check_panel_contract.sh
bash scripts/production_gate.sh --fast
git diff --check

# ---------- 6. 构建 + smoke（mock；不依赖真上游） ----------
mvn -B -DskipTests package
bash scripts/smoke.sh

# ---------- 7. 端到端（一句期望：完成 → 报告 → 案例；含失败路径） ----------
python -m playwright install chromium                # 环境缺浏览器时
python -m pytest e2e/test_agent_bounded_run.py -q
python -m pytest e2e -q

# ---------- 8. 证据脱敏检查（报告目录） ----------
EVID="$(find docs/ops/evidence -maxdepth 1 -type d -name 'b14-os-run-result-*' | head -1)"
test -n "$EVID"                                       # 证据目录必须存在
! grep -rIE 'Authorization: Bearer |JWT_SECRET|DEMO_PASSWORD|password[[:space:]]*[:=]' "$EVID"
```

**exit code 期望**：上面每条命令 `0`；第 1 步 `wc -l` 输出必须为 `0`；第 8 步 `grep` 无命中时 `!` 使整体为 `0`（有命中即失败）。第 4 步 PG16 IT 若无 Docker，记为「未核实」并在证据包写明，**不得**以跳过充当通过。

## 7. Forbidden

1. 禁止改/删/弱化任何既有断言，禁止 `@Disabled`/skip 掩盖失败，禁止降低覆盖率地板 46.0、改 `doc_numbers.json` 掩盖计数漂移。
2. 禁止关 lint/typecheck/门禁/告警消警；禁止改 `check_panel_contract.sh` 让不存在的键「通过」。
3. 禁止编造数据：空 answer/空 refs 写成 `done`、把部分结果当成功、把 mock 标 live、用旧结论覆盖新输入。
4. 禁止跨租户读写 result_json、禁止仅凭 runId 的查询路径、禁止把 `result_json` 写进审计正文或日志正文。
5. 禁止扩 L1 受控动作面、禁止让 agent/编排器执行任何命令（动作只能展示）、禁止改「只读可信底座」定位。
6. 禁止碰 SLO 看板端点、`OpsMetrics`、告警规则、`ChatOrchestrator` 告警台账接线。
7. 禁止改 V1–V15 已发布迁移、禁止手工 SQL、禁止写 corpus/ES/Qdrant/IngestionRunner；案例仍只走人工确认归档。
8. 禁止新增生产依赖或前端库；禁止无关重构/格式化。
9. 禁止提交/打印 token、口令、`.env` 内容或完整 PII 到代码、日志与证据包。
10. 禁止绕过冻结契约实现（实现须按 §4 Allowed paths 与 §5 AC 逐条落地、由独立 Verifier 亲跑 §6）；禁止在未经 §12 修订的情况下静默改写已冻结口径。

## 8. 演示脚本（3 分钟，含失败/降级路径）

> 前置：网关已起（mock 模式即可，`DASHSCOPE_MODE=mock`/auto 无 Key），有测试事故并完成结单；两个账号（平台管理员与另一租户）。

1. **(0:00–0:40) 成功闭环**：在事故详情启动有界排障 → 运行卡显示 `done` 且「有结论」；`GET /api/v1/copilot/agent-runs/{runId}` 展示 `result.answer` 前 80 字、`refs` 数、`actions` 数（现场 `python -c` 断言非空）。
2. **(0:40–1:30) 报告贯通**：关闭事故后点「生成复盘报告」→ 展示 Markdown 中 `## 3. 诊断结论` 非空，`## 4. 证据` 条数 > 0，并在有聊天诊断与无聊天诊断两种事故上各演示一次（后者为运行结果回退）。
3. **(1:30–2:10) 案例归档**：点「归档为案例」（confirm）→ 展示 `caseId` 与 `reportSha256`，`GET /cases/{id}` 可读；纯演示，不写语料。
4. **(2:10–2:45) 失败/降级路径（Q3/Q4 裁决口径）**：先展示同形解析正向用例——用按 `OpenAiChatSink.refLine()`/`actionMarkdown()` 真实格式构造的 fixture，断言解析出非空 refs/actions；再让 `/v1` 返回异常中断帧（或真网关格式仍解析不出 refs/actions）→ 运行必须升级 `escalated`/`failed`，运行卡显示「未采信」，点报告显示原因而非 500，**绝不静默 `done`**；直接 POST `finish` 空 answer 或空 refs → 400，数据库无 `done+空结果` 行。
5. **(2:45–3:00) 边界**：跨租户读 runId → 404/403；证据目录 `grep` 无敏感串；记录 HEAD SHA 与 `git status --short`。

## 9. 风险与边界

- **R1（高，已按 B 收口）refs fidelity**：OpenAI `/v1` 面不产结构化 refs/actions，markdown 注入格式与 demo 解析正则不同构（§2.2-B）。Cc 2026-12-13 裁决按 **B** 收口：先做实同形解析（正向 fixture 用例），真网关仍解析不出即升级 `escalated`/`failed`，绝不静默 `done`；选项 A（改走 `chat/stream` done 帧）不在本契约范围，记为后续独立项（§11-Q3）。风险本身不消失，收口方式已定，见 AC2 与 §3.4。
- **R2（中）诊断快照双写**：聊天快照与运行结果并存，优先级（AC6）选了「聊天优先」，可能让运行结果看起来没生效；面板需明示来源。
- **R3（中）隐私**：answer/refs/actions 来自知识库与告警，可能含 PII；脱敏是最小实现，需测试兜底。A3 原护栏「不保留完整答案正文」被本契约显式修订，理由是闭环需要可核对结论——这是**产品边界内的有意取舍**，需在 ADR-0056 写下否决项与重开条件。
- **R4（低）迁移**：新增 V16 会触发 15→16 计数断言（FlywayMigrationTest/PostgresMigrationStorageIT/doc_numbers 若登记）；已列入 Allowed paths。既有部署升级按 Flyway 正常 `migrate`，旧行 `result_json=NULL`。
- **未测量项**：起草阶段只读静态勘察 + `doc_numbers --check`/计数命令，**未跑全量 Java/Python/e2e、未起网关、未跑 PG16 IT**； fidelity 风险 R1 尚未用真网关实测，仅静态推断，标为「未核实」；这些由实现后的 Verifier 按 §6 亲跑补齐。
- **环境依赖**：PG16 IT 需 Docker；e2e 需 Playwright/Chromium；真网关演示需本地 mock 模式。这些在 Verifier 环境缺失时须写明，不得跳过无记录。
- **回滚**：按验收链路走；契约基线为 `dbe34f6`，冻结内容见契约提交 `29c7812`。V16 为纯加列、可空，回滚代码后旧列残留不破坏 V1–V15；如需彻底回滚按既有 `scripts/rollback.sh` 与 owner 书面签收执行。

## 10. 需同步的文档/ADR 清单（只列允许改的）

- `docs/adr/0056-agent-run-result-trust-closure.md`（**Q5 裁决：采用 0056**；已复核仓库最大 ADR 为 0055、0056 未被占用，无需顺延）
- `docs/CONTEXT.md`（词条 + `_对外_` 行）
- `README.md`、`docs/repo-map.md`（ADR/测试计数现算）
- `docs/ops/agent-bounded-runs.md`、`docs/ops/agent-upstream-demo.md`
- `docs/ops/evidence/b14-os-run-result-<UTC-stamp>/`（证据）
- 本契约 `plans/b14-os-run-result.md`

## 11. 决策记录（已裁决）

> 依据：Cc 2026-12-13 对本契约原 §11 五问的裁决。五问全部闭合，无剩余开放问题；下列条款为本契约正式口径，已同步进 §3/§5/§8/§9，不再是条件措辞。

- **Q1（已裁决：同意单列 `result_json`）**：采用单列承载 answer/refs/actions/trace，不拆多列。附带正式条款：读取端必须按 run 的 **tenant/owner 过滤**；`result_json` 的**保留期（90 天）与脱敏**按 §3.3 第 3/4 条既有条款执行，不另设口径。落点：§3.1-1、§3.3-1、§5 AC4。
- **Q2（已裁决：聊天优先、运行结果回退）**：报告默认呈现用户当场所见；聊天 `diagnosis_json` 非空且合法时保持现状，仅缺失/为空时回退运行结果快照。落点：§3.1-4、§5 AC5/AC6、§8 步骤 2。
- **Q3（已裁决：按 B 收口）**：(1) 先把解析正则对齐 `OpenAiChatSink.refLine()` / `actionMarkdown()` 的真实格式，必须有一个正向 fixture 用例；(2) 真实网关仍解析不出 refs/actions 时，运行升级 `escalated`/`failed`，绝不静默 `done`；(3) 编排器改走 `chat/stream` done 帧（选项 A）**不在本契约范围**，记为后续独立项，若 demo 确实需要再另开票。落点：§3.1-2、§3.2、§3.4、§5 AC2、§8 步骤 4、§9 R1（标注「已按 B 收口」）。
- **Q4（已裁决：保持严格）**：`answer.text` 非空且 `refs` 非空才允许 `done`；案例准入继续拒绝空引用，不为运行结果开例外。落点：§3.4、§5 AC2/AC3/AC5、§8 步骤 4。
- **Q5（已裁决：同意 ADR 0056）**：采用 `docs/adr/0056-agent-run-result-trust-closure.md`。复核结论：仓库当前最大 ADR 为 0055，0056 未被占用，**无需顺延**。落点：§4.1、§10、§5 AC9。

## 12. 契约修订记录

| 日期 | 版本 | 变更 | 原因/影响 |
| --- | --- | --- | --- |
| 2026-12-13 | draft-v1 | 初稿；基线 `dbe34f6`；四条审计线索全部复核为真 | 草案，未冻结；实现与裁决另走链路 |
| 2026-12-13 | draft-v2 | §11 五问由 Cc 全部裁决并改为「已裁决」；Q1/Q2/Q3/Q4/Q5 条款固化进 §3.1/§3.2/§3.3/§3.4/§4.1/§5 AC2/AC4/AC5/AC6/§8/§9 R1/§10 | 依据 Cc 2026-12-13 裁决；R1 保留但标注「已按 B 收口」；选项 A 记为后续独立项；ADR 0056 复核未占用 |
| 2026-12-13 | draft-v3 | §3.3 治理第 1 条代码引用修正：get 走 loadRun + result 遮蔽，step/finish/handoff 走 loadManagedRun；其余不变 | Cc 复核实测 AgentRunService.java:144-147 / :374-392 |
| 2026-12-13 | v1.0（冻结） | 标题/状态改为「已冻结 v1.0」；新增冻结声明与冻结边界；清理草案阶段措辞（§2.2/§7/§9/§4 相关句），§6 未测量项明确由 Verifier 补齐，§12 记录冻结 | 依据 Cc 冻结指令；五问已裁决、代码引用已复核，口径/路径/AC 不变 |
