# 验收契约：OS-ALERT-1 Alertmanager webhook 入口适配（item 297）

> 判定：**必须走链路**——新增外部协议入口、租户映射与告警诊断状态落库。
>
> 批准：Shing 于 2027-01-02 批准（队列第 2 批，item 297）。
> 冻结基线：`2217f462f906234c46604df6032b9ec7e0fb8f4d`（`origin/main`，2027-01-02）。
> 分支：`shing26/os-alert-1`；worktree：`os-alert-1`；任务 ID：`OS-ALERT-1`。
>
> 本契约只覆盖 item 297：Alertmanager webhook 标准适配器 + 真实格式回放集 + 推理不可用降级直通。
> 另一批（飞书外发真送达）已改号 OS-ALERT-2，不在本契约、本分支与本 worktree 内。
>
> 生成与裁决分离：本文件先于实现提交；实现由本会话（Implementer）完成，验收由独立 Codex
> Verifier 按本契约复跑；实现方不得自宣通过。

## 背景与现状

- 现有真实告警输入是宿主侧 `scripts/alert_bridge.py`：收 Alertmanager webhook 后以人身份
  （JWT）逐条打 `/api/v1/copilot/chat/stream`，网关侧在 `ChatOrchestrator` 落
  `alert_intake`（`(tenant, alert_id)` 主键），并以 `FingerprintService.identity(alertId)`
  做 L1/SingleFlight/滑动窗口的收敛键。
- 桥把 `status` 编进 `alertId`（`alertname|job|error_code|status`），所以 resolved 是另一条身份，
  无法关闭 firing 行；桥也不传标准 Alertmanager `fingerprint`，且不是网关原生入口。
- `alert_intake` 只有告警生命周期 `alert_status`（firing/resolved），没有诊断结果状态；
  LLM/RAG 不可用时告警请求失败，台账无法表达「已落库但未诊断」。
- 因此本批在网关内新增 Alertmanager 标准 webhook 入口，复用既有入账、收敛与诊断链路，
  不平行造第二套排障系统。

## Allowed paths

- `plans/OS-ALERT-1.md`（本契约）
- `src/main/java/com/opspilot/alert/**`（新增 Alertmanager webhook 适配/解析/鉴权与
  `AlertIntake` 诊断状态/resolved 收敛；不新建平行诊断链路）
- `src/main/java/com/opspilot/gateway/ChatOrchestrator.java`（仅：webhook 已预落库时避免
  重复计数；把告警诊断终态回填 `diagnosis_status`；不改检索/排序/LLM 主链口径）
- `src/main/java/com/opspilot/config/OpsPilotProperties.java`（仅新增 `alert.webhook` 配置段）
- `src/main/resources/application.yml`（仅新增 `opspilot.alert.webhook.*`，默认关闭/空值）
- `src/main/resources/db/migration/V17__alert_diagnosis_status.sql`（仅新增诊断状态列；
  不改 V9 历史迁移）
- `src/main/resources/static/index.html`（仅告警入口表格增加状态展示，消费 `alertStatus` /
  `diagnosisStatus`，不改轮询频率与其他面板契约）
- `src/test/java/com/opspilot/alert/**`（webhook 鉴权、协议解析、回放集、收敛 resolved、
  脏字段、降级直通测试）
- `src/test/java/com/opspilot/gateway/ChatOrchestratorTest.java`（仅新增诊断状态回填/
  跳过重复计数用例）
- `src/test/java/com/opspilot/auth/FlywayMigrationTest.java`（仅新增 V17 断言）
- `src/test/java/com/opspilot/store/it/PostgresStoreStorageIT.java`（仅新增 V17/
  resolved/诊断状态 SQL 断言）
- `src/test/java/com/opspilot/store/it/PostgresMigrationStorageIT.java`（仅把迁移计数
  16→17 与 V1..V17 断言同步到 V17；属于新增迁移的机械约束，不改其它断言）
