# 验收契约：OS-ALERT-2 OpsShield 告警外发飞书真送达（原生签名 + interactive 卡片 + 业务码不假绿）

> **状态：已冻结（实现前单独提交）。**
>
> 判定：**必须走验收链路**——改变告警外发投递的签名协议、消息形态与成功/失败判据（业务语义）。
>
> Task ID：`os-alert-2` · 批名：**OS-ALERT-2** · item：298 ·
> 仓库：`shing26/OpsShield`（本地 worktree `os-alert-2`）·
> 分支：`shing26/os-alert-2` ·
> 实际基线：`origin/main @ cf776119188ea9d686ccd8e7146556bfed9a90d2`（2027-01-02 `git fetch origin main` 后回读）·
> 实际 HEAD：`cf776119188ea9d686ccd8e7146556bfed9a90d2`（开工时与基线一致）。
>
> 生成与裁决分离：本契约先于实现提交；实现由本会话（Implementer）完成；验收由独立异家族
> Codex Verifier（新会话）绑定 PR 精确 HEAD 亲跑本契约全部命令并产出证据包；实现方不得自宣通过。
> Shing 在 item 298 书面批准（批准时间早于合并）后才合并（仅合并，不部署 / 不发布 / 不打 tag /
> 不删分支）。
>
> 本契约合并冻结令修订（`os-alert-2-amendment.md`）覆盖草稿（`os-alert-1-contract-draft.md`）对应项：
> 改号 OS-ALERT-2、分支/worktree/基线、interactive 卡片、ADR 0059、`plans/os-alert-2.md`、
> Allowed paths 增补。

## 0. 背景与范围

**范围 = A：飞书外发真送达（原生签名 + interactive 卡片 + 业务码不假绿）。**

事实依据（只读核对，读代码可复核）：

1. **飞书外发只发 OpsPilot 头、不发飞书原生签名**。`docs/ops/alert-push.md` 旧版 §1 自认
   `format: feishu` 只发 `X-OpsPilot-Timestamp` / `X-OpsPilot-Signature`，若飞书侧开启签名校验
   需要在网关/适配层转换。飞书自定义机器人开启「签名校验」后会拒收这类消息。
2. **同仓库另一条告警到人出口早已实现正确协议**。`scripts/notify.py` 在 `kind == "feishu"` 且配了
   `OPSPILOT_FEISHU_SECRET` 时，把 `timestamp = str(int(time.time()))` 与
   `sign = base64(HMAC-SHA256(key=f"{ts}\n{secret}", msg=b""))` 写进**请求体**；
   `forward_channel` 还会检查 HTTP 200 响应体里的业务码（`code != 0` 判失败）。
3. **Java outbox 出口会「假绿」**。`IncidentPushDispatcher` 用
   `HttpResponse.BodyHandlers.discarding()` 丢弃响应体，2xx 一律 `markSent`；
   `IncidentPushPayload.feishu(...)` 只产 `{msg_type, content:{text}}`。
   飞书回 `HTTP 200 + {"code":19021,"msg":"sign match fail"}` 时，outbox 会标成 `sent`、
   发 `ok` 指标、不留 `last_error`——即 `docs/ops/production-gate.md` 点名的真实失效类型
   「接口 200 但证据静默丢失」，直接削弱门禁 2「告警能在 5 分钟内送达人」。
4. **既有测试只锁了 text 信封**（`IncidentPushDispatcherTest#feishuEnvelopeIsTextOnly`），
   未覆盖签名协议、interactive 卡片与业务码；`offline/tests/test_notify.py` 只测 Python 侧，
   两套实现没有同一固定测试向量互锁。

**与 OS-ALERT-1 的关系**：OS-ALERT-1（item 297，PR #186，合并 commit `cf77611`）已合并；
本批**不触碰**其 Alertmanager webhook 适配/入口面（`src/main/java/com/opspilot/alert/**`、
`AlertmanagerWebhookController`、`AlertmanagerPayloadParser`、V17 迁移等），也不在 OpsShield 里
新造渠道抽象——只把既有 outbox 的 `feishu` 格式对齐 `scripts/notify.py` 已证实的飞书协议，
并同批升级 interactive 卡片。

