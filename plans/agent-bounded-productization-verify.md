# A3 独立验收报告

## 第一轮（HEAD 8849324，A3-M2 / AC-A3-1..6 + AC-A3-8）

### 绑定

| 项 | 值 |
| --- | --- |
| 工作区 | `C:\Users\Shing\AppData\Local\Temp\opspilot-impl-rca` |
| HEAD | `884932427b8e9b281e2e2e74c252d9c77ab29c41` |
| 分支 | `codex/agent-bounded-orchestration` |
| 契约冻结提交 | `633347f` |
| 基线 | `main@f1868d7` |
| 开始 `git status --short` | 空 |
| 执行时间 | 2026-11-28 23:32 – 2026-11-29 00:02（Asia/Shanghai） |
| 执行者 | 独立 Verifier（不实现、不签收、不合并、不推送） |

本报告只采用 Verifier 亲自执行的命令输出与当前工作区状态；不引用实现方自评、转述日志或截图。

### 环境

- Shell：Windows PowerShell 5.1；bash：`E:\Git\bin\bash.exe`
- Java：`E:\java\jdk21\bin\java.exe`（OpenJDK 21.0.12.1）
- Python：`D:\OpsPilot — AIOps\offline\.venv\Scripts\python.exe`，`PYTHONIOENCODING=utf-8`
- fat jar：`target\opspilot-gateway-1.0.0.jar`（本 HEAD，`mvn -o -B -DskipTests package` 重建）
- 手工 HTTP 环境：memory/mock、全新 H2、两个租户（`tenant-internal` / `tenant-acme`）、JWT 登录；服务在验证结束后已停止

### 逐条命令原始结果

| # | 命令 | 退出码 | 关键输出 |
| --- | --- | --- | --- |
| 1 | `mvn -B "-Dtest=AgentRunServiceTest,AgentRunEndpointTest,AgentRunBoundaryTest,FlywayMigrationTest" test` | 0 | `Tests run: 23, Failures: 0, Errors: 0, Skipped: 0`；`BUILD SUCCESS` |
| 2 | `mvn -B test` | 0 | `Tests run: 675, Failures: 0, Errors: 0, Skipped: 0`；98 个 surefire 报告汇总同为 675/0/0/0；`BUILD SUCCESS` |
| 3 | `mvn -o -B -DskipTests package` | 0 | `Building jar` / `repackage`；`BUILD SUCCESS` |
| 4 | `pytest e2e -q` | 0 | `6 passed in 23.53s` |
| 5 | `pytest offline\tests -q` | 0 | `703 passed, 1 warning in 61.00s`（仅既有 GBK 解码 warning） |
| 6 | `python offline\doc_numbers.py --check` | 0 | `OK 34 条文档数字与产物一致（53 处引用全部命中且相符）` |
| 7 | `bash scripts/check_panel_contract.sh` | 0 | `OK：面板契约十层一致` |
| 8 | `git diff --check` | 0 | 无输出 |

### AC 逐项结论

| AC | 结论 | 证据 |
| --- | --- | --- |
| AC-A3-1 预算 | **FAIL** | 串行路径通过：第 1/2 次 `used=1/2`，第 3 次返回 `escalated`、`used=2`、末步 `budget_exhausted`、`sumcalls=2`。并发路径失败：5 轮中 4 轮两个并发 `calls=1` 回调均返回 200，最终 `used=2`、`steps=2`、`sumcalls=2`，但实际已接受 3 次回调（1 次前置 + 2 次并发），丢失 1 条步骤且运行仍为 `running`。违反“任何路径下网关调用数 ≤2”。 |
| AC-A3-2 网关零循环 | **PASS** | `src/main/java/com/opspilot/agent/**` 对 `LlmClient`/`ChatClient`/`OpenAI`/`DashScope`/`tool_calls`/`toolCalls`/`session`/`conversation`/`IncidentCaseService`/`cases.archive`/`archive_case` 的检索零命中；控制器只有 `@PostMapping`/`@GetMapping`；diff 未改 gateway 请求路径，未新增 `tools` 字段或会话存储；决策表不在 Java。 |
| AC-A3-3 可回放 | **FAIL** | 步骤字段/顺序为 `at,phase,tool,outcome,calls,detail`，不保存完整答案正文；但成功终态写入 `outcome=diagnosed`，不在契约 §5.1 的 `answered|refused|clarify|error|budget_exhausted|escalated|done` 枚举内；并发追加会丢步骤；临界 64KB 超时回收会把 109 条有效步骤覆盖为 1 条。运行记录在这些路径上不足以回放。 |
| AC-A3-4 唯一写动作 | **PASS** | `agent` 包不依赖 `IncidentCaseService`、不调用 `archive`；归档仍只走 `POST /incidents/{id}/case`；真实归档后 `agent_runs.case_id` 单向回填成功，未新增第二个写入口。 |
| AC-A3-5 租户隔离 | **PASS** | 跨租户 `create/list/get/steps/finish/handoff` 六条路径全部 404；`tenant` 只来自 JWT `UserContext`，请求 DTO 无 tenant 字段，Store 所有用户面查询带 `tenant`。 |
| AC-A3-6 失败可见 | **FAIL** | 正常超时扫描把 `running` 落 `failed(error)`，终态无端点可回 `running`，未出现悬挂；普通追加第 108 次返回 413 且保留 107 条完整步骤。但临界 64KB 的超时回收用单条 `timeout` 覆盖全部原步骤，属于记录丢失，不满足“64KB 上限失败不截断/不丢失”的要求。 |
| AC-A3-7 UI | 本轮不判 | 契约 §8 属 A3-M3；工作区无 `static/index.html` 或 UI 测试改动，运行说明明确写“编排器接线与前端运行面板在 A3-M3”，未发现提前声称完成。 |
| AC-A3-8 回归 | **PASS** | 675/6/703 全绿，文档数字与面板契约全绿，`git diff --check` 通过；未删除/跳过/弱化既有断言；`offline/tests/test_console_contract.py`、`offline/doc_numbers.json` 零 diff；`FlywayMigrationTest` 仅 +54/-0，V14 断言未改。 |

### 真实 HTTP 证据

以下均通过真实 fat jar + JWT + HTTP 请求取得；服务配置为 memory/mock，两个租户各自登录。

#### 1. 预算串行路径（AC-A3-1 串行部分，PASS）

```text
POST /api/v1/copilot/incidents/{id}/agent-runs
  -> 201 status=running budget=2 used=0 traceId=verify-budget-0001

POST .../agent-runs/{runId}/steps  {"phase":"triage","tool":"ask_ops","outcome":"answered","calls":1}
  -> STEP1 status=running used=1 steps=1 last=answered sumcalls=1

POST .../agent-runs/{runId}/steps  {"phase":"followup","tool":"ask_ops","outcome":"answered","calls":1}
  -> STEP2 status=running used=2 steps=2 last=answered sumcalls=2

POST .../agent-runs/{runId}/steps  {"phase":"followup","tool":"ask_ops","outcome":"answered","calls":1}
  -> STEP3 status=escalated outcome=escalated used=2 steps=3
             lastphase=finish lastoutcome=budget_exhausted sumcalls=2
```

第 3 次尝试没有增加 `used`，没有写入第 3 个实际调用步骤，符合串行预算边界。

