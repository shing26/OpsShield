# Alertmanager 标准 webhook 原生入口：复用台账与诊断链，先落库再诊断

## 上下文

OS-ALERT-1（item 297）。现有真实告警输入走宿主侧 `scripts/alert_bridge.py`：
收 Alertmanager webhook 后以人工身份（JWT）逐条调用 `/api/v1/copilot/chat/stream`。
桥把 `status` 编进 `alertId`，因此 resolved 是另一条身份，无法关闭 firing 行；
桥也不传 Alertmanager 权威 `fingerprint`，且不是网关原生入口。

同时 `alert_intake` 只有告警生命周期 `alert_status`（firing/resolved），没有诊断结果状态：
LLM/RAG 不可用时请求失败，台账无法表达「已落库但未诊断」。而检索/Reranker 口径与
告警入口鉴权不能在本批被顺带改动。

## 决策

1. **新增网关原生 endpoint，不改桥与部署面**：`POST /api/v1/integrations/alertmanager/webhook`
   接收标准 Alertmanager webhook JSON（`version/groupKey/status/receiver/groupLabels/
   commonLabels/commonAnnotations/externalURL/alerts[]`）。解析用现有 Jackson 3，
   **不新增生产依赖**；未知字段忽略，畸形根/alerts 非数组返回 400，不返回 5xx。
   该路径不在 `JwtAuthFilter` 守卫前缀内（与 `ExecutorCallbackController` 同形态），
   由 Controller 自带机器鉴权。
2. **安全默认关闭，租户只来自配置**：`opspilot.alert.webhook.token` 与 `.tenant` 任一为空
   即视为未启用，端点返回 404 且零写入；启用后请求必须带
   `Authorization: Bearer <token>`，常量时间比较，缺失/错误返回 401 并留鉴权拒绝审计。
   `tenant`、`subject`、`auth-level` 只来自配置；payload/query/header 中的 tenant 一律忽略，
   诊断主体为 `UserContext(subject, "integration", authLevel, tenant)`，复用既有
   准入/配额/审计/检索租户×密级过滤。
3. **fingerprint 映射到既有告警身份与收敛键**：
   - 有合法 `fingerprint`（≤64 且 `[A-Za-z0-9]`）：`alertId = "am-" + fingerprint`；
   - 缺失/非法：由清洗后的 `labels` 按 key 字典序拼 `k=v`（排除 `tenant` label）
     取 SHA-256 前 32 位十六进制 → `alertId = "am-" + 32hex`，响应标记
     `derivedFingerprint` / `degraded`；labels 也为空时退化到
     `alertname/job/error_code`，仍为空则落确定性 `am-unlabeled` 桶；
     显式 `fingerprint` 但 `labels` 缺失/为空、`annotations` 缺失摘要
     （`summary` 与 `description` 均空）或字段类型异常时同样置 `degraded=true`，
     按既有清洗/截断口径落库且不 500；`service` 沿用列宽 128 截断，不提前截成 64；
   - `status` 不参与身份，使 firing 与 resolved 落在同一 `(tenant, alert_id)` 行；
     收敛键继续是既有 `FingerprintService.identity(alertId)`（L1/SingleFlight/滑窗/审计），
     不新造哈希口径。组级关联键沿用 `groupKey + 组内最早 startsAt → am-<32hex>`
     作为 `trace_id`，只做关联不进缓存键。