## 1. 交付物（D1–D6）

- **D1 飞书原生签名 + interactive 卡片**：
  - `format=feishu` 且频道 `secret` 非空：请求体顶层增加
    `timestamp`（发送时刻 epoch 秒，十进制字符串）与
    `sign = base64(HMAC-SHA256(key = f"{timestamp}\n{secret}", msg = b""))`（标准 Base64），
    与 `scripts/notify.py` 对同一 `(secret, timestamp)` 输出逐字符一致。
  - `secret` 为空时请求体不含 `timestamp`/`sign`。
  - `format=feishu` 默认发 `msg_type=interactive` + 飞书卡片 JSON（`card` 对象）：
    - 卡片摘要（全部取自 outbox 行既有字段，不新增 DB 列、不读 query/诊断/评论）：
      - 级别 → `priority`（面板「优先级」；空显示「未定」）；
      - 指纹 → `incidentId`（面板「事故单」；同一事故的稳定标识）；
      - 标题 → `title`；
      - 时间 → `createdAt`（ISO-8601 UTC，面板「创建」同源；有 `dueAt` 时另显示「时限」）；
      - 计数 → `deliveryId`（outbox 行 ID，既有 `deliveryId` 字段，管理面「投递记录 id」同源）；
      - 另含事件类型（面板文案：新建/指派/SLA 临期/SLA 超时/重新打开）与负责人（`recipient`）。
    - 带一个深链按钮「查看事故单」到 OpsShield 面板对应事故页面
      `safeUrl(deepLink(uiBaseUrl, incidentId))`；`uiBaseUrl` 为空或深链非法时卡片构造失败。
    - 卡片 JSON 不含 query / 诊断正文 / 评论正文 / 引用片段 / secret / `sign`；
      文案与面板口径一致，不发明新字段语义。
  - 降级路径：卡片构造失败（无有效深链、必需字段缺失、序列化异常等）时回落**带签名**的
    `text` 信封（与旧 `msg_type=content.text` 逐字段一致，`secret` 非空时仍带
    `timestamp`/`sign`），**不静默丢告警**：回落仍走正常发送 / 重试 / 死信流程；回落原因写入
    `last_error`（形如 `feishu card fallback: <原因>`，经既有脱敏截断；text 送达时也保留该说明，
    使降级可见）。既有 `feishuEnvelopeIsTextOnly` 断言保留（对应 text 兼容/回落路径），
    不得删改/弱化；另加 interactive 与回落断言。
  - 保留 OpsPilot 签名头（`X-OpsPilot-Timestamp` / `X-OpsPilot-Signature: sha256=<hex>`，
    按**最终 rawBody** 计算，body 已含飞书 `timestamp`/`sign`，仅在配 secret 时发送）与
    `Idempotency-Key`。
- **D2 飞书业务码回执（不假绿）**：
  - `format=feishu` 的 2xx 响应读取有界响应体（上限 64 KiB，超出截断；不得无界缓冲）。
  - 判定：
    - 空响应体（0 字节）→ 成功（`sent`）；
    - 非空但无法解析为 JSON 或根不是 JSON 对象 → 失败（可重试）：
      `last_error` 记 `feishu non-JSON response status=<status> bytes=<n>`（n 为读取到的有界字节数）；
    - JSON 对象：取 `code`，缺失/`null`/空白时回退取 `StatusCode`；两者都缺省/空白 → 成功；
    - 业务码为 0（数值 0 或字符串 `"0"`）→ 成功（`sent`）；
    - 业务码为非 0 的非空值 → **失败**：走既有指数退避重试（`result=retry`），重试达
      `max-attempts` 转 `dead`；`last_error` 形如
      `feishu code=<code> msg=<≤120 字符>`（`msg` 依次取 `msg` / `message` / `StatusMessage`，
      缺省为空；先截 120 字符再过既有 `IncidentPushPayload.sanitize`，整体截 500）；
      不得标 `sent`、不得计 `ok`；`last_status` 记该 2xx 状态码。
  - 所有非 0 业务码统一按可重试失败处理，不猜、不硬编码未证实的飞书错误码分类表；
    达 `max-attempts` 后 `dead`（可经既有管理端点人工 retry）。
