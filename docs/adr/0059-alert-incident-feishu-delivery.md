# 事故外发飞书真送达：请求体原生签名、interactive 卡片与业务码不假绿

## 上下文

OS-ALERT-2（item 298）。`docs/ops/alert-push.md` 旧版中 `format: feishu` 只发 OpsPilot 统一签名头
（`X-OpsPilot-Timestamp` / `X-OpsPilot-Signature`），并注明若飞书侧开启「签名校验」需要网关/适配层
转换。飞书自定义机器人的签名校验实际读取**请求体顶层**的 `timestamp` 与 `sign`：
`sign = base64(HMAC-SHA256(key = timestamp + "\n" + secret, msg = b""))`。同仓库
`scripts/notify.py` 早已实现同一协议；于是 OpsPilot 网关的 Java outbox 出口与 Python 通知出口对
同一飞书机器人协议不一致，飞书开启签名校验时 Java 侧不可送达。

第二类问题是**假绿**：`IncidentPushDispatcher` 原先用 `BodyHandlers.discarding()` 丢弃响应体，
2xx 一律 `markSent`。飞书在签名错误等业务失败时返回 `HTTP 200 + {"code":19021,"msg":"sign match fail"}`；
outbox 会记 `sent`、增 `ok` 指标、不留 `last_error`，直接击穿「告警 5 分钟内真实送达人」的门禁口径。
`scripts/notify.py` 已经检查 HTTP 200 响应体里的 `code`，Java 侧没有。

第三，纯文本消息在值班场景可读性有限：级别、事故单、标题、时间、负责人与深链都需要值班人
自行拼读。既有 `incident_push_outbox` 行已经携带这些字段，不需要新增 DB 列或读取 query / 诊断正文 /
评论正文。

## 决策

1. **飞书原生签名写进请求体，与 `scripts/notify.py` 同协议**：`format=feishu` 且频道 `secret` 非空时，
   请求体顶层增加 `timestamp`（发送时刻 epoch 秒字符串）与
   `sign = base64(HMAC-SHA256(key = timestamp + "\n" + secret, msg = b""))`（标准 Base64）；
   `secret` 为空时不加 `timestamp`/`sign`，text 信封与旧版逐字段一致。
   Java（`IncidentPushPayload.feishuSign`）与 Python（`notify.build_message`）用同一固定 golden vector
   在两侧测试中互锁（合成夹具，非真实凭据）。
2. **默认发 interactive 卡片，失败回落带签名 text 且不静默**：`format=feishu` 默认发
   `msg_type=interactive` + 飞书卡片 JSON；卡片摘要只用 outbox 行既有字段——优先级（面板「优先级」）、
   指纹（事故单号 `incidentId`）、标题、创建时间（有 `dueAt` 时另列时限）、计数（投递记录 id）、
   事件类型与负责人——并带一个「查看事故单」深链按钮。深链基址先按 `safeUrl` 口径清洗
   （去 userinfo/query/fragment，只允许 http/https），再拼 `/?inc=<URL 编码的 incidentId>`，
   与面板 `handleDeepLink` 的 `inc` 口径一致。卡片不含 query / 诊断正文 / 评论正文 / 引用片段 /
   secret / `sign`。`ui-base-url` 为空/非法或卡片构造/序列化失败时，回落为**带签名**的 text 信封，
   照常走发送/重试/死信流程；回落原因经脱敏写成 `last_error = feishu card fallback: <原因>`，
   text 送达后仍保留该说明（`markSent` 新增保留说明的重载），让降级可见而不是静默改道。
