# 事故复盘报告 → 案例库（M2）独立验收报告

## 0. 绑定信息

- 工作树：`C:\Users\Shing\AppData\Local\Temp\opspilot-impl-rca`
- 分支：`codex/incident-case-loop`
- HEAD：`9467a970f180239354ad4c9c9fd0dd97756e8c03`
- 验收时间：2026-11-28 10:52:53 +08:00
- `git status --short`：空（本报告写入前）；写入后仅 `?? plans/incident-report-case-verify.md`
- 契约：`plans/incident-report-case-accept.md`（FROZEN v1）
- 基线：`8a0a86b`
- 说明：本报告只做只读复核；除本文件外未修改仓库源码/配置/测试，未改动契约 §15 的签收记录。

## 1. 命令与真实结果

| 命令 | 退出码 | 关键输出 |
| --- | --- | --- |
| `mvn -B "-Dtest=IncidentReportRendererTest,IncidentCaseServiceTest,IncidentCaseEndpointTest,FlywayMigrationTest" test` | 0 | `Tests run: 23, Failures: 0, Errors: 0, Skipped: 0`；`BUILD SUCCESS` |
| `mvn -B test` | 0 | `Tests run: 657, Failures: 0, Errors: 0, Skipped: 0`；`BUILD SUCCESS`（2:05 min） |
| `mvn -B -DskipTests package` | 0 | `BUILD SUCCESS`；`target/opspilot-gateway-1.0.0.jar` 95,415,536 bytes |
| `cd offline; python doc_numbers.py --check` | 0 | `OK 34 条文档数字与产物一致（53 处引用全部命中且相符）` |
| `cd offline; python -m pytest tests/ -q` | 0 | `703 passed, 1 warning in 83.40s`（warning 为测试子进程 stdout 的 GBK 解码告警，不影响退出码） |
| `git diff --check` | 0 | 无输出 |
| `git diff --stat 8a0a86b..HEAD` | 0 | 17 files changed, 1752 insertions(+), 6 deletions(-) |
| `bash scripts/check_panel_contract.sh` | 1 | `/bin/bash` 不存在（WSL relay 报 `execvpe(/bin/bash) failed: No such file or directory`）——环境限制，见 §6 |
| `git rev-parse HEAD` | 0 | `9467a970f180239354ad4c9c9fd0dd97756e8c03` |

全量测试的 surefire 汇总为 `657 / 0 / 0 / 0`；无跳过、无失败、无错误。

## 2. 独立取证（不只读实现方测试）

### 2.1 真实进程 + 临时 H2

用 `mvn -B -DskipTests package` 产出的 fat jar 启动真实进程（`127.0.0.1:18081`，`STORAGE_MODE=memory`、`DASHSCOPE_MODE=mock`、临时 H2 文件库）。用户由 H2 直接预置；JWT 由脚本按 HS256 独立签发，经真实 HTTP 调用。

### 2.2 报告哈希：H2 行 → 独立重算 → 文件哈希

归档后停服，用独立 Java JDBC 程序读取 `incident_cases`，对 `report_md` 的 UTF-8 字节重算 SHA-256，并与 `report_sha256` 比较；再把 `report_md` 导出为文件，用 PowerShell `Get-FileHash` 再算一次。

样例（A 首次归档）：

```text
case=case_b56c469d-5b09-4baf-a5ee-f201476d04ab tenant=tenant-1 incident=INC-1128-0185 bytes=1600
db_sha=b1126fab1b67f88570898820fac0c6e027e88e019f91fba3142ae70847217823
calc_sha=b1126fab1b67f88570898820fac0c6e027e88e019f91fba3142ae70847217823 MATCH=true
PowerShell Get-FileHash SHA256=b1126fab1b67f88570898820fac0c6e027e88e019f91fba3142ae70847217823
```

最终 13 条 `incident_cases` 行全部 `MATCH=true`。Schema 复核：`incident_cases columns=16`、唯一索引 `UQ_INCIDENT_CASES_PERIOD` 存在、`flyway max version=14`、`rows leaking comment/override=0`。

### 2.3 租户隔离与幂等（真实 HTTP）

HTTP 取证脚本共 59 项检查，57 项直接通过；2 项为实现方契约之外的取证脚本预期错误，已用正确构造复测通过（详见 §2.4）。关键结果：

- 跨租户（carol / tenant-2 对 tenant-1 事故）：
  - `GET /incidents/{A}/report` → `404`
  - `POST /incidents/{A}/case` → `404`
  - `GET /incidents/{A}/similar-cases` → `404`
  - `GET /cases/{caseA}` → `404`
  - `GET /cases?service=payment-service` → 只返回 tenant-2 自己的 1 条
- 幂等：A 首次归档 `201` + `caseA`；同参数重复归档 `200` + 同一 `caseA`；归档列表 `count=1`。重开再结单后新归档 `201` + 新 `caseId`；DB 中 A 最终为 2 行（首次 + 重开），不是 3 行——重复归档没有新增行。
- 权限：同租户非 manager（bob）归档 H → `403`，列表 `count=0`；`confirm=false` → `400`，列表 `count=0`。
- 追加性：`PUT /cases/{id}`、`DELETE /cases/{id}`、`DELETE /incidents/{id}/case` 均为 `405`。
- 审计：成功、越权、confirm 非法、gate 非法均落 `ev=incident`、`action=case`，detail 含 caseId/结果，不含报告正文。

### 2.4 两项取证脚本修正

1. `q=支付` 的预期写成“只命中标题”，但契约 AC-7 明确 `q` 匹配 `title/symptom`；实现把所有 symptom 含“支付”的案例都返回，行为正确。补测标题独有词 `q=重试风暴` → 只返回 B。
2. 试图在结单后 `PATCH closeNote=""` 清空结论，被既有“结单即冻结”规则 `409` 拒绝；改为“结单时就不带 closeNote”后，preview/archive 均 `409` 且不落行。该结果反过来证明结单后不能再改结论，不是案例服务缺陷。

### 2.5 AC-1 独立确定性

对同一已结单事故连续两次 `GET /incidents/{A}/report`：均 `200`；把唯一随时间变化的 `> 生成时间：...` 行替换为固定标记后，两份 Markdown 完全一致；`reportSha256` 均为 64 位十六进制；报告 1,576 bytes。生成路径代码只读事故快照/诊断/时间线，无 LLM/网络调用。

### 2.6 禁改面

- `git diff --stat 8a0a86b..HEAD -- offline/corpus offline/eval src/main/java/com/opspilot/ingest` → 空。
- `git diff --stat 8a0a86b..HEAD -- src/main/resources/policy` → 空。
- V1..V13 迁移 → 零 diff；仅新增 `V14__incident_cases.sql`。
- `Incident.java`、`IncidentService.java`、`IncidentStore.java`、`IncidentController.java` → 零 diff。
- 新案例代码仅有注释提到 ES/Qdrant/corpus；实际写路径只有 `INSERT INTO incident_cases`；`archive()` 只有 Controller 调用，无自动归档/定时归档。
- `src/main/resources/static/index.html`、`e2e/**`、`scripts/check_panel_contract.sh` → 零 diff（M3）。

## 3. AC 判定表