- **D3 跨语言同协议锁**：Java 与 `offline/tests/test_notify.py` 用**同一固定 golden vector**
  `(secret, timestamp) → sign` 互锁（写死两侧测试；Python 侧只追加断言，不改既有断言）。
  测试夹具只用明显合成值（非真实凭据）。
- **D4 测试**：Java 单测覆盖 AC-1–AC-5：签名向量、带/不带 secret body、interactive 卡片内容与
  深链（含 safeUrl）、构造失败回落 text + `last_error`、业务码 0/非 0/旧字段 StatusCode/空 body/
  非 JSON、`200 + code=19021` → 重试 → `max-attempts` 后 `dead`、`attempts` 正确、
  `last_error` 脱敏（无 secret/sign/完整 URL）、generic 回归不变；不新增 skip/ignore。
- **D5 文档**：新增 `docs/adr/0059-alert-incident-feishu-delivery.md`（背景/决策/否决项/后果：
  为什么业务码必须判、为什么不改 `notify.py` 投递语义、为什么不用猜码表、为什么保留 OpsPilot 头、
  为什么卡片降级回 text 且留 `last_error`）；重写 `docs/ops/alert-push.md` 飞书章节
  （原生签名 + interactive 卡片 + 业务码排查表；`19021` 标为实测/协议已知例，未证实的不写死；
  去掉「需要网关/适配层转换」的旧边界）；按门闩需要同步 `docs/CONTEXT.md` / `docs/repo-map.md` /
  `README.md` / `offline/doc_numbers.json`。
- **D6 活体证据（仓库外）**：本地 Python HTTP stub 模拟飞书（按飞书协议验签 + 可切
  `code=0` / `code=19021` / 500 / 空 body 四态，含 interactive 卡片与 text 回落分支），
  起真 fat jar + `format=feishu` 频道 + 建 P1 事故，回读 outbox 行 / 指标 / `last_error`；
  证据写 `D:/HermesData/opsshield/os-alert-2-evidence.md`（仓库外）；
  临时 secret / webhook / open_id 不入仓、不进证据。

## 2. Acceptance criteria

- [ ] **AC-1 飞书原生签名。** `format=feishu` 且 `secret` 非空：请求体顶层含
      `timestamp`（发送时刻 epoch 秒字符串）与 `sign`（标准 Base64 的
      `HMAC-SHA256(key=f"{timestamp}\n{secret}", msg=b"")`）；与 `scripts/notify.py` 同一
      golden vector 逐字符相等（两侧互锁）。`secret` 为空时请求体无 `timestamp`/`sign`；
      回落 text 信封时字段为 `msg_type=text` + `content.text`（无 secret 时与旧版逐字段一致）。
- [ ] **AC-2 签名头兼容与 generic 零改动。** generic 通道：`X-OpsPilot-Timestamp` /
      `X-OpsPilot-Signature: sha256=<hex>` 与「原文 `timestamp + "." + rawBody`」不变；
      feishu 通道配 secret 时保留 OpsPilot 头（按最终 rawBody 计算）与 `Idempotency-Key`；
      generic 载荷/成功判据/指标完全不变。
