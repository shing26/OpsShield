# 事故复盘报告 → 案例库（薄切片）验收契约（FROZEN v1 + R1 + R2）

> 状态：**FROZEN R2（2026-11-28，Lead 书面冻结；同日 R1/R2 两次修订 §8）**。冻结后按 §9 判定，不放宽门槛。
> 上位：`OPS.md` §5.1「复盘 → 知识回灌」；`docs/positioning-aiops.md` ④
> Task ID：`incident-report-case`；基线 `main@8a0a86b`
> 判定：**走链路**（新增 API、数据库 schema、权限判定、前端入口，按高一档）。

## 1. 只回答一个问题

一条**已结单、有可靠诊断**的事故，能否一键生成**确定性复盘报告**，经人确认后
归档为**租户内可检索的案例**，并在下一次同类事故中给出相似案例；同时
**不把运行期结论写进主知识库**？

## 2. 起点与边界

已有可复用的零件：

- `incidents` 已保存 query / service / errorCode / env / priority / status /
  closedAt / closeNote / diagnosisJson / timelineJson；
- `diagnosisJson` 已有 answer、refs、actions、meta（gate / fingerprint / ms）；
- 事故已有租户隔离、append-only 转交与评论、审计与通知；
- `OPS.md` §5.1 明确：运行期没有「结论 → 语料」写路径，主知识库是只读的。

本契约**不改变**这个边界。案例库是独立表，不是 ES/Qdrant/corpus；相似案例走
SQL 匹配，不走向量检索。把案例提升为 RAG 语料仍是人工/离线步骤，另立契约。

## 3. 闭环定义

```text
已结单事故（非拒答诊断 + 有结单结论）
  → 生成 Markdown 复盘报告（确定性，无 LLM、无网络）
  → 预览 + 人工确认
  → 写入 incident_cases（append-only，租户内）
  → 案例库检索 / 事故详情“相似案例”
  → 下一次同类事故参考
```

闭环的可见产物是**一份 Markdown 报告 + 一条案例记录**，不是又一段聊天回答。

## 4. 数据模型（V14）

新增 `incident_cases`，只 INSERT，不提供编辑/删除：

| 列 | 类型 | 说明 |
| --- | --- | --- |
| case_id | VARCHAR(64) PK | `case_` + UUID |
| tenant | VARCHAR(64) NOT NULL | 只来自 JWT |
| incident_id | VARCHAR(64) NOT NULL | 来源事故 |
| source_closed_at | TIMESTAMP NOT NULL | 归档时的结单时刻（版本键） |
| title | VARCHAR(200) NOT NULL | 默认事故标题，可在归档时改一次 |
| service / error_code / env | VARCHAR | 检索维度，默认空串 |
| symptom | VARCHAR(8192) NOT NULL | 事故 query |
| root_cause | VARCHAR(2000) NOT NULL DEFAULT '' | 诊断结论摘要 |
| resolution | VARCHAR(4000) NOT NULL DEFAULT '' | 结单结论 |
| report_md | CLOB NOT NULL | 报告快照 |
| report_sha256 | VARCHAR(64) NOT NULL | 快照完整性 |
| tags_json | CLOB | 最多 10 个标签，每个 ≤32 字 |
| created_by | VARCHAR(64) NOT NULL | 归档人 |
| created_at | TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP | 归档时刻 |

约束：

- 唯一键 `(tenant, incident_id, source_closed_at)`：同一结单周期只归档一次；
  事故重开再结单会产生新的 `closed_at`，旧案例保留；
- 索引 `(tenant, created_at)` 与 `(tenant, service, error_code)`；
- `report_sha256` 必须等于 `report_md` 的 SHA-256；
- 不设 `updated_at`，不设删除标记，不设软删除。

## 5. API

所有端点都在 `/api/v1/copilot` 的 JWT 守卫内；tenant 只来自 JWT。

### 5.1 预览报告

`GET /incidents/{id}/report`

- 仅允许已结单事故；否则 409。
- 仅允许非拒答诊断（`meta.gate != refuse|clarify`）、answer 非空、refs ≥1；
  否则 409，并返回可读原因。