- `src/test/resources/alertmanager/**`（真实 Alertmanager 格式回放样本 JSON）
- `.env.example`（仅新增 `ALERT_WEBHOOK_*` 空占位，不含真实凭据）
- `docs/adr/0058-alertmanager-webhook-adapter.md`
- `docs/ops/alertmanager-webhook.md`
- `docs/CONTEXT.md`（仅新增/修订告警入口与适配器词条）
- `docs/repo-map.md`（仅登记新入口/文件）
- `README.md`（仅机械同步 Java 测试计数 806→826 与 ADR 篇数 57→58，不含其它改动）
- `offline/doc_numbers.json`（仅当文档/测试计数变化时同步）

**登记为不得改动**：`src/main/java/com/opspilot/retrieval/**`、`src/main/java/com/opspilot/llm/**`
（Mock/LlmClient 生产实现）、`src/main/java/com/opspilot/config/OpsPilotProperties.java` 的
`retrieval` 段、`src/main/resources/application.yml` 的 `opspilot.retrieval.*`（尤其
`bge-rerank-enabled` 门禁 FAIL 默认关不变）、现有 `scripts/alert_bridge.py`、`ops/alerting/**`、
`docker-compose.yml`、已有 `plans/*.md`、`src/main/resources/db/migration/V1..V16`。

## 判定口径（实现必须满足）

### 1. 协议与入口

- 新端点：`POST /api/v1/integrations/alertmanager/webhook`，接收 Alertmanager webhook 标准 JSON：
  顶层 `version/groupKey/status/receiver/groupLabels/commonLabels/commonAnnotations/externalURL/alerts[]`；
  每条 `status/labels/annotations/startsAt/endsAt/generatorURL/fingerprint`。未知字段忽略。
- 解析使用现有 Jackson 3（`tools.jackson.databind.*`），不新增生产依赖。
- 入口位于 `/api/v1/integrations/**`（现有 `JwtAuthFilter` 不守卫该前缀，与
  `ExecutorCallbackController` 同形态），由 Controller 自己做机器鉴权；**不得**把该路径加入
  JWT 放行或改成无鉴权写入。

### 2. 鉴权与租户上下文（安全默认关闭）

- 配置只从环境注入：`opspilot.alert.webhook.token`、`.tenant`、`.subject`（默认
  `alertmanager`）、`.auth-level`（默认 1，决定诊断检索密级）。
- **启用条件**：`token` 与 `tenant` 均非空白；任一为空则端点视为未启用，返回 404 且零写入
  （与 Alertmanager 未配置 receiver 的现状一致，不暴露写入面）。
- 请求必须带 `Authorization: Bearer <token>`，常量时间比较；缺失/错误/格式不符返回 401
  且零写入、留鉴权拒绝审计。
- `tenant` 只来自配置，**永远不从 payload/query/header 的 tenant 字段读取**；payload 里出现
  `tenant` label 也忽略（不作为租户、不作为诊断请求的租户）。
- 诊断以配置的主体身份进入既有链路：`UserContext(subject, "integration", authLevel, tenant)`，
  复用既有准入/配额/审计/检索租户×密级过滤。

### 3. fingerprint → 收敛键与告警身份

- 告警身份（`alert_intake.alert_id`）在 firing 与 resolved 间必须稳定一致，**不含 status**：
  - 有合法 `fingerprint`（清洗后非空、≤64 个 `[A-Za-z0-9]` 字符）：`alertId = "am-" + fingerprint`；
  - `fingerprint` 缺失/空白/类型异常：由清洗后的 labels 派生稳定键——按 key 字典序拼接
    `k=v`（`\n` 分隔，`tenant` label 不参与），SHA-256 取前 32 位十六进制，`alertId = "am-" + 32hex`；
  - labels 也缺失/非对象/为空时，用可见的 `alertname/job/error_code` 作为伪 labels 派生；
    仍为空则落确定性的 `am-unlabeled` 桶并在响应标记 `degraded=true`（可辨识降级，不 500）。
- 同一 `alertId` 的收敛键沿用现有 `FingerprintService.identity(alertId)`（不新造哈希规则），
  与 `alert_intake` 的 `(tenant, alert_id)` 主键共同保证：同 fingerprint 重复 firing 收敛到
  同一行（`seen_count+1`、`first_seen` 不变）且同一 SingleFlight/L1/滑窗键；不同 alerts
  在同一 payload/组内逐条独立处理（保持既有「摊平」语义），不互相压成一条。