| AC | 判定 | 证据 |
| --- | --- | --- |
| AC-1 确定性报告 | PASS | `IncidentReportRendererTest` 3 项通过；§2.5 两次真实预览归一化后字节一致；报告无 LLM/网络调用；refs/actions 计数与快照一致（2/1）。 |
| AC-2 报告内容 | PASS | 真实报告含 `## 1`..`## 8` 八段；`## 4. 证据（2 条）`、`## 5. 只读命令（1 条，网关不执行）`；不含评论正文、不含归档请求里的标题覆盖；1,600 bytes ≤128KB。 |
| AC-3 归档门槛 | PASS | open/refuse/no-refs/无结单结论 → `409`，confirm=false → `400`，均 `count=0`；归档 A/H/B/EMPTY/C 均 `201`。 |
| AC-4 幂等与追加 | PASS | 重复归档同 caseId、`200`、列表 `count=1`；重开再结单新 case `201`，DB A=2；PUT/DELETE 均 `405`。 |
| AC-5 租户隔离 | PASS | 跨租户 preview/case/similar/detail 全 `404`；carol 列表只含 tenant-2；service/errorCode 过滤不泄漏他租户。 |
| AC-6 权限 | PASS | bob 同租户非 manager `403` 且审计 `forbidden`；manager `201`；无 token `401`；读取由 JWT `auth_level≥1` 守卫；未新增角色。 |
| AC-7 检索 | **FAIL** | q/service/errorCode/limit 边界基本正确；但 AC-7 写“相似案例最多 5 条”，实测 `similar?limit=20` 返回 6 条（见 P1-1）。契约 §5.4 又写“上限 20”，冻结文本内部冲突。 |
| AC-8 审计 | **FAIL** | 成功/越权/confirm 非法/gate 非法均落 `action=case`；但 title 超长（201 字）→ `400`、tags 11 个 → `400` 后，`/admin/audit/recent` 中新增 `action=case` 事件为 0（见 P1-3）。 |
| AC-9 UI | NOT IMPLEMENTED (M3) | `index.html`、`e2e/**`、`check_panel_contract.sh` 零 diff；按任务要求不判 FAIL，M3 才冻结该门槛。 |
| AC-10 不写主知识库 | PASS | corpus/eval/ingest 零 diff；无 ES/Qdrant 写路径；案例只写独立表；无自动归档。 |
| AC-11 回归 | PARTIAL（非 M2 门槛） | `mvn -B test` 657/0/0/0、`doc_numbers` 34/53、`git diff --check`、offline pytest 703 passed 均通过；E2E 未跑（M3），`check_panel_contract.sh` 因本机 bash 缺失无法执行（§6）。 |
| AC-12 独立验收 | PASS | 本报告由独立 Verifier 亲自跑命令、起真实进程、直读 H2 重算哈希，未采信实现方日志/自评。 |

## 4. P0/P1 问题清单

### P0

无。未发现越租户读写、数据丢失、幂等破坏或测试被弱化。

### P1-1 契约内部冲突：相似案例上限 5 vs 20

- 契约：AC-7 写“相似案例……最多 5 条”；§5.4 写 `limit=5` 且“上限 20”。
- 实现：`IncidentCaseService.MAX_SIMILAR_LIMIT = 20`，`parseLimit(limit, 5, 20)`。
- 实测：在 tenant-1 创建并归档 7 条同 `service=sim-svc`、`errorCode=SIM-1` 的案例，对源事故 `INC-1128-5817`：
  - `GET /api/v1/copilot/incidents/INC-1128-5817/similar-cases?limit=5` → `200`，`count=5`
  - `GET /api/v1/copilot/incidents/INC-1128-5817/similar-cases?limit=20` → `200`，`count=6`
- 判定：按 AC-7 字面 FAIL；按 §5.4 则实现符合。冻结文本冲突，需 Lead 裁定唯一口径后才能判定该项。

最小复现：创建 7 条同 service/errorCode 的已结单事故并逐条归档，然后调用上面的 `limit=20` 请求；返回 6 条即可复现。

### P1-2 预览门槛过严：§5.1 未要求 closeNote

- 契约 §5.1 预览门槛：已结单 + 非拒答/澄清 + answer 非空 + refs ≥1；未要求结单结论非空。`closeNote` 非空是 AC-3 的**归档**门槛。
- 实现：`preview()` 与 `archive()` 共用 `eligibleDiagnosis()`，其中包含 `isBlank(inc.closeNote())` 检查。
- 实测：`INC-1128-6896` 已结单、诊断 answer/refs 合法、`close_note=null`：
  - `GET /api/v1/copilot/incidents/INC-1128-6896/report` → `409 {"message":"结单结论为空，不能归档为案例"}`
  - `POST /api/v1/copilot/incidents/INC-1128-6896/case {"confirm":true}` → `409`（这一步符合 AC-3）
- 判定：归档门槛正确，但预览被额外收紧；按 §5.1 预览应为 `200`。P1 契约违背。

最小复现：创建事故 → `PATCH` 置 `closed` 并带合法 `diagnosisJson`、但不带 `closeNote` → `GET /report` 返回 409。

### P1-3 AC-8 审计覆盖不完整：参数校验失败不落 case 审计

- 契约 AC-8：“归档成功/越权/非法各落 `ev=incident` 审计，action 为 `case`”。
- 实测：对合法已结单事故：
  - `POST /incidents/{id}/case {"confirm":true,"title":"x"*201}` → `400`
  - `POST /incidents/{id}/case {"confirm":true,"tags":["t0"..."t10"]}` → `400`
  - 取请求前 `max_seq`，事后 `GET /api/v1/admin/audit/recent?since=<max_seq>` → 新增 `ev=incident && action=case` 事件为 **0**。
  - 同一事故 `count=0`，未落案例行。
- 代码路径：`normalizeTitle`、`normalizeTags`、`requireSize` 抛异常前没有 `audit.logIncident(..., "case", "invalid", ...)`；`confirm`/gate 非法则有审计。
- 判定：若“非法”按字面包含所有非法归档请求，AC-8 FAIL；若 Lead 将“非法”限定为 confirm/gate，则该子项可降为 P2。冻结文本没有这个限定，按严格口径判 FAIL。

最小复现：对任一合法已结单事故发 title 201 字的归档请求，记录请求前 `max_seq`，再查 `/admin/audit/recent?since=<max_seq>`；400 + 0 条 case 审计即可复现。

### P1-4 Allowed paths 越界 / §8 与 AC-11 冲突

- `git diff --name-status 8a0a86b..HEAD` 含：
  - `A plans/agent-bounded-productization-a3.md`（+131 行，不在 §8 Allowed paths；该文件在冻结提交 `920ee6f` 加入，不在实现提交 `9467a97`）
  - `M README.md`：`Java_Tests-642 → 657`、`Java 642 单测 → 657`（§8 仅允许 README 的 ADR 计数与一条能力说明）
  - `M docs/repo-map.md`：`src/test/java（642 → 657 用例）`（§8 仅允许 ADR 计数行与 incident/case 相关行）
- 这不是“顺手改文档”：`offline/doc_numbers.json` 的 `java_test_declarations` 明确把 README 三处（两行）与 repo-map 一处登记为 `@Test` 计数引用；新增 15 个测试后若不同步为 657，`doc_numbers.py --check` 会红。即 §8 的 Allowed paths 与 AC-11 的 doc_numbers 门槛互相冲突。
- 判定：P1 契约违背/契约缺口；均为文档数字，不涉及运行期数据/权限。需 Lead 修订 Allowed paths 或书面接受这三处计数更新。

## 5. 结论

**M2 FAIL。**

- P0：0
- P1：4（P1-1 AC-7 上限冲突；P1-2 preview closeNote 过严；P1-3 AC-8 参数校验审计缺口；P1-4 Allowed paths/§8 与 AC-11 冲突）
- AC-1..AC-6、AC-10 通过；AC-7、AC-8 失败；AC-9 未实现（M3）；AC-11 环境受限部分完成；AC-12 由本报告完成。
- 不签收、不合并；本报告不改写 `plans/incident-report-case-accept.md` §15 的冻结/签收记录。