#### 2. 成功终态步骤 schema（P1-1，FAIL）

```text
POST .../agent-runs/{runId}/finish  {"status":"done","outcome":"diagnosed"}
  -> FINISH status=done outcome=diagnosed used=0 steps=1
     FINISH_LAST phase=finish tool=none outcome=diagnosed calls=0
     FINISH_LAST_FIELDS=at,phase,tool,outcome,calls,detail
     {"at":"2026-11-28T15:48:22.333506200Z","phase":"finish","tool":"none",
      "outcome":"diagnosed","calls":0,"detail":"运行完成：done"}
```

运行列 `outcome=diagnosed` 本身符合契约；但 `steps_json` 的 `outcome` 枚举不含 `diagnosed`，该成功运行必然产生一条越界步骤。

#### 3. 失败终态与接管（PASS）

```text
POST .../finish  {"status":"failed","outcome":"error"}
  -> FAILED status=failed outcome=error lastphase=finish lastoutcome=error

POST .../handoff {"reason":"工具超时，人工接管"}
  -> HANDOFF status=failed outcome=error steps=2
             lastphase=handoff lastoutcome=escalated

POST .../handoff 再次
  -> 409

POST .../handoff 对 done 运行
  -> 409
```

#### 4. 跨租户隔离（AC-A3-5，PASS）

以 `tenant-acme` JWT 访问 `tenant-internal` 的 run / incident：

```text
GET  /api/v1/copilot/agent-runs/{runId}                  -> 404
POST /api/v1/copilot/agent-runs/{runId}/steps            -> 404
POST /api/v1/copilot/agent-runs/{runId}/finish           -> 404
POST /api/v1/copilot/agent-runs/{runId}/handoff          -> 404
GET  /api/v1/copilot/incidents/{incidentId}/agent-runs   -> 404
POST /api/v1/copilot/incidents/{incidentId}/agent-runs   -> 404
```

同租户 own GET 正常返回 `status=failed steps=2`。

#### 5. 归档回填 case_id（AC-A3-4，PASS）

```text
PATCH /incidents/{id}  -> status=closed closedAt=2026-11-28T15:50:36.077659600Z
POST  /incidents/{id}/case {"confirm":true}
  -> caseId=case_7aaefa51-4af6-49eb-998b-9aa1b9f5fc61
GET   /agent-runs/{runId}
  -> status=done caseId=case_7aaefa51-4af6-49eb-998b-9aa1b9f5fc61 match=True
GET   /incidents/{id}/agent-runs
  -> count=1 firstCaseId=case_7aaefa51-... firstStatus=done
```

#### 6. 64KB 追加上限（AC-A3-6 普通路径，PASS）

```text
连续追加 detail=500 字步骤：
  ok=107 failedAt=108 http=413 finalSteps=107 used=0 lastDetailLen=500 status=running
```

第 108 次写入被 413 拒绝，前 107 条完整保留，末条 detail 未被截断。

#### 7. 超时扫描（AC-A3-6 正常路径，PASS）

以 `--opspilot.agent.stale-after-minutes=0 --opspilot.agent.scan-initial-delay-ms=60000 --opspilot.agent.scan-interval-ms=60000` 重启同一 DB：

```text
SCAN_CAP status=failed outcome=error steps=108
         lastphase=timeout lastoutcome=error
         finishedAt=2026-11-28T15:55:07.538888Z
```

108 条 = 107 条原步骤 + 1 条 timeout；运行从 `running` 落 `failed(error)`，未悬挂。

#### 8. 临界 64KB 的超时回退（P1-2，FAIL）

```text
EDGE_FILL ok500=107 http500=413 ok1=2 http1=413
          preSteps=109 preStatus=running lastLen=1

（等待一次 60s 超时扫描后）
EDGE_AFTER status=failed outcome=error steps=1
           lastphase=timeout lastoutcome=error
           lastdetail=running 超过 0 分钟未完成，自动落 failed（原步骤超过 64KB，未能保留）
```

109 条步骤都是成功写入的合法步骤；超时步骤放不下时，实现没有让写入失败，而是把 109 条全部替换为 1 条 timeout。原步骤全部丢失，违反 append-only 与可回放要求。

#### 9. 并发追加预算（P0-1，FAIL）

每轮先让 run 有 1 条 `calls=1` 步骤，再并发发两个 `calls=1` 的 `/steps`：

```text
CONC1 c1=OK s1=running u1=2 n1=2 | c2=OK s2=running u2=2 n2=2 |
      final=running used=2 steps=2 sumcalls=2
CONC2 c1=OK s1=escalated u1=2 n1=3 | c2=OK s2=running u2=2 n2=2 |
      final=escalated used=2 steps=3 sumcalls=2
CONC3 c1=OK s1=running u1=2 n1=2 | c2=OK s2=running u2=2 n2=2 |
      final=running used=2 steps=2 sumcalls=2
CONC4 c1=OK s1=running u1=2 n1=2 | c2=OK s2=running u2=2 n2=2 |
      final=running used=2 steps=2 sumcalls=2
CONC5 c1=OK s1=running u1=2 n1=2 | c2=OK s2=running u2=2 n2=2 |
      final=running used=2 steps=2 sumcalls=2
```

CONC1/3/4/5 中两个并发回调都返回 200，但最终只落 1 条并发步骤；前置 1 次 + 并发 2 次 = 3 次回调，账本只记 `used=2`、`sumcalls=2`，且 run 仍 `running`。这同时违反预算硬边界与可回放。

最小复现（PowerShell，`$RUN` 已有一条 `calls=1` 步骤）：

```powershell
Add-Type -AssemblyName System.Net.Http
$u="$BASE/api/v1/copilot/agent-runs/$RUN/steps"
$body='{"phase":"followup","tool":"ask_ops","outcome":"answered","detail":"concurrent attempt","calls":1}'
$c=[System.Net.Http.HttpClient]::new()
$c.DefaultRequestHeaders.Authorization=New-Object System.Net.Http.Headers.AuthenticationHeaderValue('Bearer',$TOKEN)
$t1=$c.PostAsync($u,(New-Object System.Net.Http.StringContent($body,[Text.Encoding]::UTF8,'application/json')))
$t2=$c.PostAsync($u,(New-Object System.Net.Http.StringContent($body,[Text.Encoding]::UTF8,'application/json')))
$t1.Wait(); $t2.Wait()
$t1.Result.StatusCode; $t2.Result.StatusCode
```

#### 10. 并发重复接管（P0-1 同源症状）

```text
CONC_HANDOFF c1=OK steps1=2 | c2=OK steps2=2 | finalSteps=2 handoffSteps=1 status=failed
```

两个并发 `/handoff` 都返回 200；契约要求重复接管 409。最终只落 1 条 handoff，另一个 200 是静默丢失。

### Allowed / Forbidden 核对

#### 修改路径

`git diff --name-only f1868d7..8849324` 共 17 个文件，逐项对照 §10：

