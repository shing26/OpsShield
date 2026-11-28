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