## 6. 环境限制与 M3 项

- 本机 WSL/bash 不可用：`bash scripts/check_panel_contract.sh` 返回 1，错误为 `/bin/bash` 不存在；未伪造结果。
- E2E 未执行：M3 才冻结 UI/E2E 门槛；`src/main/resources/static/index.html`、`e2e/**` 零 diff。
- AC-9 UI 判 `NOT IMPLEMENTED (M3)`，不判 FAIL。
- 独立环境为临时 H2 文件库 + 真实 fat jar；所有临时脚本/DB 均在 `C:\Users\Shing\AppData\Local\Temp\m2verify-20261128`，未进入仓库。

---

## 第二轮（HEAD 6a2a6b7）

### R2.0 绑定与环境

- 工作树：`C:\Users\Shing\AppData\Local\Temp\opspilot-impl-rca`
- 分支：`codex/incident-case-loop`
- HEAD：`6a2a6b740b42852e8386d56680b9a76024b935be`
- 基线：`8a0a86b`
- `git status --short`：空（本报告写入前）；写入后仅 ` M plans/incident-report-case-verify.md`
- 验收时间：2026-11-28 17:00–17:15 +08:00
- 契约：`plans/incident-report-case-accept.md`（**FROZEN R1**；§8 已含 A3 草案与测试计数行；AC 与 Forbidden 未改）
- 环境：PowerShell；`JAVA_HOME=E:\java\jdk21`；真实 fat jar + 临时 H2 文件库
  `C:\Users\Shing\AppData\Local\Temp\m2r2-20261128\verifydb`；用户由 H2 直接预置，JWT 由本 Verifier
  按 HS256 独立签发；未采信第一轮报告中的“口头修复”或实现方自评。
- 说明：本轮只读复核；除本报告外未改源码、契约、测试或配置。

### R2.1 命令与真实结果

| 命令 | 退出码 | 关键输出 |
| --- | --- | --- |
| `mvn -B test "-Dtest=IncidentReportRendererTest,IncidentCaseServiceTest,IncidentCaseEndpointTest,FlywayMigrationTest"` | 0 | `Tests run: 26, Failures: 0, Errors: 0, Skipped: 0`；`BUILD SUCCESS` |
| `mvn -B test` | 0 | `Tests run: 660, Failures: 0, Errors: 0, Skipped: 0`；`BUILD SUCCESS` |
| `mvn -B -DskipTests package` | 0 | `BUILD SUCCESS`；`target/opspilot-gateway-1.0.0.jar` 95,415,662 bytes |
| `cd offline; python doc_numbers.py --check` | 0 | `OK 34 条文档数字与产物一致（53 处引用全部命中且相符）` |
| `cd offline; python -m pytest tests/ -q` | 0 | `703 passed, 1 warning in 136.06s`（warning 为 GBK 解码告警，不影响退出码） |
| `git diff --check` | 0 | 无输出 |
| `bash scripts/check_panel_contract.sh` | 1 | `/bin/bash` 不存在（WSL relay `execvpe(/bin/bash) failed`）——环境限制，见 R2.7 |
| `git rev-parse HEAD` | 0 | `6a2a6b740b42852e8386d56680b9a76024b935be` |
| `git status --short` | 0 | 空（本报告写入前） |

### R2.2 P1-1 相似案例上限：**CLOSED**

真实进程（18082，memory/mock）中创建 8 条同 `service=sim-svc`、`errorCode=SIM-1` 的事故，
逐条结单并归档；随后对 `INC-1128-9972` 调用相似案例接口：

```text
GET /api/v1/copilot/cases?service=sim-svc&errorCode=SIM-1&limit=50 -> 200, count=8
GET /api/v1/copilot/incidents/{id}/similar-cases?limit=20 -> 200, count=5
GET /api/v1/copilot/incidents/{id}/similar-cases?limit=5  -> 200, count=5
GET /api/v1/copilot/incidents/{id}/similar-cases?limit=21 -> 400 {"code":"HTTP_400","message":"limit 必须在 1..20"}
```

- `limit=20` 不是 400，且返回条数为 5，满足 AC-7“最多 5 条”。
- 受理区间为 1..20，满足 §5.4“上限 20”；实现取 `min(limit,5)`，不再有第一轮的 5/20 冲突。
- DB 复核：`SELECT COUNT(*) ... service='sim-svc' AND error_code='SIM-1'` = 8。

### R2.3 P1-2 预览门槛：**CLOSED**

创建事故 `INC-1128-8107`，结单时**不带** `closeNote`，诊断 answer 非空、refs=2、gate=none：

```text
GET  /api/v1/copilot/incidents/INC-1128-8107/report
  -> 200, markdown 956 bytes, reportSha256=763a912d82628952a33653ed3da688aac900d40af64d04b9f192ed9a4d806ada
POST /api/v1/copilot/incidents/INC-1128-8107/case {"confirm":true}
  -> 409 {"code":"HTTP_409","message":"结单结论为空，不能归档为案例"}
GET  /api/v1/copilot/cases?q=预览无结单结论 -> 200, count=0
```

- 预览按 §5.1 只要求“已结单 + 非拒答 + answer 非空 + refs≥1”，不再被 `closeNote` 额外收紧。
- 归档仍按 AC-3 拒绝空结单结论；DB 独立复核该事故在 `incident_cases` 中为 **0 行**。

### R2.4 P1-3 参数审计：**CLOSED**

对合法已结单事故 `INC-1128-3085`（服务 `audit-svc`/`AUD-1`）执行两次非法归档：

```text
先取 GET /api/v1/admin/audit/recent?since=0&limit=200 -> max_seq=32
POST /incidents/{id}/case {"confirm":true,"title":"x"*201}
  -> 400 {"code":"HTTP_400","message":"title 超长（上限 200）"}
POST /incidents/{id}/case {"confirm":true,"tags":["t0"..."t10"]}
  -> 400 {"code":"HTTP_400","message":"标签最多 10 个"}
GET  /api/v1/admin/audit/recent?since=32&limit=200
  -> 新增 ev=incident && action=case 共 2 条，outcome 均为 invalid
GET  /api/v1/copilot/cases?q=参数校验审计单 -> 200, count=0
```

- 两条参数校验失败各新增 1 条 `action=case`、`outcome=invalid` 审计，满足 AC-8“非法各落审计”。
- 审计详情不含报告正文；案例行数 0；DB 独立复核该事故为 **0 行**。

### R2.5 P1-4 Allowed paths：**OPEN（残留 1 路径）**

按 R1 后 §8 逐路径比对 `git diff --name-status 8a0a86b..HEAD`：

| 路径 | 判定 | 依据 |
| --- | --- | --- |
| `README.md` | 允许 | §8 R1 允许 ADR 计数、测试计数；diff 仅 `642→660`、`49→50` |
| `docs/repo-map.md` | 允许 | 仅测试计数 `642→660`、ADR 计数 `49→50` 与 0050 行 |
| `docs/CONTEXT.md` | 允许 | 仅新增“复盘报告/事故案例/案例库”术语 |
| `docs/adr/0050-incident-report-case-archive.md` | 允许 | §8 新增 ADR，状态 Proposed |
| `plans/agent-bounded-productization-a3.md` | 允许 | R1 §8 增补项 |
| `plans/incident-report-case-accept.md` | 允许 | §8 第 1 条（本文件） |
| `plans/incident-report-case-verify.md` | **不允许** | §8 无此路径；由 `87a0a97` 新增 165 行 |
| `src/main/java/com/opspilot/incident/**`（6 个新增文件） | 允许 | §8 |
| `src/main/resources/db/migration/V14__incident_cases.sql` | 允许 | §8 |
| `src/test/java/com/opspilot/auth/FlywayMigrationTest.java` | 允许 | §8（迁移计数断言） |
| `src/test/java/com/opspilot/incident/**`（3 个新增文件） | 允许 | §8 |