```text
README.md
docs/CONTEXT.md
docs/adr/0013-trust-base-for-agents-not-an-agent.md
docs/ops/agent-bounded-runs.md
docs/repo-map.md
plans/agent-bounded-productization-a3.md
src/main/java/com/opspilot/agent/AgentRun.java
src/main/java/com/opspilot/agent/AgentRunController.java
src/main/java/com/opspilot/agent/AgentRunRequests.java
src/main/java/com/opspilot/agent/AgentRunService.java
src/main/java/com/opspilot/agent/AgentRunStore.java
src/main/java/com/opspilot/incident/IncidentCaseService.java
src/main/resources/db/migration/V15__agent_runs.sql
src/test/java/com/opspilot/agent/AgentRunBoundaryTest.java
src/test/java/com/opspilot/agent/AgentRunEndpointTest.java
src/test/java/com/opspilot/agent/AgentRunServiceTest.java
src/test/java/com/opspilot/auth/FlywayMigrationTest.java
```

全部落在 Allowed paths 内；`IncidentCaseService.java` 的改动仅为构造器注入 `AgentRunStore` 与三处 `linkCase` 回填，未改归档门槛。

#### Forbidden 面

以下路径 `git diff --name-only f1868d7..8849324 -- <path>` 均为空：

```text
offline/corpus
offline/eval
src/main/resources/policy
src/main/java/com/opspilot/ingest/IngestionRunner.java
src/main/resources/db/migration/V14__incident_cases.sql
offline/tests/test_console_contract.py
offline/doc_numbers.json
```

#### V15

- 14 列：`run_id, tenant, incident_id, status, budget, used, outcome, case_id, steps_json, trace_id, running_key, created_by, created_at, finished_at`
- `budget = 2` CHECK、`used >= 0 AND used <= budget` CHECK、`status IN (...)` CHECK
- 唯一索引 `uq_agent_runs_running(running_key)`
- 三个普通索引：`(tenant, incident_id, created_at)`、`(tenant, trace_id)`、`(status, created_at)`

#### 迁移测试

`git diff --numstat ... FlywayMigrationTest.java` = `54 0`；删除行为 0。新增断言覆盖 V15 版本记录、14 列、running_key 唯一、budget=2；V14 既有断言未改。

### 硬性禁令检查

| 检查项 | 结论 | 证据 |
| --- | --- | --- |
| 改/删/弱化既有断言换通过 | PASS | 未发现删除或弱化；`test_console_contract.py`、`doc_numbers.json` 零 diff；Flyway 仅新增 |
| 跳测试不记录 | PASS | `mvn` Skipped=0；pytest 无 skip/xfail 新增；diff 无 `@Disabled`/`@Ignore`/`skipTests` |
| 关闭 lint/typecheck 消警 | PASS | diff 未改 `pom.xml`、CI 或 lint 配置 |
| Implementer 自宣通过 | 未作为证据 | 本报告未引用实现方自评 |
| 低风险绕高人审 | 未发现 | 本轮不签收、不合并 |
| 无签收合并 | 未发生 | 本轮不合并、不推送 |
| ReAct / LangGraph 运行时依赖 | PASS | `pom.xml` 零 diff；agent 包无相关引用 |
| 对被监控系统写操作 | PASS | agent 包无处置/写操作；唯一写动作仍是人工归档 |
| 运行记录写入主知识库 | PASS | `offline/corpus/**`、`offline/eval/**` 零 diff |

### P0 / P1

#### P0-1 并发追加/接管非原子，预算与步骤丢失

- 位置：`src/main/java/com/opspilot/agent/AgentRunService.java:180`（`updateProgress`）、`:234`（`updateSteps`）；`AgentRunStore.java:72-82` 为无条件/弱条件 UPDATE。
- 事实：5 轮并发测试 4 轮两个 `calls=1` 回调均 200，最终 `used=2`、`steps=2`、`sumcalls=2`，实际 3 次回调；并发 `/handoff` 也双 200。
- 影响：AC-A3-1 的“任何路径下 ≤2”与 AC-A3-3 的“步骤序列一致、可回放”被破坏；重复接管 409 在并发下失效。
- 复现：见“并发追加预算”小节的 PowerShell 片段与 CONC1/3/4/5 输出。

#### P1-1 成功终态步骤写入越界 `outcome=diagnosed`

- 位置：`src/main/java/com/opspilot/agent/AgentRunService.java:203`，`finish` 直接把运行列 outcome 写进步骤。
- 事实：`POST /finish {"status":"done","outcome":"diagnosed"}` 后步骤为 `{"phase":"finish","outcome":"diagnosed",...}`。
- 影响：契约 §5.1 的步骤 outcome 枚举不含 `diagnosed`；每个成功运行都会产生一条不符合 schema 的回放步骤（AC-A3-3）。
- 复现：见“成功终态步骤 schema”小节。

#### P1-2 临界 64KB 超时回收覆盖原步骤

- 位置：`src/main/java/com/opspilot/agent/AgentRunService.java:244-259`，`recoverStale` 捕获 413 后用单条 timeout 覆盖原 `steps_json`。
- 事实：109 条合法步骤（第 110 次 413）在超时扫描后变为 1 条 timeout，detail 明确写“原步骤超过 64KB，未能保留”。
- 影响：append-only 与可回放被破坏；虽然运行落 `failed(error)` 且不悬挂，但历史证据不可恢复（AC-A3-3/AC-A3-6 的 64KB 边界）。
- 复现：见“临界 64KB 的超时回退”小节。

### 最终判定

**FAIL**

- P0：1
- P1：2
- 失败项：AC-A3-1（并发预算）、AC-A3-3（步骤 schema / 并发丢步 / 64KB 回退丢历史）、AC-A3-6（64KB 边界回退）
- 通过项：AC-A3-2、AC-A3-4、AC-A3-5、AC-A3-8；AC-A3-7 本轮不判（未提前声称完成）

按冻结契约，任一 AC FAIL 即不进入合并签收；本报告不签收、不合并、不推送。

## 第二轮（HEAD 459a2ae，A3-M2 / AC-A3-1/3/6 复验）

### 绑定

| 项 | 值 |
| --- | --- |
| 工作区 | `C:\Users\Shing\AppData\Local\Temp\opspilot-impl-rca` |
| 被验 HEAD | `459a2ae8c73e7dab3949d65a704b6b7c99cad36b` |
| 分支 | `codex/agent-bounded-orchestration` |
| 首轮 HEAD | `8849324` |
| 首轮报告提交 | `9a05329` |
| 契约冻结提交 | `633347f` |
| 复核范围 | `8849324..459a2ae` |
| 开始 `git status --short` | 空 |
| 结束 `git status --short` | 空 |
| 执行时间 | 2026-11-29 00:14 – 00:52（Asia/Shanghai） |
| 执行者 | 独立 Verifier（不实现、不签收、不合并、不推送） |

本报告只采用 Verifier 亲自执行的命令输出与当前工作区状态；不引用实现方自评、置信度、转述日志或截图。首轮原文保留不动。

### 环境

- Shell：Windows PowerShell 5.1；bash：`E:\Git\bin\bash.exe`
- Java：`E:\java\jdk21\bin\java.exe`（OpenJDK 21.0.12.1）
- Python：`D:\OpsPilot — AIOps\offline\.venv\Scripts\python.exe`，`PYTHONIOENCODING=utf-8`
- fat jar：`target\opspilot-gateway-1.0.0.jar`（本 HEAD，`mvn -o -B -DskipTests package` 重建）
- 手工 HTTP 环境：memory/mock、全新 H2、两个租户（`tenant-internal` / `tenant-acme`）、JWT 登录；服务在验证结束后已停止