3. **2xx 读有界响应体并判业务码，不假绿**：`format=feishu` 的 2xx 响应用自建有界订阅者最多保留
   前 64 KiB（超出丢弃，不无界缓冲）。空 body（0 字节）→ `sent`；非空但非 JSON 或根不是对象 →
   可重试失败 `feishu non-JSON response status=<status> bytes=<n>`；JSON 对象取 `code`，缺失/null/空白
   回退 `StatusCode`，两者皆缺省/空白或值为 0 → `sent`；非 0 → 可重试失败，`last_error` 形如
   `feishu code=<code> msg=<≤120 字符>`（`msg` 依次取 `msg`/`message`/`StatusMessage`，先截 120 字符
   再过既有 `sanitize`，整体 ≤500）。非 0 业务码走既有指数退避，attempts 达 `max-attempts` 转 `dead`；
   `last_status` 记该 2xx 状态码；不标 `sent`、不计 `ok`，只记 `retry`/`dead`。
4. **所有非 0 业务码统一按可重试失败处理，不猜码表**：只对协议已证实的 `19021`（飞书签名校验失败）
   在文档中举例，不硬编码错误码分类表，也不对未证实码做特殊分支；响应体原文不落库、不落日志。
5. **保留 OpsPilot 统一头与既有投递语义**：`secret` 非空时继续发 `X-OpsPilot-Timestamp` 与
   `X-OpsPilot-Signature: sha256=<hex>`，按**最终 rawBody**（含飞书 `timestamp`/`sign`）计算；保留
   `Idempotency-Key`。`generic` 通道的载荷、签名、2xx 即 `sent` 判据与指标完全不变；outbox 表结构、
   V1–V17 迁移、退避/静默期/限速/去重/管理端点语义不变；`scripts/notify.py` 投递逻辑不改。

## 否决项

- **不改 `scripts/notify.py` 投递语义**：Python 出口已被既有测试与真实部署验证；本批只在
  `offline/tests/test_notify.py` 追加同一 golden vector 断言做跨语言互锁，不动实现。
- **不做网关/适配层协议转换**：转换层意味着两处实现、两套时钟与两处排查点；让 Java 出口直接对齐
  飞书原生协议，才能与 `notify.py` 用同一向量锁死。
- **不猜飞书错误码分类表**：除 `19021` 作为已证实的签名失败例子外，未证实码不写死可重试/不可重试
  分类；统一可重试 + 死信 + 人工 retry 比错误分类安全。
- **不把业务码失败记成 `sent` 或计入 `ok`**：HTTP 200 只是传输成功，业务拒绝必须保持
  `pending`/`dead` 并留脱敏 `last_error`。
- **不新增 DB 迁移/列/依赖，不改 `generic` 与面板**：卡片摘要全部取自既有 outbox 行；不改管理面语义。
- **不静默丢弃卡片构造失败**：必须回落带签名 text 且 `last_error` 留原因，否则等于把告警变成
  「日志里看起来发了」。
- **不把 secret / sign / 完整 webhook URL / 完整 open_id 写进代码、日志、`last_error`、载荷、
  卡片、测试夹具或证据包**；测试夹具只用明显合成值。

## 后果

- 飞书机器人开启「签名校验」后，`format=feishu` 频道可直接送达；缺 secret 的旧配置行为不变。
- 飞书返回 HTTP 200 + 非 0 业务码时，outbox 行保持 `pending` 并退避重试，达上限转 `dead`
  （`last_status` 保留 2xx 状态码，`last_error` 保留脱敏业务码摘要），`ok` 指标不增；运营可按
  `docs/ops/alert-push.md` 的业务码排查表处理并手动 retry。
- 默认消息变为 interactive 卡片；`ui-base-url` 未配或非法时退回带签名 text，`last_error` 明示
  `feishu card fallback: ...`，值班仍能收到告警。
- 卡片深链经 `safeUrl` 清洗，不会把面板地址里的 query/userinfo 带进群消息。
- 回滚为 `git revert` 合并 commit：无迁移、无配置默认值变化；回滚后恢复旧 text-only 与旧假绿边界
  （已 `dead` 行可经既有管理端点人工重试）。

## 重开条件

若后续要让飞书卡片承载诊断摘要/评论区、引入新的业务码分类、或把多通道共享签名协议改动到
`scripts/notify.py`，须另立契约与 ADR 评审。本切片不做。