- [ ] **AC-3 业务码判失败（不假绿）。** `format=feishu` 的 2xx 读取有界响应体（≤64 KiB）：
      业务码 0/缺省 → `sent`；空 body → `sent`；非空非 JSON/非对象 → 可重试失败并记
      `feishu non-JSON response status=<status> bytes=<n>`；`code`（或 `StatusCode`）非 0 →
      可重试失败，`last_error` 形如 `feishu code=<code> msg=<≤120 字符>`，重试至
      `max-attempts` 转 `dead`；不得标 `sent`、不得增 `ok` 指标。不猜码表。
- [ ] **AC-4 既有投递语义不回归。** outbox 表结构与 V1–V17 迁移不变（无新迁移）；
      2xx/429 `Retry-After`/5xx/408/超时退避/4xx 死信/`attempts` 上限/重启续投/静默期/
      限速/去重/管理查询与手动 retry/`generic` 2xx 即 `sent` 全部保持现状；
      旧指标 `aiops.incident.notify.webhook{result}` 映射规则不变。
- [ ] **AC-5 脱敏与不泄密。** `last_error` 与日志不含 secret、`sign`、完整 webhook URL
      （只允许 `safeUrl`）、URL query/userinfo；`msg` 先截 120 字符再过既有 sanitize
      （整体截 500）；响应体不落库、不落原始日志；卡片与 text 载荷不含 query/诊断正文/
      评论正文/引用片段/secret；卡片深链使用 `safeUrl` 口径。
- [ ] **AC-6 消息形态与降级。** `format=feishu` 正常发 `msg_type=interactive` 卡片，
      含级别（优先级）/指纹（事故单号）/标题/时间/计数（投递 id）与深链按钮；
      不含敏感正文；卡片构造失败回落带签名 `text` 信封且 `last_error` 记回落原因；
      既有 `feishuEnvelopeIsTextOnly` 断言保留且不弱化，另加 interactive 与回落断言。
- [ ] **AC-7 测试与文档。** Java 单测覆盖 AC-1–AC-6（含 `200 + code=19021` → 重试 →
      `max-attempts` 后 `dead`、`attempts` 正确、`last_error` 不含 secret/sign/URL、
      `200` 空 body → `sent`）；`offline/tests/test_notify.py` 追加同一 golden vector 断言
      （不改既有断言）；不新增 skip/ignore；新 ADR-0059、`docs/ops/alert-push.md` 重写飞书章节；
      门闩要求时同步 CONTEXT / repo-map / README / doc_numbers。
- [ ] **AC-8 范围、证据与流程。** `git diff --name-only origin/main...HEAD` 全部落在 Allowed paths；
      实现 worktree `git status --short` 为空；PR 描述含头部 SHA、复跑命令与读数、活体证据、
      CI 结果，并注明「未经 Shing 批准不合并」；证据包不含 secret / 完整 URL / 完整 open_id。

## 3. Verification commands（独立 Verifier 亲跑；实现 worktree 内）

环境：JDK 21（`E:/java/jdk21`）、Maven（`E:/java/apache-maven-3.9.14/bin/mvn.cmd`）、
Python venv（`D:/OpsPilot — AIOps/offline/.venv/Scripts/python.exe`）、bash（`E:/Git/bin/bash.exe`）。
本切片**不新增依赖**；Java 可离线跑。