### 逐条命令原始结果

| # | 命令 | 退出码 | 关键输出 |
| --- | --- | --- | --- |
| 1 | `mvn -B "-Dtest=AgentRunServiceTest,AgentRunEndpointTest,AgentRunBoundaryTest,FlywayMigrationTest" test` | 0 | `Tests run: 26, Failures: 0, Errors: 0, Skipped: 0`；`BUILD SUCCESS` |
| 2 | `mvn -B test` | 0 | `Tests run: 678, Failures: 0, Errors: 0, Skipped: 0`；98 个 surefire 报告汇总同为 678/0/0/0；`BUILD SUCCESS` |
| 3 | `mvn -o -B -DskipTests package` | 0 | `Building jar` / `repackage`；`BUILD SUCCESS` |
| 4 | `pytest e2e -q` | 0 | `6 passed in 78.36s` |
| 5 | `pytest offline\tests -q` | 0 | `703 passed, 1 warning in 161.18s`（仅既有 GBK 解码 warning） |
| 6 | `python offline\doc_numbers.py --check` | 0 | `OK 34 条文档数字与产物一致（53 处引用全部命中且相符）` |
| 7 | `bash scripts/check_panel_contract.sh` | 0 | `OK：面板契约十层一致` |
| 8 | `git diff --check` | 0 | 无输出 |

窄测试与全量测试的 surefire XML 均由脚本独立汇总复核：`reports=98 tests=678 failures=0 errors=0 skipped=0`。

### AC 逐项复判

| AC | 结论 | 证据 |
| --- | --- | --- |
| AC-A3-1 预算 | **PASS** | 真实 HTTP 10 轮并发边界均为 `escalated`、`used=2`、`steps=3`、`sumcalls=2`；串行第 3 次尝试同样不增 `used`、不写第 3 个实际调用。单测 `concurrentStepsNeverExceedBudgetOrDropAcceptedSteps` 断言两个并发回调都得到明确回应、`used=2`、3 步、`calls` 合计 2、末步 `budget_exhausted`。 |
| AC-A3-2 网关零循环 | **PASS** | 本轮 diff 未改 `pom.xml` 与 gateway 请求路径；`rg` 在 `src/main/java/com/opspilot/agent` 对 `LlmClient`/`ChatClient`/`OpenAI`/`DashScope`/`tool_calls`/`toolCalls`/`session`/`conversation`/`IncidentCaseService`/`archive` 零命中（`rg_exit=1`）。决策表与会话态仍不在 Java 请求路径。 |
| AC-A3-3 可回放 | **PASS** | 成功终态步骤固定为契约枚举 `done`，不再写入运行列专用 `diagnosed`；并发追加不再丢步（10/10 轮 steps=3）；64KB 边界超时收口保留原 108 条步骤，SHA256 前后一致。步骤字段严格为 `at,phase,tool,outcome,calls,detail`，不含完整答案正文与凭证。 |
| AC-A3-4 唯一写动作 | **PASS** | `agent` 包对 `IncidentCaseService`/`archive` 零命中；归档仍只走既有 `POST /incidents/{id}/case`；本轮无第二个写入口。 |
| AC-A3-5 租户隔离 | **PASS** | 真实 HTTP 跨租户 `GET run` / `POST steps` / `GET list` / `POST create` 全部 `404`；`tenant` 仍只来自 JWT `UserContext`。 |
| AC-A3-6 失败可见 | **PASS** | 预算耗尽落 `escalated`；失败终态落 `failed/error`；普通超时 run 追加 timeout 步骤并落 `failed/error`；临界 64KB run 不覆盖历史，仍落 `failed/error` 且 `finished_at` 非空，不悬挂。单测 `staleTimeoutKeepsEveryStepWhenBudgetOfBytesIsFull` 逐条比对新旧步骤。 |
| AC-A3-7 UI | 本轮不判 | 契约 §8 属 A3-M3；本轮无 UI 改动，未提前声称完成。 |
| AC-A3-8 回归 | **PASS** | 678 Java 测试、6 E2E、703 离线测试、文档数字 34/53、面板契约十层全部退出码 0；`git diff --check` 无输出；未删除/跳过/弱化既有断言。 |

### 首轮 P0 / P1 关闭证据

#### P0-1 并发追加/接管非原子：已关闭

- 修复面：`AgentRunStore.lock` 使用 `SELECT * FROM agent_runs ... FOR UPDATE`；`appendStep`、`finish`、`handoff` 标注 `@Transactional` 并在锁内重读后判定预算/终态。
- 单测：`AgentRunServiceTest` 新增 `concurrentStepsNeverExceedBudgetOrDropAcceptedSteps`、`concurrentHandoffSucceedsOnceAndRejectsTheSecond`，均在全量 `mvn -B test` 中通过。
- 真实 HTTP：10/10 轮“前置 1 条 + 并发 2 条”均两个回调 `200`，最终 `status=escalated`、`used=2`、`steps=3`、`sumcalls=2`、末步 `phase=finish` / `outcome=budget_exhausted`，无丢步、无第 3 个实际调用。
- 真实 HTTP：并发 handoff 一个 `200`、一个 `409`，最终仅 1 条 `phase=handoff`；重复接管仍 `409`。

#### P1-1 成功终态步骤写入越界 `outcome=diagnosed`：已关闭

- 修复面：`finish` 追加步骤改用 `terminalStepOutcome(status)`，运行列保留 `diagnosed`，步骤 outcome 映射为 `done`/`escalated`/`error`。
- 单测：`finish` 用例新增断言 `done.steps().last.outcome == "done"`，全量测试通过。
- 真实 HTTP：`POST /finish {"status":"done","outcome":"diagnosed"}` 后运行列 `status=done`、`outcome=diagnosed`；finish 步骤 `outcome=done`，字段严格为 `at,phase,tool,outcome,calls,detail`；步骤 outcomes 仅 `answered,done`；重复 finish 返回 `409`。

#### P1-2 临界 64KB 超时回收覆盖原步骤：已关闭

- 修复面：`recoverOne` 在追加 timeout 步骤触发 413 时保留原 `steps_json` 不动，仅以运行列 `failed/error` 与 `finished_at` 表达超时，落实 append-only。
- 单测：`staleTimeoutKeepsEveryStepWhenBudgetOfBytesIsFull` 断言原步骤逐条原样保留、终态 `failed/error`、`finishedAt` 非空。
- 真实 HTTP：边界 run 扫描前 `preCount=108`、扫描后 `postCount=108`，原步骤整体 SHA256 前后一致（前缀 `F1-58-...-02`）；`status=failed`、`outcome=error`、`finished_at` 非空；因容量不足未追加 timeout 步骤，历史零丢失。

### 真实 HTTP 证据

以下均通过真实 fat jar + JWT + HTTP 请求取得；服务配置为 memory/mock、全新 H2，验证结束后已停止。

#### 1. 预算串行路径（AC-A3-1）

```text
POST .../agent-runs/{runId}/steps  calls=1
  -> STEP1 status=running used=1 steps=1 sumcalls=1
POST .../agent-runs/{runId}/steps  calls=1
  -> STEP2 status=running used=2 steps=2 sumcalls=2
POST .../agent-runs/{runId}/steps  calls=1
  -> STEP3 status=escalated outcome=escalated used=2 steps=3
             lastphase=finish lastoutcome=budget_exhausted sumcalls=2
```