- 冲突处理：显式 `fingerprint` 是 Alertmanager 的去重权威，同 fingerprint 视为同一告警，
  即使 labels/annotations 文本变化也不新建第二行；可变字段按现有清洗/截断口径更新。
  缺失 fingerprint 的派生键仅用于降级，响应标记 `derivedFingerprint=true`。
- 组级关联沿用既有 `am-` 关联键规则（`groupKey` + 组内最早 `startsAt` → `am-<32hex>`），
  作为 `trace_id` 落入台账/审计，不改变现有 `X-Trace-Id` 形状。

### 4. resolved 关闭与幂等

- 每条 alert 的有效状态取自身 `status`；缺失/非法时回退组级 `status`；仍无法识别按 firing
  之外的未知状态跳过并计数（不诊断、不新建脏行）。
- `status=resolved`：
  - 不提交诊断、不新建告警行；
  - 命中 `(tenant, alertId)` 时把 `alert_status` 置 `resolved`；重复 resolved 不再改
    `seen_count/last_seen`（幂等，响应 `already_resolved`）；
  - 未命中（无 firing 行/已过保留期）时返回 `unknown`，零插入；
  - 已 resolved 的同一 `alertId` 再次 firing 时重新置 `firing`、`seen_count+1` 并重新诊断。
- 关闭口径落在既有告警台账 `alert_status`；不自动关闭/改写人工事故单。

### 5. 脏字段与边界

- JSON 不可解析或根不是对象 / `alerts` 缺失或非数组 → 400（客户端错误，不 5xx）。
- `alerts` 为空数组 → 200、`processed=0`、零写入；非对象 alert 元素跳过并计入 `skipped`，
  不抛 500。
- labels/annotations/fingerprint 缺失或类型异常一律按缺失降级处理（不得让请求失败或写脏值）；
  清洗沿用现有口径：去控制字符/空白折叠、按台账列宽截断（summary 200、service 128、env 32、
  error_code 64、alert_status 32、trace_id 64、alert_id ≤128），超长不 500；未知字段忽略。
- 响应形状固定为 JSON：
  `{ "processed": n, "firing": n, "resolved": n, "skipped": n, "diagnosisSubmitted": n,
     "degraded": bool, "derivedFingerprint": n, "results": [...] }`
  （`results` 仅含 `alertId`、`status`、`outcome`，不回显原始标注/凭据）。

### 6. 降级直通（不丢告警、不假装已诊断）

- 新增迁移 V17：`alert_intake.diagnosis_status VARCHAR(16) NOT NULL DEFAULT 'undiagnosed'`；
  取值闭集 `undiagnosed | diagnosed`（既有行缺省按 `undiagnosed`，不伪造已诊断）。
- firing 告警**先落库**（`alert_status=firing`、`diagnosis_status=undiagnosed`）再尝试诊断；
  诊断经既有 `ChatOrchestrator`/准入/配额/检索/LLM 链路。
- 任一诊断不可用场景——准入满/配额 429、检索异常、LLM 异常/429、L2 SOP 兜底、低置信拒答/
  澄清——都不得丢告警、不得让 webhook 返回 5xx/阻断落库；该行保持或回填
  `diagnosis_status=undiagnosed`，webhook 仍 200。
- 只有经过真实检索与 LLM 生成、非拒答/非 SOP 的答案才回填 `diagnosis_status=diagnosed`；
  缓存/单飞回放的合格答案同样视为已诊断。
- 恢复处理：后续 firing 重复投递会再次进入既有诊断链路；先前因不可用未诊断的行在同一
  `(tenant, alertId)` 上收敛并回填 `diagnosed`。台账读接口
  （`/admin/alerts/recent`、`/admin/alerts/history`）与面板状态列增加 `diagnosisStatus`。
- 必须可由测试注入的不可用推理桩证明（不是只靠日志断言）：桩抛错时行仍在且为
  `undiagnosed`；换回可用桩后再次投递，行变为 `diagnosed`。

### 7. 真实格式回放集