```bash
cd "D:/orca/workspaces/OpsPilot — AIOps/os-alert-2"
git rev-parse HEAD
git status --short              # 须为空
git diff --name-only origin/main...HEAD
git diff --check

# Java 窄测 → 全量
E:/java/apache-maven-3.9.14/bin/mvn.cmd -o -Dtest=IncidentPushDispatcherTest,IncidentPushPayloadTest test
E:/java/apache-maven-3.9.14/bin/mvn.cmd -o test

# Python：飞书向量/notify 回归 → 全量（worktree 内 .venv 可能不存在，用主仓 venv）
cd offline
"D:/OpsPilot — AIOps/offline/.venv/Scripts/python.exe" -m pytest tests/test_notify.py -q
"D:/OpsPilot — AIOps/offline/.venv/Scripts/python.exe" -m pytest tests/ -q
cd ..

# 文档与面板门闩（CI 同口径）
E:/Git/bin/bash.exe scripts/check_panel_contract.sh
"D:/OpsPilot — AIOps/offline/.venv/Scripts/python.exe" scripts/check_public_copy.py --check
"D:/OpsPilot — AIOps/offline/.venv/Scripts/python.exe" offline/doc_numbers.py --check
"D:/OpsPilot — AIOps/offline/.venv/Scripts/python.exe" offline/provenance.py --check
cd offline && "D:/OpsPilot — AIOps/offline/.venv/Scripts/python.exe" eval/answer_eval.py --check

# PR 与 CI（HEAD 必须等于独立验收绑定的 SHA）
gh pr view <n> --json state,headRefOid,mergeable,statusCheckRollup
gh pr checks <n>
git status --short              # 收尾仍须为空
```

### 活体验收（本机 Python stub 模拟飞书；不接受实现方自评）

1. stub 监听 127.0.0.1 随机端口：读请求体 JSON，按飞书协议重算
   `base64(HMAC-SHA256(f"{timestamp}\n{secret}", b""))` 比对 `sign`；校验 `msg_type=interactive`
   与卡片结构/深链；默认回 `{"code":0,"msg":"success"}`；可切
   `{"code":19021,"msg":"sign match fail"}`、500、空 body 四态。
2. 起真 fat jar（H2 local + memory/mock + 临时 secret/webhook，不入仓库/不进证据），配
   `opspilot.incident.notify.channels.fs.format=feishu`、`url=http://127.0.0.1:<port>/hook`、
   `secret=<临时值>`、`ui-base-url=<临时面板地址>`、较小 `max-attempts`/退避便于观察。
3. 建 P1 事故 → 2s 内 stub 收到 1 次 POST；验签通过；outbox 行 `sent`、`attempts=1`；
   `aiops_incident_push_total{channel="fs",result="ok"}` 增加；body 不含 query/诊断正文；
   正文为 interactive 卡片且深链为 `?inc=<id>`。
4. 切 stub 回 `{"code":19021,...}` → 再建 P1 → 断言 outbox 行**不**直接变 `sent`：
   `attempts` 递增、退避间隔 ≥ 设计值、`last_error` 以 `feishu code=19021` 开头、
   达到 `max-attempts` 后 `status=dead`；指标只有 `retry`/`dead`，`ok` 不增；
   `last_error`/日志不含 secret、`sign`、完整 URL。
5. 切 stub 回 500 → 再建 P1 → 观察 retry 且不假绿；切回 `code=0` → 后续尝试转 `sent`。
6. 切 stub 回空 body 200 → 建 P1 → `sent`（兼容路径）。
7. 结束：`git status --short` 干净；证据包不含 secret、完整 URL、完整 open_id。

## 4. Allowed paths

```
plans/os-alert-2.md
src/main/java/com/opspilot/incident/          # 含新增 FeishuCardBuilder.java； IncidentPushPayload.java /
                                               # IncidentPushDispatcher.java / IncidentNotificationProperties.java /
                                               # IncidentPushOutboxStore.java（仅保留回落原因的 markSent 重载）
src/test/java/com/opspilot/incident/**
offline/tests/test_notify.py                   # 仅追加同一 golden vector 断言，不改既有断言
docs/adr/0059-alert-incident-feishu-delivery.md
docs/ops/alert-push.md
docs/CONTEXT.md                                # 仅词汇/契约需要时
docs/repo-map.md                               # 仅计数/新文件登记需要时
README.md                                      # 仅门闩/口径机械同步需要时
offline/doc_numbers.json                       # 仅门闩要求时
```