- 响应：`{incidentId, title, markdown, generatedAt, sourceClosedAt,
  archivedCaseId, reportSha256}`。
- 只读，不落库，不写审计（预览不是归档）。

### 5.2 归档为案例

`POST /incidents/{id}/case`

请求体：

```json
{"confirm": true, "title": "可选，覆盖默认标题", "tags": ["cpu", "oom"]}
```

- `confirm` 必须为 `true`；否则 400。
- 重新生成同一份报告并校验；服务端不信任客户端提交的正文。
- 权限：`created_by` / 当前 owner / `platform`，与结单同一口径；其他同租户
  成员可读案例，但不能归档；越权 403 + 审计。
- 幂等：同一 `(tenant, incident_id, source_closed_at)` 已存在时返回 200 +
  既有 caseId；不新增行。
- 成功 201：`{caseId, incidentId, title, reportSha256, createdAt}`。

### 5.3 案例库

`GET /cases?q=&service=&errorCode=&limit=`

- 当前租户内检索；`q` 匹配 title/symptom（大小写不敏感），可叠加
  service/errorCode；limit 默认 20、上限 50；
- 返回摘要，不返回完整 `report_md`。

`GET /cases/{id}`

- 当前租户内返回完整案例与 `report_md`；跨租户 404。

### 5.4 相似案例

`GET /incidents/{id}/similar-cases?limit=5`

- 以事故的 service/errorCode 为匹配条件，排除自身；
- 两者都为空时返回空列表（不做全租户模糊扫描）；
- 只返回当前租户摘要，按 created_at 倒序，上限 20。

## 6. 报告契约

服务端从**已存事故快照**确定性生成，不调用 LLM、不访问网络：

1. 元数据：事故 ID、标题、service/errorCode/env、priority、owner、
   created/closed 时刻、source/alertId；
2. 症状：事故 query；
3. 诊断结论：answer；若 gate 为 reject，报告只写“不可归档”，不生成；
4. 证据：refs 逐条列出（序号、service、docId/breadcrumb 等已有字段）；
5. 只读命令：actions 逐条代码围栏展示，标注“网关不执行”；
6. 处置时间线：timeline 最近 20 条；
7. 结单结论：closeNote；
8. 边界声明：报告由事故快照生成、未调用 LLM；案例库与主知识库隔离；
   命令只读、未执行。

约束：

- 同一事故快照 + 固定时钟 → 字节相同的 Markdown；
- `report_md` 上限 128KB，超过 409；
- 前端复用现有 Markdown 渲染路径，不新增 raw HTML 注入面；
- 不把评论正文写进报告（v1 非目标，避免把讨论中的未证实信息当结论）。

## 7. UI

- 已结单事故详情：显示“生成复盘报告”；预览后显示“归档为案例”；
  归档按钮对非管理者隐藏，但服务端仍强制校验；
- 案例库入口：工作台顶部/侧栏一个“案例库”按钮，打开列表与搜索；
- 事故详情：有 service/errorCode 时显示“相似案例”最多 3 条；
- 空态/错误态：未结单、拒答、无诊断、无相似案例都要有明确文案；
- 不重做页面布局，不新增独立路由。

## 8. Allowed paths

- `plans/incident-report-case-accept.md`（本文件）
- `src/main/java/com/opspilot/incident/**`（报告渲染、案例 store/service/controller）
- `src/main/resources/db/migration/V14__incident_cases.sql`
- `src/main/resources/static/index.html`
- `src/test/java/com/opspilot/incident/**`
- `src/test/java/com/opspilot/auth/FlywayMigrationTest.java`（迁移计数断言）
- `e2e/**`
- `scripts/check_panel_contract.sh`（新增面板键时同步）
- `docs/adr/0050-*.md`（新增，Proposed；若编号被占用则顺延并记录）
- `docs/repo-map.md`（仅 ADR 计数行、测试计数行与 incident/case 相关行）
- `README.md`（仅 ADR 计数、测试计数与一条能力说明）
- `docs/CONTEXT.md`（仅新增“复盘报告/案例库”术语）
- `plans/agent-bounded-productization-a3.md`（R1：Lead 同轮指示的独立草案，不参与本切片实现）
- `plans/incident-report-case-verify.md`（R2：AC-12 要求的独立验收证据；只读产物，不参与实现）