4. **resolved 只关闭既有行**：逐条 `status` 优先，缺失/非法回退组级 `status`；
   仍无法识别则跳过并计数。`resolved` 不提交诊断、不新建行；命中已 firing 行则置
   `alert_status=resolved`，重复 resolved 幂等返回 `already_resolved` 且不改
   `seen_count/last_seen`；未知 alertId 返回 `unknown` 零插入。已 resolved 后再 firing
   重新置 firing、`seen_count+1` 并重置为未诊断重新走诊断，不自动关闭/改写人工事故单。
   每轮 firing 分配独立诊断世代并进入 SingleFlight 组键：resolved 清掉旧世代，
   旧世代在途答案（成功或失败）不得回填或阻断 refire 的新世代，同世代并发重复
   firing 仍正常合流。L1 缓存键按世代命名（`fp:gen=<N>`），同世代复用、新世代
   不命中旧条目；webhook 告警世代跳过跨世代共享的 L2 语义缓存读写，确保
   resolved 前的旧成功答案不会被 refire 回放，非告警 chat 的 L1/L2 行为不变。
5. **先落库再诊断，失败保持未诊断**：V17 给 `alert_intake` 增加
   `diagnosis_status VARCHAR(16) NOT NULL DEFAULT 'undiagnosed'`（取值闭集
   `undiagnosed | diagnosed`）。每条 firing 先写入台账（firing + undiagnosed），
   再复用 `AdmissionGate` / `QuotaService` / `ChatOrchestrator` 异步诊断；
   准入满、配额 429、检索异常、LLM 异常/429、L2 SOP 兜底、低置信拒答/澄清一律保留
   告警并维持 `undiagnosed`，webhook 仍返回 200（不触发整组重发风暴）。
   只有真实非拒答/非 SOP 答案（含缓存/单飞回放）才由编排终态 sink 回填 `diagnosed`；
   已诊断行不因一次重试失败被降级。后续重复 firing 会再次进入既有诊断链，
   恢复后在同一行回填 `diagnosed`。
6. **回放集与面板**：`src/test/resources/alertmanager/replay/` 固化真实 Alertmanager 形状样本
   （重复 firing、resolved/显式 resolved/未知 resolved、空数组、脏字段/超长/未知字段、
   多组多告警），由 Java 回放测试驱动 Controller 断言台账行、收敛、关闭、不崩与降级直通。
   `/admin/alerts/recent`、`/admin/alerts/history` 与告警入口表格增加 `diagnosisStatus`
   展示，不改轮询频率与其它面板契约。

## 否决项

- **不做 Zabbix / 云厂商私有格式或多告警源平台化**：本批只接 Alertmanager 标准协议，
  不建设适配器注册中心。
- **不修改 / 不替换既有 `scripts/alert_bridge.py` 与 `ops/alerting/**`**：本批只新增网关
  原生入口，现有桥继续可用。
- **不信任 payload 租户，不做未鉴权写入**：未配置或未授权时零写入，不能把入口变成跨租户
  写入面；tenant 不进入 `alertId` 或派生 fingerprint。
- **不把失败、SOP 兜底或拒答标成已诊断**，也不在 webhook 线程做长阻塞诊断导致丢告警。
- **不改检索/Reranker 口径**（`bge-rerank-enabled` 默认关与门禁 FAIL 不变），
  不改 Prompt / LLM 生产实现、指纹文本归一化口径与 `alertId → identity` 规则。
- **不新增生产依赖、不改 V1..V16 历史迁移、不弱化既有断言**；不合并、不部署、不打 tag。

## 后果

- Alertmanager 可直接以 `http_config.authorization` 投递到网关；未启用时保持 404 不可见。
- 告警台账多一列 `diagnosis_status`，旧行自动为 `undiagnosed`；面板与历史接口多
  `diagnosisStatus` 字段，旧客户端忽略即可。
- 重复 firing 会追加一次台账 `seen_count` 并可能复用缓存诊断结论；resolved 不增计数。
- 推理不可用期间告警不丢但暂不诊断，恢复后需由后续 firing 重投触发重新诊断；
  面板能明确区分「触发中/已恢复」与「已诊断/未诊断」，不制造假绿。

## 重开条件

若后续需要多告警源平台化、非标准协议接入、或把 `diagnosis_status` 扩展为更细的失败原因
枚举/自动重试队列，必须另立契约与 ADR 评审；本切片不做。