**登记为不得改动**：`scripts/notify.py`（投递逻辑）、`scripts/alert_bridge.py`、
`scripts/watchdog_alerts.py`、`docs/adr/0045-alert-push-outbox.md`、V1–V17 迁移、
`e2e/**`、`ops/**`、`.github/**`、moa-gateway 任意文件、OS-ALERT-1 的
`src/main/java/com/opspilot/alert/**` 与 webhook 入口/配置面。

## 5. Forbidden（边界）

- 不碰 OS-ALERT-1 已合并的 webhook 适配/入口面；不改 `scripts/notify.py` 投递语义
  （只在 `offline/tests/test_notify.py` 追加向量断言）。
- 不新增数据库迁移、不改 outbox 表结构（V1–V17 不动）、不改退避/静默期/限速/去重/
  管理端点语义；不改 `generic` 通道行为；不改面板/前端。
- 不新增依赖（Maven/pip/npm 均不加）；不引入 Redis/MQ/分布式锁；不改 ADR-0036 单实例边界。
- 不臆造飞书错误码分类表或未证实的协议细节；所有非 0 业务码统一可重试；
  不把 secret / `sign` / 完整 webhook URL / 完整 `open_id` 写进代码、日志、`last_error`、
  payload、卡片、测试夹具或证据包；测试用合成密钥不得是真实凭据。
- 不改/删/弱化既有断言；不跳测试不记录；不关 lint/typecheck 消警；不 `git add -A`。
- 不部署、不发布、不打 tag、不删分支；不重启/修改 OpsShield 日常计划任务与 Docker 栈
  （观察期暂停中，本批不要求起 Docker/WSL/Prometheus）。
- 未获 Shing 在 item 298 书面批准（批准时间早于合并）前不合并；实现方不自宣验收。

## 6. 回滚

单分支单 PR；无 DB 迁移、无配置默认值变化（`secret` 为空时无签名；`generic` 完全不变）。
`git revert` 合并 commit 即回到旧行为（恢复旧 text-only 假绿边界，已知风险）；
已 `dead` 的行可用既有管理端点人工重试。风险仅在「飞书业务码非 0 时不再假绿」与
「卡片构造失败回落 text 仍可送达」。

## 7. 人审四问（证据先填）

1. **改什么**：`IncidentPushPayload` / 新 `FeishuCardBuilder` 生成飞书原生签名与 interactive
   卡片（构造失败回落 text）；`IncidentPushDispatcher` 有界读取响应体、业务码非 0 判失败走重试/
   死信；`IncidentPushOutboxStore` 增加保留回落说明的 `markSent` 重载；Java/Python 测试、
   ADR-0059、`docs/ops/alert-push.md`、契约副本与门闩计数同步。无 DB 迁移、无新依赖。
2. **为何**：飞书开启签名校验时现状不可送达；HTTP 200 + 业务错误码会被记成 `sent`（假绿），
   违背门禁 2「真实送达人」；`notify.py` 已有同协议可对齐；卡片让值班人直接看到摘要与深链。
3. **影响**：仅 `format=feishu` 通道的请求体与成功判据；`generic`、outbox/重试/静默期/限速/
   管理端点语义不变；`secret` 为空时不加签名字段；text 回落与旧版信封兼容。
4. **回退**：`git revert` 合并 commit（无迁移/无配置默认变更），恢复旧行为（含旧假绿边界）。

## 8. 契约修订记录

- 2027-01-02：冻结（基线 `cf776119188ea9d686ccd8e7146556bfed9a90d2`）。按冻结令修订合并草稿：
  改号 OS-ALERT-2、`plans/os-alert-2.md`、分支/worktree、interactive 卡片（覆盖草稿 Q2「仅 text」）、
  ADR-0059、Allowed paths 增补（`src/main/java/com/opspilot/incident/` 与回落 `markSent` 重载）。
- 2027-01-02：勘误 Verification commands 的 provenance 路径：仓库实际为 `offline/provenance.py`
  （CI 同口径在 `offline/` 下执行 `python provenance.py --check`）；原稿 `offline/eval/provenance.py`
  不存在。验收判据不变。