- 第一轮点名的三处实现面已由 R1 关闭：A3 草案、README/repo-map 测试计数均在 §8 允许面内。
- 仍越界的是 `plans/incident-report-case-verify.md`：它是 Verifier 的报告产物，不是实现代码；
  但在 HEAD 中已被 `87a0a97` 提交，因而出现在 `8a0a86b..HEAD` 的 diff 中，而 §8 未列出该路径。
- 该残留不涉及运行期代码/数据/权限，只影响 Allowed paths 的闭合判定；冻结 §8 未给 Verifier
  报告路径豁免，故按严格口径记 OPEN。最小复核命令：

```text
git diff --name-status 8a0a86b..HEAD -- plans/incident-report-case-verify.md
# A plans/incident-report-case-verify.md
```

### R2.6 独立 DB / 哈希 / 租户 / 幂等回归

停止真实进程后，用独立 Java JDBC 程序直读 H2，对所有 `incident_cases.report_md` 的 UTF-8
字节重算 SHA-256：

```text
TOTAL_CASES=8 MISMATCH=0
case=case_c3aaac1c-... bytes=1504 db_sha=2c44d7b4bd95cc3eeff6a5607d1e6d17798e4e21e8bfcd54c97c06cdfe43d451
  calc_sha=2c44d7b4bd95cc3eeff6a5607d1e6d17798e4e21e8bfcd54c97c06cdfe43d451 MATCH=true
PowerShell Get-FileHash SHA256=2c44d7b4bd95cc3eeff6a5607d1e6d17798e4e21e8bfcd54c97c06cdfe43d451
incident_cases_columns=16
unique_index_present=true
flyway_max_version=14
sim-svc/SIM-1=8
P1-2 rows=0
P1-3 rows=0
duplicate period groups=0
rows_leaking_comment_or_override=0
```

真实 HTTP 回归：

```text
跨租户（carol/tenant-2 访问 tenant-1 事故）：
  preview -> 404；archive -> 404；similar -> 404；case detail -> 404
重复归档（同一事故、同一结单周期）：
  POST /case -> 200，caseId 与首次相同；列表仍为 8 条，未新增行
```

### R2.7 硬性禁令与禁改面

| 检查项 | 判定 | 证据 |
| --- | --- | --- |
| 改/删/弱化既有断言 | PASS | `git diff 8a0a86b..HEAD -- src/test` 无 `-@Test`、无 `-assert`、无 `@Disabled` |
| 跳过测试不记录 | PASS | `mvn -B test`：`Skipped: 0`；窄测 `Skipped: 0` |
| 关闭 lint/typecheck 消警 | PASS | 无构建配置/lint 配置改动 |
| 触碰 Forbidden 目录 | PASS | `offline/corpus`、`offline/eval`、`src/main/resources/policy`、`ingest` 均零 diff |
| 改 `incidents` 既有字段语义 | PASS | `Incident.java` / `IncidentService.java` / `IncidentStore.java` / `IncidentController.java` 零 diff |
| 改 V1–V13 迁移 | PASS | 仅新增 `V14__incident_cases.sql` |
| 运行期写 ES/Qdrant/corpus | PASS | 新案例代码仅注释提到 ES/Qdrant/corpus；写路径只有 `INSERT INTO incident_cases` |
| 自动归档 | PASS | `archive()` 唯一调用点是 `IncidentCaseController`；案例类无 `@Scheduled`/启动钩子 |
| 提供编辑/删除端点 | PASS | Controller 仅 4 个 GET + 1 个 POST；无 PUT/DELETE/PATCH |
| Implementer 自宣通过 / 无签收合并 | PASS | HEAD 仍在 `codex/incident-case-loop`；本报告不改 §15 签收记录 |
| 跨租户共享/tenant 入请求体 | PASS | 跨租户四端点 404；tenant 只来自 JWT |

### R2.7.1 本轮 Acceptance criteria 覆盖

| Criterion | 结果 | 证据出处 |
| --- | --- | --- |
| AC-7 相似案例“最多 5 条” | PASS | R2.2：`limit=20` → 200/count=5；`limit=5` → 5；`limit=21` → 400 |
| §5.1 预览门槛不含 closeNote | PASS | R2.3：`GET /report` → 200；同事故 `POST /case` → 409；DB 0 行 |
| AC-8 非法归档落审计 | PASS | R2.4：title 201 / tags 11 各 400，`since=32` 新增 2 条 `action=case`/`outcome=invalid`，DB 0 行 |
| §8 Allowed paths | **FAIL** | R2.5：`plans/incident-report-case-verify.md` 不在 §8，仍出现在 `8a0a86b..HEAD` |
| AC-11 回归 | PASS（panel 环境受限） | R2.1：`mvn test` 660/0/0/0、offline 703 passed、doc_numbers 34/53、`git diff --check` 0；`check_panel_contract.sh` 因 bash 缺失未执行 |
| AC-12 独立验收 | PASS | 本 Verifier 亲跑命令、真实进程 HTTP、直读 H2 重算哈希；未采信实现方日志/自评 |

### R2.8 结论

**M2 FAIL。**

- P1-1 相似案例上限：**CLOSED**
- P1-2 预览门槛：**CLOSED**
- P1-3 参数审计：**CLOSED**
- P1-4 Allowed paths：**OPEN**，唯一残留 `plans/incident-report-case-verify.md`（Verifier 报告产物，
  被 `87a0a97` 提交进 HEAD，§8 未列该路径）
- P0：0
- 剩余 P1：1（P1-4 路径闭合）
- 功能/回归命令全部退出码 0；本轮不签收、不合并，不改写契约 §15。

### R2.9 环境限制与未覆盖项

- `bash scripts/check_panel_contract.sh` 因本机 WSL `/bin/bash` 缺失无法执行（退出码 1，未伪造结果）。
- E2E 未执行：M3 才冻结 UI/E2E 门槛；`src/main/resources/static/index.html`、`e2e/**`、
  `scripts/check_panel_contract.sh` 在 `8a0a86b..HEAD` 均零 diff。
- 本轮独立环境为临时 H2 文件库 + 真实 fat jar；脚本/DB/JWT 均在
  `C:\Users\Shing\AppData\Local\Temp\m2r2-20261128`，未进入仓库。

---

## 第三轮（HEAD 76d5f24）收尾

### R3.0 绑定

- 工作树：`C:\Users\Shing\AppData\Local\Temp\opspilot-impl-rca`
- 分支：`codex/incident-case-loop`
- HEAD：`76d5f24ef04f1a023bbbbc830f91215fd7a9e893`
- 基线：`8a0a86b`
- `git status --short`：空（本报告写入前）；写入后仅 ` M plans/incident-report-case-verify.md`
- 执行时间：2026-11-28 19:02 +08:00
- 范围：只做 R2 契约回填后的收尾核对；按 Lead 指示**不重跑全量**。
- 说明：除本报告外未改源码、契约、测试或配置；不签收。

### R3.1 R2 提交范围