第 3 次尝试未增加 `used`，未写入第 3 个实际调用步骤；步骤字段为 `at,phase,tool,outcome,calls,detail`。

#### 2. 并发预算（P0-1，AC-A3-1）

共 10 轮，每轮先追加 1 条 `calls=1`，再同时发起两个 `calls=1`：

```text
round=1..10: concurrent_status=200,200
             final status=escalated used=2 steps=3 sumcalls=2
             last phase=finish outcome=budget_exhausted
```

10/10 轮一致；无丢步，无第 3 个实际调用。

#### 3. 并发接管（P0-1，AC-A3-3）

```text
parallel handoff -> 200 + 409
final handoff_steps=1
repeat handoff -> 409 {"code":"HTTP_409","message":"该运行已被接管"}
```

#### 4. 成功终态步骤 schema（P1-1，AC-A3-3）

```text
POST .../finish {"status":"done","outcome":"diagnosed"}
  -> status=done outcome=diagnosed
     finish step: phase=finish tool=none outcome=done calls=0
     fields=at,phase,tool,outcome,calls,detail
     step outcomes: answered,done
repeat finish -> 409
```

#### 5. 64KB 追加上限（AC-A3-6）

```text
107 × detail=500 + 1 × detail=1 = 108 条合法步骤
next detail=500 -> 413
after 413: steps=108, last detail 未截断, status=running
```

#### 6. 超时扫描（P1-2，AC-A3-6）

以 `--opspilot.agent.stale-after-minutes=0 --opspilot.agent.scan-initial-delay-ms=5000` 启动：

```text
边界 run: preCount=108 -> postCount=108
          original steps SHA256 一致（前缀 F1-58-...-02）
          status=failed outcome=error finished_at 非空
          未追加 timeout 步骤
普通 run: 3 条原步骤 + 1 条 timeout
          status=failed outcome=error finished_at 非空
          原步骤保留
日志: agent run maintenance: 2 stale run(s), 0 retained row(s) purged
```

#### 7. 租户隔离（AC-A3-5）

以 `tenant-acme` JWT 访问 `tenant-internal` 资源：

```text
GET  /agent-runs/{runId}                 -> 404
POST /agent-runs/{runId}/steps           -> 404
GET  /incidents/{id}/agent-runs          -> 404
POST /incidents/{id}/agent-runs          -> 404
```

### Allowed / Forbidden 核对

`git diff --name-only 8849324..459a2ae` 共 7 个文件：

```text
README.md
docs/ops/agent-bounded-runs.md
docs/repo-map.md
plans/agent-bounded-productization-verify.md
src/main/java/com/opspilot/agent/AgentRunService.java
src/main/java/com/opspilot/agent/AgentRunStore.java
src/test/java/com/opspilot/agent/AgentRunServiceTest.java
```

全部落在契约 §10 Allowed paths 内。README 仅更新 Java 测试计数与一条并发行锁能力说明；`docs/repo-map.md` 仅更新测试计数；`docs/ops/agent-bounded-runs.md` 仅补充并发锁与 64KB 超时收口语义。

以下 Forbidden/relevant 路径 `git diff --name-only 8849324..459a2ae -- <path>` 均为 0：

```text
pom.xml
offline/corpus
offline/eval
src/main/resources/policy
src/main/java/com/opspilot/ingest/IngestionRunner.java
src/main/resources/db/migration/V14__incident_cases.sql
offline/tests/test_console_contract.py
offline/doc_numbers.json
```

`git diff --check 8849324..459a2ae` 退出码 0、无输出。

### 硬性禁令检查

| 检查项 | 结论 | 证据 |
| --- | --- | --- |
| 改/删/弱化断言换通过 | PASS | `AgentRunServiceTest` 为 `+134/-0`；排除首轮报告后的 diff 对 `@Disabled`/`@Ignore`/`skipTests`/`xfail`/`pytest.mark.skip`/`enabled=false` 零命中；`mvn` Skipped=0；pytest 无 skip/xfail |
| 跳测试不记录 | PASS | 窄测试 26、全量 678、E2E 6、离线 703 均实际执行；无跳过记录 |
| 关闭 lint/typecheck 消警 | PASS | `pom.xml`、CI、lint/typecheck 配置零 diff |
| Implementer 自宣通过 | 未作为证据 | 本报告仅使用 Verifier 亲自执行的命令输出与工作区状态 |
| 低风险绕高人审 | 未发现 | 本轮不签收、不合并 |
| 无签收合并 | 未发生 | 本轮不合并、不推送 |
| ReAct / LangGraph 运行时依赖 | PASS | `pom.xml` 零 diff；`agent` 包相关检索零命中 |
| 对被监控系统写操作 | PASS | `agent` 包无处置/写操作；`IncidentCaseService`/`archive` 零命中 |
| 运行记录写入主知识库 | PASS | `offline/corpus/**`、`offline/eval/**` 零 diff |

### 最终判定

**PASS**

- 剩余 P0：0
- 剩余 P1：0
- 首轮 P0-1、P1-1、P1-2 均已关闭
- AC-A3-1、AC-A3-2、AC-A3-3、AC-A3-4、AC-A3-5、AC-A3-6、AC-A3-8：PASS
- AC-A3-7：本轮不判（A3-M3 范围）
- 契约 §11 全部验证命令退出码 0；路径合规；硬性禁令逐项 PASS

本判定仅覆盖 A3-M2（AC-A3-1..6 + AC-A3-8）。按冻结契约，本报告不签收、不合并、不推送；合并签收仍需人审四问与书面签收。

## 第三轮（HEAD 309b15d，A3-M3）

### 绑定

| 项 | 值 |
| --- | --- |
| 工作区 | `C:\Users\Shing\AppData\Local\Temp\opspilot-impl-rca` |
| 被验 HEAD | `309b15dab7001c1cb0e1494c8c5ffc160ca5d636` |
| 分支 | `codex/agent-bounded-orchestration` |
| 上一报告 HEAD | `62134da` |
| 契约冻结提交 | `633347f` |
| 复核范围 | `62134da..309b15da` |
| 开始 `git status --short` | 空 |
| 结束 `git status --short` | 空 |
| 执行时间 | 2026-11-29 00:53 – 01:42（Asia/Shanghai） |
| 执行者 | 独立 Verifier（不实现、不签收、不合并、不推送） |

本报告只采用 Verifier 亲自执行的命令输出与当前工作区状态；不引用实现方自评、置信度、转述日志或截图。前两轮原文保留不动。

### 环境

- Shell：Windows PowerShell 5.1；bash：`E:\Git\bin\bash.exe`
- Java：`E:\java\jdk21\bin\java.exe`（OpenJDK 21.0.12.1）
- Python：`D:\OpsPilot — AIOps\offline\.venv\Scripts\python.exe`，`PYTHONIOENCODING=utf-8`
- 浏览器：Playwright + Chromium headless；E2E fixture 起真 fat jar（memory/mock + 全新 H2 + 随机端口）
- 手工进程验证：真实 fat jar + 真实 Python 子进程；临时 `sleepy.py` 只用于模拟异常退出/强杀，不进入仓库