**禁止修改**：`offline/corpus/**`、`offline/eval/**`、ES/Qdrant 写入路径、
`IngestionRunner`、既有 `incidents` 表字段语义、v1–v3/B0/A1/A2 的已签收报告与
断言、`src/main/resources/policy/**`。

## 9. Acceptance criteria

- **AC-1 确定性报告**：同一事故快照 + 固定时钟生成字节相同 Markdown；
  生成路径无 LLM/网络调用；refs/actions 数量与快照一致。
- **AC-2 报告内容**：包含 §6 的八段；不包含评论正文；不出现客户端提交的
  未校验正文；报告大小 ≤128KB。
- **AC-3 归档门槛**：仅已结单 + 非拒答 + answer 非空 + refs ≥1 +
  结单结论非空 + `confirm=true`；任一不满足返回 409/400，不落行。
- **AC-4 幂等与追加**：同一 `(tenant, incident_id, source_closed_at)` 重复归档
  返回既有 caseId，不新增行；无 PUT/DELETE；重开再结单产生新 case，旧 case 不变。
- **AC-5 租户隔离**：跨租户 preview/case/similar 均 404；列表只返回当前租户；
  案例检索不因 service/errorCode 参数泄漏他租户。
- **AC-6 权限**：归档只允许 created_by/owner/platform；其他同租户成员 403 +
  审计；读取案例要求 authLevel ≥1；不新增角色。
- **AC-7 检索**：案例库按 q/service/errorCode 过滤，limit 边界正确；
  相似案例排除自身、按 created_at 倒序、最多 5 条、service/errorCode 全空时为空。
- **AC-8 审计**：归档成功/越权/非法各落 `ev=incident` 审计，action 为 `case`，
  只记 caseId 与结果，不记报告正文。
- **AC-9 UI**：已结单事故可预览/归档；非管理者看不到归档按钮但 API 仍拒绝；
  案例库可搜索/打开；相似案例可点开；空态/错误态完整。
- **AC-10 不写主知识库**：`offline/corpus/**`、ES/Qdrant、`IngestionRunner`
  零 diff；案例库与 RAG 语料隔离；无自动归档。
- **AC-11 回归**：`mvn -B test`、E2E、offline Python 测试、`doc_numbers --check`、
  `check_panel_contract.sh` 全绿；不删除/跳过/弱化既有断言。
- **AC-12 独立验收**：独立 Verifier 逐条重跑 AC-1..AC-11，并从数据库/接口
  独立核对报告哈希、租户隔离与幂等。

## 10. Verification commands（Verifier 亲自重跑）

```powershell
mvn -B test
mvn -B -DskipTests package
python -m pytest e2e -q --browser=chromium --tracing=retain-on-failure --screenshot=only-on-failure
cd offline; python -m pytest tests/
python doc_numbers.py --check
bash scripts/check_panel_contract.sh
git diff --check
git rev-parse HEAD
git status --short
```

先跑最窄相关测试（`IncidentCase*Test`、`FlywayMigrationTest`、单条 E2E），
再跑全量；Verifier 必须自己发请求验证 403/404/409/200，不能只读实现方日志。

## 11. 判定矩阵

| 结果 | 结论 |
| --- | --- |
| AC-1..AC-12 全部 PASS | 切片成立，可进入合并签收 |
| 任一 AC FAIL | 不合并；按负结果记录，不靠放宽门槛或补 UI 掩盖 |
| 报告可生成但案例库/检索不成立 | 仍判 FAIL：闭环没有闭合 |

## 12. Forbidden