```text
git show --stat 76d5f24
76d5f24 docs(contract): R2 纳入独立验收证据；回填第二轮复验报告
 plans/incident-report-case-accept.md |  14 ++-
 plans/incident-report-case-verify.md | 187 +++++++++++++++++++++++++++++++++++
 2 files changed, 199 insertions(+), 2 deletions(-)
```

```text
git diff --name-status 6a2a6b7..76d5f24
M  plans/incident-report-case-accept.md
M  plans/incident-report-case-verify.md

git diff --name-status 6a2a6b7..76d5f24 -- src e2e scripts offline
# 空
```

- `git log`：`76d5f24` 的父提交是 `6a2a6b7`（R2 提交在 R1 之后）。
- 本提交只有两份文档；代码、测试、迁移、E2E、offline 均零 diff。
- `plans/incident-report-case-verify.md` 的 R2 段落与上一轮 Verifier 产物一致：
  写入前 `git hash-object` 与 `HEAD:plans/incident-report-case-verify.md` 均为
  `17aaa20ce67f6e7f5d1e72a9c98524113a3305bb`，`git diff HEAD --` 为空。

### R3.2 P1-4 按 R2 后 §8 重判：**CLOSED**

R2 §8 已增补：

```text
- `plans/incident-report-case-verify.md`（R2：AC-12 要求的独立验收证据；只读产物，不参与实现）
```

重新逐路径比对 `git diff --name-status 8a0a86b..HEAD`：

| 路径组 | 判定 |
| --- | --- |
| `README.md`、`docs/CONTEXT.md`、`docs/repo-map.md`、`docs/adr/0050-*.md` | 允许（R1/R2 §8） |
| `plans/agent-bounded-productization-a3.md` | 允许（R1 §8） |
| `plans/incident-report-case-accept.md` | 允许（§8 第 1 条） |
| `plans/incident-report-case-verify.md` | 允许（R2 §8 新增） |
| `src/main/java/com/opspilot/incident/**`（6 个新增文件） | 允许 |
| `src/main/resources/db/migration/V14__incident_cases.sql` | 允许 |
| `src/test/java/com/opspilot/auth/FlywayMigrationTest.java` | 允许 |
| `src/test/java/com/opspilot/incident/**`（3 个新增文件） | 允许 |

- 18 个变更路径全部落在 R2 后 §8 内，无越界路径。
- Forbidden 面复核：`offline/corpus`、`offline/eval`、`src/main/resources/policy`、
  `src/main/java/com/opspilot/ingest` 在 `8a0a86b..HEAD` 零 diff。
- 第一轮 P1-4 的唯一残留 `plans/incident-report-case-verify.md` 现已被 R2 §8 明确纳入；
  **P1-4 CLOSED**。

### R3.3 R1/R2 契约修订范围抽查

```text
git diff 87a0a97..76d5f24 -- plans/incident-report-case-accept.md
@@ -1,6 +1,6 @@      # 标题 / 状态行：FROZEN v1 → FROZEN v1 + R1 + R2
@@ -161,9 +161,11 @@ # §8 Allowed paths：R1/R2 两条增补
@@ -260,3 +262,25 @@ # §15 签收记录：R1/R2 两条修订记录
```

- `§9 Acceptance criteria`、`§12 Forbidden` 及其余章节零 diff；R1/R2 的修订文字均声明
  “只改 §8 Allowed paths，不改 §9 AC 与 §12 Forbidden”。
- 标题/状态行是版本标记（FROZEN R2），不属于 AC/Forbidden 变更；除这三处外无其他契约改动。

### R3.4 结论

**M2 PASS。**

- P0：0
- P1：0（P1-1/P1-2/P1-3 已在第二轮 CLOSED；P1-4 本轮 CLOSED）
- 第二轮 M2 FAIL 的唯一原因 P1-4 路径缺口已由 R2 §8 消除；第二轮的功能/回归证据不变。
- 依据：R2 后 §8 已覆盖全部 18 个变更路径；本提交未改代码/测试/迁移，第二轮的功能与
  回归证据继续有效，按指示未重跑全量。
- 未覆盖/环境限制：`bash scripts/check_panel_contract.sh` 仍因本机 WSL `/bin/bash` 缺失
  无法执行；E2E 属 M3/M4 门槛，未在本轮重跑。本报告不把环境限制算作代码通过。
- 不签收、不合并；本报告不改写契约 §15 的签收记录。

---

## 第四轮（HEAD 67e86f9，M3 / AC-9 + AC-11）

### 4.0 绑定与基线

- 工作树：`C:\Users\Shing\AppData\Local\Temp\opspilot-impl-rca`
- 分支：`codex/incident-case-loop`
- 被验 HEAD：`67e86f9ee09b31bb54e8e77f0c92abbcbf85b00b`
- 基线：`main@8a0a86b`
- 契约：`plans/incident-report-case-accept.md`（**FROZEN R2**）
- 执行时间：2026-11-28 20:29–20:42 +08:00
- 验证开始时 `git status --short`：**空**
- 说明：本报告写入后仅 `plans/incident-report-case-verify.md` 变化；未改源码、测试、
  配置、契约，不签收、不合并、不推送。

### 4.1 逐条命令原始结果

| # | 命令 | 退出码 | 关键输出 |
| --- | --- | --- | --- |
| 1 | `mvn -B test "-Dtest=IncidentReportRendererTest,IncidentCaseServiceTest,IncidentCaseEndpointTest,FlywayMigrationTest"` | 0 | `Tests run: 26, Failures: 0, Errors: 0, Skipped: 0`；`BUILD SUCCESS` |
| 2 | `mvn -B test` | 0 | `Tests run: 660, Failures: 0, Errors: 0, Skipped: 0`；`BUILD SUCCESS` |
| 3 | `mvn -B -DskipTests package` | 0 | `BUILD SUCCESS`；`target/opspilot-gateway-1.0.0.jar` 95,418,516 bytes |
| 4 | `python -m pytest e2e -q` | 0 | `6 passed in 25.54s` |
| 5 | `python -m pytest offline\tests -q` | 0 | `703 passed, 1 warning in 80.38s`（GBK 解码告警，不影响退出码） |
| 6 | `python offline\doc_numbers.py --check` | 0 | `OK 34 条文档数字与产物一致（53 处引用全部命中且相符）` |
| 7 | `bash scripts/check_panel_contract.sh` | 0 | `OK：面板契约十层一致（路径 admin+copilot+auth / 指标双向 / state 键集 / actuator 暴露面 / ev.sub 转义 / SSE 帧 / 请求体字段 / L1 来源标识）` |
| 8 | `git diff --check` | 0 | 无输出 |
| 9 | `git status --short` | 0 | 空（本报告写入前） |
| 10 | `git rev-parse HEAD` | 0 | `67e86f9ee09b31bb54e8e77f0c92abbcbf85b00b` |

### 4.2 AC-9 逐项结论