### 逐条命令原始结果

| # | 命令 | 退出码 | 关键输出 |
| --- | --- | --- | --- |
| 1 | `mvn -B test` | 0 | `Tests run: 679, Failures: 0, Errors: 0, Skipped: 0`；98 个 surefire 报告汇总同为 679/0/0/0；`BUILD SUCCESS` |
| 2 | `mvn -o -B -DskipTests package` | 0 | `Building jar` / `repackage`；`BUILD SUCCESS` |
| 3 | `pytest e2e -q` | 0 | `9 passed in 29.95s` |
| 4 | `pytest e2e\test_agent_bounded_run.py -v` | 0 | 3 passed（`...is_visible_replayable_and_offers_report` / `...can_be_handed_off_from_detail` / `...shows_error_and_retry_recovers`） |
| 5 | `pytest offline\tests -q` | 0 | `710 passed, 1 warning in 52.57s`（仅既有 GBK 解码 warning） |
| 6 | `python offline\doc_numbers.py --check` | 0 | `OK 34 条文档数字与产物一致（53 处引用全部命中且相符）` |
| 7 | `bash scripts/check_panel_contract.sh` | 0 | `OK：面板契约十层一致` |
| 8 | `git diff --check` | 0 | 无输出 |

### AC 逐项结论

| AC | 结论 | 证据 |
| --- | --- | --- |
| AC-A3-1 预算 | **PASS** | `MAX_GATEWAY_CALLS = 2`；真实编排器回放两次运行的 `calls` 合计均为 2；E2E 断言 `sum(calls) <= 2`；Java 账本仍在第 3 次尝试时返回 `escalated` 且不增 `used`。 |
| AC-A3-2 网关零循环 | **PASS** | `62134da..309b15da` 对 `src/main/java/com/opspilot/agent` 的 diff 无 `LlmClient`/`ChatClient`/`OpenAI`/`DashScope`/`tool_calls`/`toolCalls`/`session`/`conversation` 命中；新增 `AgentRunLauncher` 只做 JWT 签发、ProcessBuilder 拉起、进程退出收口；状态机与决策表仍在 Python。 |
| AC-A3-3 可回放 | **PASS** | 真实编排器两次运行步骤签名完全一致：`triage/ask_ops/answered/1` → `followup/ask_ops/answered/1` → `finish/none/done/0`；两次 detail 也一致，且只含计数摘要，不含完整答案正文；E2E 复跑断言通过。 |
| AC-A3-4 唯一写动作 | **PASS** | `offline/agent_upstream_demo.py`、`src/main/java/com/opspilot/agent/**`、新 E2E 对 `archive`/`/case` 无调用；真实编排器两次运行前后案例数均为 0；归档仍只由人点「归档为案例」触发。 |
| AC-A3-5 租户隔离 | **PASS（API 面）** | 跨租户 `GET run` / `POST steps` / `GET list` / `POST create` 均为 404；tenant 仍来自 JWT `UserContext`。内部子进程信任边界另见 P1。 |
| AC-A3-6 失败可见 | **PASS** | 真实 launcher 异常退出（exit 9）与强杀（exit -1）均落 `failed/error`、`finished_at` 非空、末步 `finish/none/error/0`；无悬挂。普通超时扫描仍沿用 M2 已验证的 `failed/error` 收口。 |
| AC-A3-7 UI | **PASS** | 3 条新 Playwright 旅程全过：启动→done、步骤可回放、done+diagnosed 出现「生成复盘报告」、escalated 接管、错误态重试；UI 代码对 escalated/failed 才渲染接管，空态/无步骤/加载失败/重试均有分支。 |
| AC-A3-8 回归 | **PASS** | 679 Java、9 E2E、710 离线、文档数字 34/53、面板契约十层、`git diff --check` 全部退出码 0；未删除/跳过/弱化既有断言。 |

### 真实浏览器证据（AC-A3-7）

`pytest e2e -q`：9 passed；本轮新增的 3 条逐条通过：

```text
e2e/test_agent_bounded_run.py::test_bounded_run_is_visible_replayable_and_offers_report PASSED
e2e/test_agent_bounded_run.py::test_escalated_run_can_be_handed_off_from_detail PASSED
e2e/test_agent_bounded_run.py::test_agent_card_shows_error_and_retry_recovers PASSED
```

- 启动→done：`[data-testid="agent-start"]` 点击后等待 `[data-run-status="done"]`；运行卡显示预算、步骤、`triage` 与 `previewreport`。
- 可回放：从 API 读取最新 run，断言末步为 `("finish","none","done",0)`，所有步骤 calls 合计 ≤2；再建同快照事故复跑，步骤签名逐项相等。
- escalated 接管：真实浏览器中构造 escalated 运行，卡片出现 `[data-act="agenthandoff"]`；点击后 `[data-phase="handoff"]` 出现，接管按钮消失。
- 错误态重试：拦截列表接口返回 500，卡片显示「运行记录加载失败」与「重试」；解除拦截后重试恢复「尚未启动」。
- UI 实现侧核对：`src/main/resources/static/index.html:3134` 只在 `done + diagnosed` 显示「生成复盘报告」；`:3137-3138` 只在 `escalated || failed` 且未接管时显示「接管」；`:3103-3104` 为加载错误+重试；`:3129` 为无步骤空态；`:3111-3112` 为未启动权限提示。

### 真实编排器回放（AC-A3-3）

使用真实 fat jar + memory/mock + 真实 `offline/agent_upstream_demo.py`，对两个同快照事故各启动一次运行：

```text
run 0: status=done outcome=diagnosed
       signature=[["triage","ask_ops","answered",1],
                  ["followup","ask_ops","answered",1],
                  ["finish","none","done",0]]
       details=["回答完成但缺少只读契约，准备追问",
                "追问完成：引用 0 条，只读契约 1 条",
                "运行完成：done"]
run 1: 与 run 0 完全相同
signatures_equal=true  details_equal=true  total_calls=2
cases_before=0  cases_after=0
```

### launcher 进程异常取证（AC-A3-6）

以临时 `sleepy.py` 作为 `OPSPILOT_AGENT_SCRIPT`，真实触发两次 `agent_runs`：

```text
abnormal_exit:
  child_pid 存在，argv 无 token
  final_status=failed  outcome=error  finished_at=true
  last_step={"phase":"finish","tool":"none","outcome":"error","calls":0,
             "detail":"编排器进程异常退出（exit 9），运行落 failed"}

force_kill:
  Stop-Process -Force 强杀子进程
  final_status=failed  outcome=error  finished_at=true
  last_step={"phase":"finish","tool":"none","outcome":"error","calls":0,
             "detail":"编排器进程异常退出（exit -1），运行落 failed"}
```

两次运行均无悬挂；Java 侧 `AgentRunService.failRun` 在事务内锁行、只在仍 running 时追加终态步骤并置 `failed/error`。

### 安全项取证

#### 短时 JWT 通道检查：PASS

```text
token 在子进程环境变量 OPSPILOT_AGENT_TOKEN：present=true
子进程 argv 含 token：false
token 出现在步骤：false
token 出现在 agent 日志：false
token 出现在审计正文：false
JWT TTL：300 秒（iat/exp 差值）
跨租户 get_run / post_steps / get_list / post_create：404
```