- 仓库内 `src/test/resources/alertmanager/replay/` 提供真实 Alertmanager webhook 形状样本，
  至少覆盖：
  1. `duplicate-firing-01.json` + `duplicate-firing-02.json`（同 fingerprint 重复 firing，
     注解易变文本不同 → 一行、`seen_count` 递增、同一收敛键）；
  2. `resolved.json`（同 fingerprint resolved，分组 `status` 与逐条状态均覆盖）；
  3. `resolved-unknown.json`（无 firing 行的 resolved → 零插入、幂等）；
  4. `dirty-missing.json`（labels/annotations/fingerprint 缺失、类型异常、空 alerts、未知字段、
     超长字符串、非对象元素）；
  5. `multi-alert-mixed.json`（一组多告警、firing/resolved 混合、组级 status 回退、多组载荷）。
- 回放验证由 Java 测试读取这些样本并断言收敛/关闭/不崩/降级直通；样本本身是真实协议格式，
  不是手搓内部 DTO。

## Acceptance criteria

- [ ] **AC-1 协议适配**：标准 Alertmanager webhook payload 可被原生端点解析；firing 逐条进入
      既有 `AlertIntake` + `ChatOrchestrator` 链，不新建平行台账/诊断链；无新增生产依赖。
- [ ] **AC-2 鉴权与租户**：未配置 → 404 零写入；缺/错 token → 401 零写入；payload/query 的
      tenant 不生效；只按配置 tenant 落库；配置主体走既有准入/配额/审计；有越权/未授权测试。
- [ ] **AC-3 收敛**：同 fingerprint（或缺 fingerprint 时同派生键）的重复 firing 落同一
      `(tenant, alert_id)` 行、`seen_count` 递增、不新造行；收敛键等于
      `FingerprintService.identity(alertId)`；多告警组逐条独立。
- [ ] **AC-4 resolved**：resolved 只关闭既有行（`alert_status=resolved`），重复 resolved
      幂等且不新建未诊断行；未知 resolved 零插入；resolved 后再 firing 可重开并重诊断。
- [ ] **AC-5 脏字段**：缺失/类型异常/空数组/超长/未知字段/非对象元素/畸形 JSON 均不 500；
      返回码与降级响应可辨识；截断到既有列宽；无异常堆栈泄漏到响应。
- [ ] **AC-6 降级直通**：注入推理不可用桩（LLM 抛错/RAG 失败）时 firing 仍先落库，行
      `diagnosis_status=undiagnosed`，webhook 200 不丢；恢复后重复投递回填 `diagnosed`；
      不把 SOP/拒答冒充已诊断。
- [ ] **AC-7 回放集**：仓库内真实格式样本齐全；回放测试全过（重复、resolved、脏字段、
      多组/多告警、降级直通）。
- [ ] **AC-8 迁移与向后兼容**：V17 在空库与既有 V16 库升级均通过；既有行获得
      `undiagnosed` 缺省；V1..V16 不修改；既有 `alert_status` 语义与既有测试不回归。
- [ ] **AC-9 观测与文档**：台账视图与面板暴露 `diagnosisStatus`；ADR-0058 记录入口鉴权、
      租户映射、身份/冲突、resolved、降级状态与回滚；运维文档给 Alertmanager
      `http_config.authorization` 配置与回放命令；`offline/doc_numbers.json` 同步。
- [ ] **AC-10 范围与证据**：变更只在 Allowed paths；`git diff --check` 干净；单 PR 指向
      `main`，描述含 item 297、契约文件、基线/HEAD SHA、验证命令与结果；不合并、不部署、
      不打 tag。

## Verification commands（Verifier 亲自重跑）

环境前置：JDK 21、Maven（本机 `E:/java/apache-maven-3.9.14/bin/mvn.cmd`）、Python 3.11。