| 检查项 | 结论 | 证据 |
| --- | --- | --- |
| 已结单详情有「生成复盘报告」 | PASS | `index.html:2644-2646` 仅在 `status === 'closed'` 分支渲染 `data-act="previewreport"`；E2E `test_report_to_case_roundtrip` 真实点击并通过；浏览器探针在已结单详情看到该按钮。 |
| 预览后才出现「归档为案例」 | PASS | `renderReportPreview()` 在成功 GET `/report` 后才渲染 `data-act="archivecase"`；E2E 点击预览 → 归档通过。归档后再打开显示「已归档为案例」与「查看案例」。 |
| 非管理者看不到归档按钮 | PASS | `canArchive()`（`index.html:2878-2882`）要求 `platform` 或 `created_by`/`owner`；真实浏览器以 `e2e-peer`（sre，非平台、非创建人/负责人）预览同一事故：`#reportFoot [data-act="archivecase"]` 数量 = **0**，页脚文案「归档仅限创建人 / 负责人 / 平台管理员」。 |
| 服务端仍强制拒绝越权归档 | PASS | 真实 HTTP：`e2e-peer` 对已结单事故 `POST /api/v1/copilot/incidents/{id}/case` → `403 {"message":"只有创建人、负责人或平台管理员可以归档案例"}`，随后案例列表 `count=0`；`IncidentCaseServiceTest:185-188` 仍断言 `FORBIDDEN` 且落 `case/forbidden` 审计；`IncidentCaseService.java:272-277` 权限口径未变。 |
| 案例库可搜索、可打开详情 | PASS | E2E：打开案例库、按标题搜索、计数 1、点击条目后 `#caseBody` 出现「事故复盘报告」「边界声明」；独立浏览器探针同样得到 `#caseDialog` 可见、详情正文已渲染。 |
| 相似案例最多展示 3 条 | PASS | `ensureSimilar()` 将返回切片为 `.slice(0, 3)`，`similarCasesCard()` 再 `.slice(0, 3)`；真实浏览器中归档 6 条同类案例后，卡片条目数 = **3**。 |
| 相似案例可点开 | **FAIL** | 真实浏览器：在事故详情「相似案例」卡片点击任一条目 1.5s 后，`document.getElementById('caseDialog').open === false`、`#caseDialog` 不可见，只有隐藏的 `#caseBody` 被填充。原因：`openCase()`（`index.html:2942-2958`）只写入 dialog 内容，未调用 `showModal()`；`data-case` 点击分派（`index.html:4155-4156`）直接 `openCase()` 后返回。P1-1。 |
| 空态/错误态：未结单 | **FAIL（§7 字面缺口）** | 真实浏览器打开未结单详情：`#wsHead [data-act="previewreport"]` 数量 = 0，页面没有任何「需先结单/未结单不能生成复盘报告」文案；`index.html` 中「复盘」相关文案仅在已结单按钮、案例库/相似案例空态与预览错误提示。§7 要求未结单也有明确文案。P1-2。 |
| 空态/错误态：拒答/澄清 | PASS | 真实浏览器点击预览：`HTTP 409 · 拒答/澄清的诊断不能归档为案例` + 「只有『已结单 + 非拒答/澄清 + 有结论 + 有引用』…」文案。 |
| 空态/错误态：无诊断 | PASS | 真实浏览器点击预览：`HTTP 409 · 事故没有诊断快照，不能生成复盘报告` + 同上引导文案。 |
| 空态/错误态：无相似案例 | PASS | 真实浏览器打开无同类案例的事故：卡片文案「还没有同类案例。结单后归档本次复盘，下一次就能在这里看到。」 |
| 案例库空态/错误态 | PASS | 真实浏览器搜索不存在关键词：`没有匹配的案例。结单后在事故单详情生成复盘报告并归档，案例会出现在这里。`；加载失败分支渲染「案例库加载失败：…」（代码审查）。 |
| 不重做页面布局、不新增独立路由 | PASS | diff 仅新增两个 `<dialog>`、案例库/报告相关 JS/CSS 与点击分派；无路由表/hash 路由/页面级切换；未重排既有布局。 |

### 4.3 AC-11 逐项结论

| 检查项 | 结论 | 证据 |
| --- | --- | --- |
| `mvn -B test` 全绿 | PASS | 660 / 0 / 0 / 0，`BUILD SUCCESS`，退出码 0。 |
| E2E 全绿 | PASS | `6 passed in 25.54s`，退出码 0；新增旅程 `e2e/test_incident_case.py` 真实浏览器完成预览 → 归档 → 案例库搜索 → 详情 → 相似案例可见。 |
| offline Python 测试全绿 | PASS | `703 passed, 1 warning in 80.38s`，退出码 0；无 failed。 |
| `doc_numbers --check` | PASS | `OK 34 条 … 53 处引用`，退出码 0。 |
| 面板契约 | PASS | `OK：面板契约十层一致`，退出码 0。 |
| `git diff --check` / 起始工作区 | PASS | 无输出、退出码 0；验证开始时 `git status --short` 为空。 |
| 不删除/跳过/弱化既有断言 | PASS | `git diff 8a0a86b..HEAD -- '*Test*' 'offline/tests/**' 'e2e/**'` 仅新增 `IncidentCase*Test`、`e2e/test_incident_case.py` 与 `FlywayMigrationTest` 追加断言；无 `-@Test`、`-assert`、`@Disabled`；新增行扫描无 `@Disabled`/`@Ignore`/`assumeTrue`/`skip`；`Skipped: 0`。 |
| `offline/tests/test_console_contract.py` 零改动 | PASS | `git diff --name-status 8a0a86b..HEAD -- offline/tests/test_console_contract.py` 无输出；实现把相似案例卡片放在时间线之后，既有「诊断 → 讨论 → 时间线」断言未被破坏（offline 703 passed 亦佐证）。 |
| `offline/doc_numbers.json` 未被修改 | PASS | `git diff --name-status 8a0a86b..HEAD -- offline/doc_numbers.json` 无输出；门闩本体仍由原文件现算。 |

### 4.4 M2 已验项回归确认

- 切片范围：`9296733` 仅追加 `plans/incident-report-case-verify.md`（93 行）；
  `67e86f9` 仅改 6 个文件（README、repo-map、e2e README、新增 E2E、面板脚本、
  `index.html`）。
- `git diff 76d5f24..67e86f9 -- src/main/java src/main/resources/db`：空。
  M2 的 Java/DB/API 实现未被 M3 改动。
- 全量 `mvn -B test` 660 绿、专用 26 项窄测绿；E2E 6 绿；offline 703 绿。
  M2 已验的 AC-1..AC-8、AC-10 未出现由本切片引入的回归。

### 4.5 Allowed paths / Forbidden 核对

`git diff 8a0a86b..HEAD --name-status` 共 22 个路径，逐项对照 FROZEN R2 §8：

| 路径 | 判定 |
| --- | --- |
| `README.md` | 允许（仅 `Playwright E2E 5 条 → 6 条` 与旅程名，测试计数） |
| `docs/repo-map.md` | 允许（仅 e2e 行五条 → 六条，测试/能力描述） |
| `docs/CONTEXT.md`、`docs/adr/0050-incident-report-case-archive.md` | 允许 |
| `e2e/README.md`、`e2e/test_incident_case.py` | 允许（`e2e/**`） |
| `plans/agent-bounded-productization-a3.md`、`plans/incident-report-case-accept.md`、`plans/incident-report-case-verify.md` | 允许（§8 第 1 条 / R1 / R2） |
| `scripts/check_panel_contract.sh` | 允许（新增面板键同步） |
| `src/main/java/com/opspilot/incident/IncidentCase*.java`、`IncidentReportRenderer.java` | 允许（`incident/**`） |
| `src/main/resources/db/migration/V14__incident_cases.sql` | 允许 |
| `src/main/resources/static/index.html` | 允许 |
| `src/test/java/com/opspilot/auth/FlywayMigrationTest.java` | 允许（迁移计数/结构断言） |
| `src/test/java/com/opspilot/incident/IncidentCase*Test.java`、`IncidentReportRendererTest.java` | 允许（`incident/**`） |

Forbidden 核对（均零 diff）：