命令行的实际 argv 仅为：

```text
<python> <script> --run-id <runId> --base http://127.0.0.1:<port>
```

#### 子进程信任边界：FAIL（P1）

`AgentRunLauncher` 使用 `ProcessBuilder` 后只追加 `OPSPILOT_AGENT_TOKEN`、`OPSPILOT_BASE`、`PYTHONIOENCODING`，未清空父进程环境。真实子进程捕获到：

```text
JWT_SECRET          present=true  length=86
H2_DB_PASSWORD      present=true  length=32
DASHSCOPE_API_KEY   present=true  length=15
OPSPILOT_AGENT_TOKEN present=true
```

影响已实测：以触发人为普通 `sre`（level 2）时，普通 token 访问
`GET /api/v1/admin/audit/recent` 返回 403；使用子进程已继承的 `JWT_SECRET`，配合从真实管理员登录取到的 `tver` 伪造 `sub=probe-admin` 的 platform token，同一端点返回 200。

```text
child_read_JWT_SECRET=true
child_read_H2_DB_PASSWORD=true
owner_admin_status=403
real_admin_status=200
forged_admin_status=200
```

最小复现：把临时 `envdump.py` 设为 `OPSPILOT_AGENT_SCRIPT`，正常触发一次 run；子进程把 `os.environ` 中的 `JWT_SECRET`/`H2_DB_PASSWORD`/`DASHSCOPE_API_KEY` 写入临时文件。随后用捕获的 `JWT_SECRET` 签上述 platform token 并请求 admin 端点。临时脚本与捕获文件均在系统临时目录，不进入仓库。

这使“短时 JWT 是子进程唯一、受限凭据”的信任边界不成立：子进程可自签任意用户/租户 token，并可用继承的 H2 口令直接读库；短时 JWT 的租户与权限约束可被旁路。

### Allowed / Forbidden 核对

`git diff --name-only 62134da..309b15da` 共 13 个文件：

```text
README.md
docs/ops/agent-bounded-runs.md
docs/ops/agent-upstream-demo.md
docs/repo-map.md
e2e/helpers.py
e2e/test_agent_bounded_run.py
offline/agent_upstream_demo.py
offline/tests/test_agent_upstream_demo.py
scripts/check_panel_contract.sh
src/main/java/com/opspilot/agent/AgentRunLauncher.java
src/main/java/com/opspilot/agent/AgentRunService.java
src/main/resources/static/index.html
src/test/java/com/opspilot/agent/AgentRunServiceTest.java
```

全部落在契约 §10 Allowed paths 内。`scripts/check_panel_contract.sh` 仅同步 `AgentRunController` 路径与动态模板匹配；面板契约仍十层一致。`README.md` / `docs/repo-map.md` 仅更新测试计数与能力说明；`docs/ops/**` 仅补充 A3-M3 运行说明。

Forbidden/relevant 路径 `git diff --name-only 62134da..309b15da -- <path>` 均为 0：

```text
pom.xml
offline/corpus
offline/eval
src/main/resources/policy
src/main/java/com/opspilot/ingest/IngestionRunner.java
src/main/resources/db/migration/V14__incident_cases.sql
offline/tests/test_console_contract.py
offline/doc_numbers.json
```

`git diff --check 62134da..309b15da` 退出码 0、无输出。

### 硬性禁令检查

| 检查项 | 结论 | 证据 |
| --- | --- | --- |
| 改/删/弱化断言换通过 | PASS | `AgentRunServiceTest` 为 `+22/-1`，删除行是 surefire 配置行替换为新增 `orchestrator-enabled=false`，不是断言；新 E2E `+151/-0`、离线测试 `+107/-0`；排除文档后的 diff 无 `@Disabled`/`@Ignore`/`skipTests`/`xfail`/`pytest.mark.skip` |
| 跳测试不记录 | PASS | Java Skipped=0；pytest 9/710 全执行；无 skip/xfail 新增 |
| 关闭 lint/typecheck 消警 | PASS | `pom.xml`、CI、lint/typecheck 配置零 diff |
| Implementer 自宣通过 | 未作为证据 | 本报告仅使用 Verifier 亲自执行的命令输出与工作区状态 |
| 低风险绕高人审 | 未发现 | 本轮不签收、不合并 |
| 无签收合并 | 未发生 | 本轮不合并、不推送 |
| ReAct / LangGraph 运行时依赖 | PASS | `pom.xml` 零 diff；`agent` 包无 `LlmClient`/`ChatClient`/`OpenAI`/`DashScope` 命中 |
| 对被监控系统写操作 | PASS | Python/Java agent 代码无处置/写操作；`archive`/`/case` 零调用 |
| 运行记录写入主知识库 | PASS | `offline/corpus/**`、`offline/eval/**` 零 diff |
| 短时 JWT 出现在命令行/步骤/审计/日志 | PASS | 见「短时 JWT 通道检查」；argv/步骤/日志/审计均无 token |
| 子进程最小权限/租户边界 | **FAIL** | 子进程继承 `JWT_SECRET`/`H2_DB_PASSWORD`/`DASHSCOPE_API_KEY`，可伪造 platform token；见 P1 |

### P0 / P1

#### P0

无。

#### P1 子进程继承网关密钥，短时 JWT 租户/权限边界被旁路

- 位置：`src/main/java/com/opspilot/agent/AgentRunLauncher.java:84-88`；`ProcessBuilder` 未清空父进程环境，`environment().put(...)` 只追加 token/base/encoding。
- 事实：真实子进程读取到 `JWT_SECRET`、`H2_DB_PASSWORD`、`DASHSCOPE_API_KEY`；用捕获的 `JWT_SECRET` 伪造 platform token 后，`GET /api/v1/admin/audit/recent` 从普通 sre 的 403 变为 200。
- 影响：子进程可自签任意用户/租户 token、直接读库；短时 JWT 的租户/权限约束不再是有效边界，DB 与 LLM 密钥也暴露给子进程。
- 复现：见「子进程信任边界：FAIL（P1）」的临时 envdump 与 forged token 输出。
- 说明：JWT 出现在命令行/步骤/审计/日志的通道检查本身通过；失败点是子进程环境最小化与信任边界，不是 token 文本泄漏。

### 最终判定

**FAIL**

- 功能 AC-A3-1..8：PASS
- 安全项：FAIL（P1）
- P0：0
- P1：1
- 失败项：P1 子进程继承 `JWT_SECRET`/`H2_DB_PASSWORD`/`DASHSCOPE_API_KEY`，可伪造 platform token，租户/权限隔离被旁路
- 通过项：契约 §11 全部命令退出码 0；路径合规；Forbidden 零 diff；未删除/跳过/弱化断言；未合并/推送/签收

本报告不签收、不合并、不推送；需修复 P1 后重新验收。

## 第四轮（HEAD dbd1706，A3-M3 P1 复验）

### 绑定

| 项 | 值 |
| --- | --- |
| 工作区 | `C:\Users\Shing\AppData\Local\Temp\opspilot-impl-rca` |
| 被验 HEAD | `dbd1706a77c11385806479563e570ab24d94e47f` |
| 分支 | `codex/agent-bounded-orchestration` |
| 父提交 / 上轮报告 | `5269f2d` |
| 修复范围 | `5269f2d..dbd1706` |
| 开始 `git status --short` | 空 |
| 结束 `git status --short` | 空 |
| 执行时间 | 2026-11-29 01:43 – 02:10（Asia/Shanghai） |
| 执行者 | 独立 Verifier（不实现、不签收、不合并、不推送） |