```powershell
cd "D:/orca/workspaces/OpsPilot — AIOps/os-alert-1"
git rev-parse HEAD
git status --short                                  # 必须为空
git diff --name-only origin/main...HEAD             # 逐项对照 Allowed paths
git diff --check

# 窄测：告警适配/回放/降级 + 迁移 + 既有告警台账
E:/java/apache-maven-3.9.14/bin/mvn.cmd -o -B -Dtest="com.opspilot.alert.*Test,com.opspilot.gateway.ChatOrchestratorTest,com.opspilot.auth.FlywayMigrationTest" test

# 相关回归：网关/告警/风暴/配置（按实际测试类名补全）
E:/java/apache-maven-3.9.14/bin/mvn.cmd -o -B -Dtest="AlertIntakeServiceTest,AlertIntakeBestEffortTest,AlertHistoryCursorTest,ChatOrchestratorTest,AdminControllerTest,FingerprintServiceTest,SlidingWindowServiceTest,SingleFlightRegistryTest,FlywayMigrationTest,OpsPilotPropertiesValidationTest" test

# 全量 Java 测试（含空库迁移与 H2 存储）
E:/java/apache-maven-3.9.14/bin/mvn.cmd -o -B test

# 真栈迁移计数（可选：本机有 Docker 时）
E:/java/apache-maven-3.9.14/bin/mvn.cmd -o -B -Pstorage-it -Dtest="PostgresMigrationStorageIT,PostgresStoreStorageIT" -Djacoco.skip=true test

# 全量离线护栏
python -m pytest offline/tests -q
python scripts/check_public_copy.py --check
python offline/doc_numbers.py --check
git status --short                                  # 仍须为空
```

真实回放说明（不伪造外部 Alertmanager）：

- 回放样本位于 `src/test/resources/alertmanager/replay/`；
- Java 回放测试以 `MockMvc`/服务层直接投递这些文件并断言 `alert_intake` 行、`alert_status`、
  `diagnosis_status`、`seen_count` 与收敛键；
- 如做进程级手工回放，须另起隔离内存实例并配置
  `ALERT_WEBHOOK_TOKEN` / `ALERT_WEBHOOK_TENANT`，用 `curl -H 'Authorization: Bearer ...'`
  投递样本；不得把真实 token 写入仓库或证据。

## Forbidden

- 不做 Zabbix、云厂商或其它私有告警格式；不做多告警源平台化/适配器注册中心。
- 不改检索/Reranker 口径（`opspilot.retrieval.bge-rerank-enabled` 默认关与门禁 FAIL 不变）、
  不改 Prompt/LLM 生产实现、不改指纹文本归一化口径与既有 `alertId → identity` 规则。
- 不新增生产依赖；不改已有 V1..V16 迁移；不删除/弱化既有断言，不 skip 测试不登记，
  不关 lint/typecheck。
- 不把 payload/query/header 的 tenant 当作租户；不把未配置或未授权的 webhook 变成可写入口；
  不把 SOP/拒答/失败答案标记为已诊断；不在 webhook 线程做长阻塞诊断导致丢告警。
- 不修改/替换现有 `scripts/alert_bridge.py` 与 `ops/alerting/**` 部署配置（本批只新增网关
  原生入口）；不部署、不发布、不打 tag、不删分支、不自动合并。
- 不合并、不部署；合并前必须有独立 Verifier 通过证据与 Shing 在 item 297 的书面批准回读。

## 契约修订记录

- 2027-01-02：冻结（基线 `2217f462f906234c46604df6032b9ec7e0fb8f4d`）。仅覆盖 item 297；
  飞书外发批已改号 OS-ALERT-2，不在本契约。冻结后仅 Planner 可按规范记录修订。
- 2027-01-02：修订（实现前勘察发现）——`PostgresMigrationStorageIT` 硬编码迁移计数
  `CONTRACT_MIGRATIONS = 16`，新增 V17 后必须同步为 17（及 V1..V17 断言），故加入
  Allowed paths；仅此一处机械断言，无其它扩范围。
- 2027-01-02：修订（实现后验证发现）——新增 20 个 `@Test`（806→826）与 ADR-0058
  （57→58）后，`python offline/doc_numbers.py --check` 与 `offline/tests/test_doc_numbers.py`
  因 `README.md` 计数引用陈旧而失败；经协调方批准把 `README.md` 加入 Allowed paths，仅机械
  同步测试数 806→826（badge 数字 / alt / 正文）与 ADR 篇数 57→58（两处）；无其它 README 改动。