```text
git diff --stat 8a0a86b..HEAD -- offline/corpus offline/eval \
  src/main/resources/policy src/main/java/com/opspilot/ingest
# 无输出

git diff --stat 8a0a86b..HEAD -- \
  src/main/java/com/opspilot/incident/Incident.java \
  src/main/java/com/opspilot/incident/IncidentService.java \
  src/main/java/com/opspilot/incident/IncidentStore.java \
  src/main/java/com/opspilot/incident/IncidentController.java
# 无输出
```

- 未改 V1–V13 迁移；仅新增 V14。
- 未新增编辑/删除端点；Controller 仍只有 GET/POST。
- 未引入自动归档；`archive()` 唯一入口仍是 Controller。
- 未把案例写入 ES/Qdrant/corpus；M3 只改前端与 E2E。

### 4.6 P0/P1 列表

**P0：0**

**P1-1 相似案例条目点击不打开案例详情（AC-9「可点开」失败）**

- 代码：`src/main/resources/static/index.html:2942` `openCase()` 只写 `#caseBody`/
  `#caseFoot`，没有 `document.getElementById('caseDialog').showModal()`；
  `index.html:4155-4156` 的 `data-case` 分派调用后直接 `return`。
- 真实浏览器最小复现：
  1. owner 创建并归档案例 A（`service=probe-svc-*`、`errorCode=PROBE-1`）；
  2. owner 创建并结单事故 B（同 service/errorCode）；
  3. 浏览器登录 owner → 已结单筛选 → 打开 B → 等待「相似案例」卡片出现；
  4. 点击卡片内任一条目，等待 1.5s。
- 实测输出：

```text
[similar-b] items = 3
[similar-click] dialog.open = False
[similar-click] dialog visible = False
[similar-click] caseBody = 'case_...事故单 INC-...归档'
```

- 影响：从事故详情无法打开相似案例；同一根因也使报告预览中已归档状态的
  「查看案例」按钮只填充隐藏 dialog。案例库内的条目不受影响（dialog 已打开），
  因此现有 E2E 只断言相似卡片可见、不点击条目，未能拦住此缺陷。

**P1-2 未结单缺少 §7 要求的明确文案（AC-9 空态缺口）**

- 契约 §7：「空态/错误态：未结单、拒答、无诊断、无相似案例都要有明确文案」。
- 实现：未结单详情只隐藏「生成复盘报告」，没有说明「需先结单才能生成复盘报告」。
  真实浏览器探针：

```text
[open-inc] preview buttons = 0
[open-inc] head text = '事故单 / INC-... / 诊断与处置\n探针未结单-...\n待诊断\n...'
```

- 页面中的「结单后归档本次复盘…」只出现在相似案例空态（且要求事故有
  service/errorCode），不是未结单报告入口的文案。
- 影响：字面 AC-9 未覆盖；不影响数据/权限。

### 4.7 结论

**M3 FAIL。**

- P0：0
- P1：2（P1-1 相似案例不可点开；P1-2 未结单无明确文案）
- AC-9：FAIL（相似案例点击、未结单文案两项未满足；其余 UI 项 PASS）
- AC-11：PASS（全部命令退出码 0；无删除/跳过/弱化断言）
- AC-1..AC-8、AC-10：未见本切片回归
- AC-12：本报告由独立 Verifier 亲跑命令、真实浏览器与真实 HTTP 取证，未采信
  实现方日志/自评
- 不签收、不合并；本报告不改写契约 §15 的签收记录

### 4.8 环境与临时产物

- 全部验证命令在本机真实执行；Playwright Chromium 可用，E2E 6 条真实跑通。
- 独立浏览器/HTTP 探针位于 `%TEMP%\m3-ac9-probe.py`、`%TEMP%\m3-ac9-states.py`、
  `%TEMP%\m3-ac9-auth.py`，临时 H2/工作目录由 `e2e/helpers.start_server()` 创建并在
  结束时删除，未进入仓库。
- 唯一仓库改动是本报告；写入后 `git status --short` 应为
  ` M plans/incident-report-case-verify.md`。

---

## 第五轮（HEAD 839c22c，M3 P1 复验）

### 5.0 绑定与基线

- 工作树：`C:\Users\Shing\AppData\Local\Temp\opspilot-impl-rca`
- 分支：`codex/incident-case-loop`
- 被验 HEAD：`839c22c4d9a5d987ac3c900da70553533015b4ce`
- 上一被验 HEAD：`67e86f9ee09b31bb54e8e77f0c92abbcbf85b00b`
- 基线：`main@8a0a86b`
- 契约：`plans/incident-report-case-accept.md`（**FROZEN R2**）
- 执行时间：2026-11-28 20:53–20:59 +08:00
- 验证开始时 `git status --short`：**空**
- 说明：本报告写入后仅 `plans/incident-report-case-verify.md` 变化；未改源码、测试、
  配置、契约，不签收、不合并、不推送。

### 5.1 逐条命令原始结果

| # | 命令 | 退出码 | 关键输出 |
| --- | --- | --- | --- |
| 1 | `mvn -o -B -DskipTests package` | 0 | `BUILD SUCCESS`；`target/opspilot-gateway-1.0.0.jar` 95,418,547 bytes，mtime `2026-11-28T20:53:52+08:00` |
| 2 | `mvn -B test` | 0 | `Tests run: 660, Failures: 0, Errors: 0, Skipped: 0`；`BUILD SUCCESS` |
| 3 | `python -m pytest e2e -q` | 0 | `6 passed in 27.86s`（使用步骤 1 重建后的 jar） |
| 4 | `python -m pytest offline\tests -q` | 0 | `703 passed, 1 warning in 75.76s`（GBK 解码告警，不影响退出码） |
| 5 | `python offline\doc_numbers.py --check` | 0 | `OK 34 条文档数字与产物一致（53 处引用全部命中且相符）` |
| 6 | `bash scripts/check_panel_contract.sh` | 0 | `OK：面板契约十层一致（路径 admin+copilot+auth / 指标双向 / state 键集 / actuator 暴露面 / ev.sub 转义 / SSE 帧 / 请求体字段 / L1 来源标识）` |
| 7 | `git diff --check` | 0 | 无输出 |
| 8 | `git status --short` | 0 | 空（本报告写入前） |
| 9 | `git rev-parse HEAD` | 0 | `839c22c4d9a5d987ac3c900da70553533015b4ce` |

**关键前提已满足**：E2E 前亲自执行了 `mvn -o -B -DskipTests package` 并确认
`BUILD SUCCESS`；jar 的 mtime 晚于 HEAD 检出时间，E2E 不是复用旧静态资源。

### 5.2 修复 diff 审核

```text
git diff 67e86f9..839c22c --stat
 e2e/test_incident_case.py            |  26 +++++-
 plans/incident-report-case-verify.md | 175 +++++++++++++++++++++++++++++++++++
 src/main/resources/static/index.html |   5 +-
 3 files changed, 201 insertions(+), 5 deletions(-)
```

- `8dbfe77`：仅新增 `plans/incident-report-case-verify.md` 175 行（第四轮报告），
  无代码。
- `839c22c`：仅 `e2e/test_incident_case.py`（26+/5-）与
  `src/main/resources/static/index.html`（5+/1-）。
- 无无关改动；无新增依赖/配置/路由。
- 删除行扫描（`^-.*(@Test|assert|expect\(|@Disabled|skip|assumeTrue)`）为空；
  E2E 仅把 `_closed_incident` 重构为 `_close_incident` + 包装函数，既有预览/归档/
  搜索/详情/相似断言全部保留，并新增门槛文案与相似案例点击断言。

### 5.3 P1-1 相似案例不可点开：**CLOSED**