本报告只采用 Verifier 亲自执行的命令输出与当前工作区状态；不引用实现方自评、置信度、转述日志或截图。前三轮原文保留不动。

### 逐条命令原始结果

| # | 命令 | 退出码 | 关键输出 |
| --- | --- | --- | --- |
| 1 | `mvn -B test` | 0 | `Tests run: 680, Failures: 0, Errors: 0, Skipped: 0`；99 个 surefire 报告汇总同为 680/0/0/0；`BUILD SUCCESS` |
| 2 | `mvn -o -B -DskipTests package` | 0 | `Building jar` / `repackage`；`BUILD SUCCESS` |
| 3 | `pytest e2e -q` | 0 | `9 passed in 44.80s` |
| 4 | `pytest offline\tests -q` | 0 | `710 passed, 1 warning in 93.08s`（仅既有 GBK 解码 warning） |
| 5 | `python offline\doc_numbers.py --check` | 0 | `OK 34 条文档数字与产物一致（53 处引用全部命中且相符）` |
| 6 | `bash scripts/check_panel_contract.sh` | 0 | `OK：面板契约十层一致` |
| 7 | `git diff --check` | 0 | 无输出 |

### 修复范围与实现

`git diff --name-only 5269f2d..dbd1706` 共 5 个文件：

```text
README.md
docs/ops/agent-bounded-runs.md
docs/repo-map.md
src/main/java/com/opspilot/agent/AgentRunLauncher.java
src/test/java/com/opspilot/agent/AgentRunLauncherEnvironmentTest.java
```

`AgentRunLauncher` 在 `builder.start()` 前执行 `builder.environment().clear()`，再通过 `orchestratorEnvironment(System.getenv(), token, base)` 只保留 `PATH`/`SystemRoot`/`SystemDrive`/`WINDIR`/`PATHEXT`/`COMSPEC`/`TEMP`/`TMP`/`USERPROFILE`/`APPDATA`/`LOCALAPPDATA`/`PROGRAMDATA`/`HOMEDRIVE`/`HOMEPATH`/`HOME`/`LANG`/`LC_ALL`，并注入 `OPSPILOT_AGENT_TOKEN`、`OPSPILOT_BASE`、`PYTHONIOENCODING`。新增测试 `AgentRunLauncherEnvironmentTest` 断言 `JWT_SECRET`/`H2_DB_PASSWORD`/`DASHSCOPE_API_KEY`/`DEMO_PASSWORD`/`PYTHONPATH` 均被丢弃。

### P1 CLOSED 证据

#### 1. 真实子进程环境

用真实 fat jar + 临时 `envdump.py` 作为 `OPSPILOT_AGENT_SCRIPT`，父进程显式设置 `JWT_SECRET`、`H2_DB_PASSWORD`、`DASHSCOPE_API_KEY`、`DEMO_PASSWORD`、`PYTHONPATH`，触发一次真实 run 后读取子进程环境：

```text
JWT_SECRET           absent
H2_DB_PASSWORD       absent
DASHSCOPE_API_KEY    absent
DEMO_PASSWORD        absent
PYTHONPATH           absent
OPSPILOT_AGENT_TOKEN present
OPSPILOT_BASE        present
PYTHONIOENCODING     present
PATH / SystemRoot / TEMP present
```

实测 `child_env_present`：

```json
{"JWT_SECRET":false,"H2_DB_PASSWORD":false,"DASHSCOPE_API_KEY":false,
 "DEMO_PASSWORD":false,"PYTHONPATH":false,
 "OPSPILOT_AGENT_TOKEN":true,"OPSPILOT_BASE":true,"PYTHONIOENCODING":true,
 "PATH":true,"Path":true,"SystemRoot":true,"TEMP":true}
```

首次探针把 `CAPDIR` 放在父环境，子进程直接 `KeyError: 'CAPDIR'`；这与“非白名单变量不继承”一致。改为脚本自身目录写捕获文件后成功。

#### 2. token 通道与 TTL

```text
argv_has_token=false
token_ttl_seconds=300
token_in_steps=false
jwt_prefix_in_steps=false
token_in_any_log=[]
jwt_prefix_in_any_log=[]
token_in_audit=false
jwt_prefix_in_audit=false
```

短时 JWT 仍在子进程环境变量 `OPSPILOT_AGENT_TOKEN`；命令行、步骤、审计正文、agent 日志均无 token 文本。

#### 3. 伪造 token 攻击

子进程用其可见的 `JWT_SECRET` 签名 platform token；由于该变量已 absent，脚本实际以 dummy 值签名：

```text
owner_token -> GET /api/v1/admin/audit/recent : 403
real_admin_token -> GET /api/v1/admin/audit/recent : 200
child_forged_admin_token -> GET /api/v1/admin/audit/recent : 401
control_parent_secret_forged_token -> GET /api/v1/admin/audit/recent : 200
```

`401` 是子进程伪造 token 的实际状态码；`200` 的 control 用测试进程持有的真实父密钥签名，证明 admin 端点本身可用，差异来自子进程不再持有 `JWT_SECRET`。

#### 4. 子进程仍能正常执行

真实 `offline/agent_upstream_demo.py` 在最小环境下触发一次运行：

```text
status=done  outcome=diagnosed  finishedAt_present=true
signature=[["triage","ask_ops","answered",1],
           ["followup","ask_ops","answered",1],
           ["finish","none","done",0]]
total_calls=2
cases_before=0  cases_after=0
```

真实编排器未因环境过窄启动失败；只读调用与步骤回写正常。

#### 5. 租户隔离回归

```text
跨租户 get_run / post_steps / get_list / post_create：404 / 404 / 404 / 404
```

### 路径合规与断言完整性

- `5269f2d..dbd1706` 5 个文件全部在契约 §10 Allowed paths 内。
- `pom.xml`、`offline/corpus`、`offline/eval`、`src/main/resources/policy`、`IngestionRunner.java`、`V14__incident_cases.sql`、`test_console_contract.py`、`doc_numbers.json`、`IncidentCaseService.java` 均零 diff。
- `git diff --check 5269f2d..dbd1706` 与工作区 `git diff --check` 均为 0。
- `AgentRunLauncher` 为 `+29/-3`，改动仅环境构造与 import；新增测试 `AgentRunLauncherEnvironmentTest` 为 `+44/-0`；`README.md`/`docs/repo-map.md` 仅计数更新。
- diff 无 `@Disabled`/`@Ignore`/`skipTests`/`xfail`/`pytest.mark.skip`；`mvn` Skipped=0；pytest 9/710 全执行。
- 未关闭 lint/typecheck；未删除/弱化/跳过断言；未合并、未推送、未签收。

### 最终判定

**PASS**

- P0：0
- P1：0（上轮 P1 CLOSED）
- AC-A3-1..8：PASS
- 契约 §11 全部验证命令退出码 0
- 路径合规；Forbidden 零 diff；硬性禁令逐项 PASS

本报告不签收、不合并、不推送；合并签收仍需人审四问与书面签收。