- 运行期自动把报告写进 ES/Qdrant/corpus；本契约只做独立案例库。
- 自动归档、无人工确认归档、把拒答/澄清事故归档为案例。
- 用 LLM 生成或改写复盘报告；报告必须是存量事故快照的确定性渲染。
- 提供案例编辑/删除端点，或覆盖同一结单周期的旧案例。
- 跨租户案例共享、跨租户相似案例、把 tenant 放进请求体/游标。
- 改 `incidents` 既有字段语义、改诊断/告警/检索默认行为、删除或跳过既有测试。
- 把案例库说成“知识库已回灌”或“端到端自动复盘”；主知识库仍是只读。

## 13. 风险与非目标

1. **案例质量**：只允许非拒答 + 有结单结论的事故归档；宁少勿滥。
2. **可见性继承**：案例继承事故的租户可见性，不新增 per-chunk auth 维度；
   这是与现有事故读模型一致的选择，不是新的权限提升。
3. **检索能力**：v1 只做 service/errorCode/关键词 SQL 匹配，不做向量召回；
   向量化案例是后续契约。
4. **评论不入报告**：评论可能含未证实信息；v1 只取时间线与结单结论。
5. **一个结单周期一个案例**：重开再结单才产生新案例；不做案例版本树。
6. **不碰主知识库**：案例要进入 RAG 语料，仍需人工/离线提升，另立契约。

## 14. 里程碑

| 阶段 | 交付 | 门槛 |
| --- | --- | --- |
| M1 | 本契约冻结 | Lead 书面冻结 |
| M2 | V14 + 报告渲染 + 案例 store/service/API + 单测 | AC-1..AC-8 |
| M3 | 前端预览/归档/案例库/相似案例 + E2E | AC-9 |
| M4 | 独立 Verifier | AC-10..AC-12 |
| M5 | Lead 签收 + 合并 | 全部 PASS |

## 15. 签收记录

**冻结：2026-11-28，Lead 书面确认「按草案冻结 report-case」。**

- 冻结范围：§4 数据模型、§5 API、§6 报告契约、§7 UI、§8 Allowed paths、
  §9 AC-1..AC-12、§12 Forbidden。
- 基线：`main@8a0a86b`；实现分支 `codex/incident-case-loop`。
- 已签收：2026-11-28，Lead 书面确认「签收 M3」；本文件不改写判定结果，
  签收记录与证据索引如下。

### R1 修订（2026-11-28，Lead 书面确认「按 R1 修订冻结」）

只改 §8 Allowed paths，不改 §9 AC 与 §12 Forbidden：

1. 增补 `plans/agent-bounded-productization-a3.md`：Lead 同轮指示「立 A3 草案」的
   独立文档，不参与本切片实现。
2. 把 `README.md` / `docs/repo-map.md` 的**测试计数**纳入允许面：
   新增测试会改变 `offline/doc_numbers.json` 的 `java_test_declarations` 派生值，
   §8 原文与 AC-11 的 doc_numbers 门闩互相矛盾；以 AC-11 为准，计数同步是门闩强制，
   不是扩大实现面。

依据：Verifier M2 报告 `plans/incident-report-case-verify.md` P1-4。

### R2 修订（2026-11-28，Lead 书面确认「按 R2 修订冻结」）

只改 §8 Allowed paths，不改 §9 AC 与 §12 Forbidden：

1. 增补 `plans/incident-report-case-verify.md`：AC-12 要求独立 Verifier 产出验收证据，
   该文件是**证据产物**，不是实现面；不列入 §8 会让每一轮复验都把「证据本身」判成越界。

依据：Verifier 第二轮报告（同文件「第二轮（HEAD 6a2a6b7）」）P1-4。

### M5 签收（2026-11-28）

- M2：PASS（第三轮，AC-1..AC-8、AC-10；P0=0、P1=0）。
- M3：PASS（第五轮，AC-9、AC-11；P0=0、P1=0）。
- 证据：`plans/incident-report-case-verify.md` 第五轮（HEAD `839c22c`）。
- ADR：`docs/adr/0050-incident-report-case-archive.md` 转 Accepted。
- 合并：`codex/incident-case-loop` → `main`。