- 代码：`src/main/resources/static/index.html:2944-2945`
  `const d = $('caseDialog'); if (!d.open) d.showModal();`，在加载详情前先打开 dialog。
- 真实浏览器（独立探针，非实现方日志）：打开同 service/errorCode 的已归档案例与
  已结单事故，点击「相似案例」卡片中的 `[data-case]` 条目：

```text
[P1-1] archive A -> 201
[P1-1] dialog.open = True
[P1-1] dialog visible = True
[P1-1] body has report = True
```

- E2E 新增断言（`e2e/test_incident_case.py:93-95`）也实际点击相似条目并断言
  `#caseDialog` 可见、`#caseBody` 含「事故复盘报告」；本轮 `6 passed`。
- 回归：案例库内打开详情仍正常（dialog 已打开时 `if (!d.open)` 不重复
  `showModal()`），探针 `[library] detail = True`；相似案例仍最多 3 条
  （探针 `[max-3] count = 3`）。

### 5.4 P1-2 未结单无明确文案：**CLOSED**

- 代码：`src/main/resources/static/index.html:2651` 在未结单 actions 中输出
  `<span class="note" data-testid="report-gate-note">未结单：结单后才能生成复盘报告并归档为案例。</span>`。
- 真实浏览器（独立探针）：打开未结单事故详情：

```text
[P1-2] count = 1
[P1-2] visible = True
[P1-2] text = '未结单：结单后才能生成复盘报告并归档为案例。'
[P1-2] computed = {'display': 'block', 'visibility': 'visible', 'opacity': '1',
                   'w': 308, 'h': 21.6875}
[P1-2] preview buttons = 0
[P1-2] note on closed incident = 0
[P1-2] preview on closed = 1
```

- 该文案是真实可见 DOM 节点：`display:block`、`visibility:visible`、`opacity:1`、
  有实际宽高；不是隐藏元素、不是仅存在于 CSS/注释。结单后该节点消失，预览按钮出现，
  语义与 §7 一致。
- E2E 在 UI 中先选中进行中事故单并断言文案可见（`test_incident_case.py:47-51`），
  再走 API 结单继续原旅程；本轮 `6 passed`。

### 5.5 AC-9 其余项未回归

| 检查项 | 结论 | 本轮证据 |
| --- | --- | --- |
| 已结单显示「生成复盘报告」 | PASS | 探针结单后 `preview on closed = 1`；E2E 点击预览成功。 |
| 预览后才显示「归档为案例」 | PASS | E2E 预览 → 归档 → 「已归档为案例」；修复未触碰该路径。 |
| 非管理者看不到归档按钮 | PASS | 真实浏览器 `e2e-peer`：`[peer] archive buttons = 0`，页脚「归档仅限创建人 / 负责人 / 平台管理员」。 |
| 服务端仍强制拒绝越权 | PASS | 真实 HTTP：peer 归档 → `403 {"message":"只有创建人、负责人或平台管理员可以归档案例"}`；案例列表 `count=0`。 |
| 案例库可搜索、可打开详情 | PASS | 探针搜索标题命中 1 条，点击后 `#caseDialog` 可见且含「事故复盘报告」；E2E 同路径通过。 |
| 相似案例最多 3 条 | PASS | 归档 6 条同类案例后，卡片 `.case-item` 数量 = 3。 |
| 相似案例可点开 | PASS | 见 §5.3，`dialog.open=True`。 |
| 空态/错误态：未结单 | PASS | 见 §5.4，明确文案可见。 |
| 空态/错误态：拒答/澄清 | PASS | 探针：`HTTP 409 · 拒答/澄清的诊断不能归档为案例` + 引导文案。 |
| 空态/错误态：无诊断 | PASS | 探针：`HTTP 409 · 事故没有诊断快照，不能生成复盘报告`。 |
| 空态/错误态：无相似案例 | PASS | 探针：「还没有同类案例。结单后归档本次复盘，下一次就能在这里看到。」 |
| 案例库空态/错误态 | PASS | 探针：「没有匹配的案例。结单后在事故单详情生成复盘报告并归档，案例会出现在这里。」；加载失败分支保留错误文案。 |
| 不重做布局、不新增独立路由 | PASS | 修复仅增加 1 个 `<span>` 与 1 行 `showModal()`；无路由/页面切换/布局改动。 |

### 5.6 AC-11 逐项结论

| 检查项 | 结论 | 证据 |
| --- | --- | --- |
| Java 全量测试 | PASS | 660 / 0 / 0 / 0，`BUILD SUCCESS`。 |
| E2E 全量 | PASS | 6 passed（新 jar）。 |
| offline Python | PASS | 703 passed，1 条既有 GBK warning，无 failed/skipped。 |
| `doc_numbers` | PASS | 34 条 / 53 处。 |
| 面板契约 | PASS | 十层一致。 |
| `git diff --check` / 起始工作区 | PASS | 无输出、exit 0；开始时 `git status --short` 为空。 |
| 不删除/跳过/弱化既有断言 | PASS | 删除行扫描为空；`Skipped: 0`；E2E 仅新增断言。 |
| `offline/tests/test_console_contract.py` 零改动 | PASS | `git diff --name-status 8a0a86b..HEAD -- …` 无输出。 |
| `offline/doc_numbers.json` 未被修改 | PASS | 同上，无输出。 |

### 5.7 Allowed paths / Forbidden

- `git diff 8a0a86b..HEAD --name-only` 仍为 **22 个路径**，修复提交未新增路径；
  逐项均落在 FROZEN R2 §8（README/repo-map 仅测试计数与 e2e 描述、`e2e/**`、
  `plans/**`、`scripts/check_panel_contract.sh`、`incident/**`、V14、`index.html`、
  `src/test/java/com/opspilot/auth/FlywayMigrationTest.java`）。
- Forbidden 面零 diff：

```text
git diff --stat 8a0a86b..HEAD -- offline/corpus offline/eval \
  src/main/resources/policy src/main/java/com/opspilot/ingest \
  src/main/java/com/opspilot/incident/Incident.java \
  src/main/java/com/opspilot/incident/IncidentService.java \
  src/main/java/com/opspilot/incident/IncidentStore.java \
  src/main/java/com/opspilot/incident/IncidentController.java
# 无输出
```

- V1–V13 迁移零 diff；无编辑/删除端点；无自动归档；无 ES/Qdrant/corpus 写路径。

### 5.8 P0/P1 列表

- **P0：0**
- **P1-1：CLOSED**
- **P1-2：CLOSED**
- **P1 总数：0**

### 5.9 结论

**M3 PASS。**

- AC-9：PASS（两个 P1 均 CLOSED；其余 UI 项无回归）
- AC-11：PASS（全部命令退出码 0；无删除/跳过/弱化断言）
- AC-1..AC-8、AC-10：M3 修复未改 Java/DB/API，未见回归
- AC-12：本报告由独立 Verifier 亲跑命令、真实浏览器与真实 HTTP 取证，未采信
  实现方日志/自评
- P0：0；P1：0
- 不签收、不合并、不推送；本报告不改写契约 §15 的签收记录

### 5.10 环境与临时产物

- 独立探针：`%TEMP%\m3r5-probe.py`（P1-1/P1-2 + 回归）、`%TEMP%\m3-ac9-states.py`
  （空态/错误态）、`%TEMP%\m3-ac9-auth.py`（越权 403）；临时 H2/工作目录由
  `e2e/helpers.start_server()` 创建并删除，未进入仓库。
- 唯一仓库改动是本报告；写入后 `git status --short` 应为
  ` M plans/incident-report-case-verify.md`。
