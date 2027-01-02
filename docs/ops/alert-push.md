# 告警/事故外发运维手册（ADR-0045 / ADR-0059）

本文只讲**外发到 IM 频道**：怎么配、怎么验签、怎么排查死信、怎么手动重试。
站内通知（铃铛）不受本文配置影响，始终开启。

## 1. 最小配置（generic）

```yaml
opspilot:
  incident:
    notify:
      created-min-priority: P2          # 建单外发下限；P1/P2 建单即入队
      ui-base-url: https://ops.example.com   # 空=载荷不带深链
      quiet-hours: 22:00-08:00          # 全局静默期；P1 不受限
      timezone: Asia/Shanghai
      channels:
        oncall:
          format: generic
          url: ${ONCALL_WEBHOOK_URL}
          secret: ${ONCALL_WEBHOOK_SECRET}   # 可选；空=不签名
          min-priority: P2
          kinds: created,assigned,sla_due_soon,sla_breached,reopened
          enabled: true
          rate-limit-per-second: 5
```

`kinds` 为空 = 全部事件；`min-priority` 默认 `P3`；频道 `quiet-hours` 为空时继承全局。
URL 为空表示该频道禁用。

旧配置仍然可用：`webhook-url` + `webhook-format` 会映射成一个名为 `default` 的通道。
**新旧同时配置会启动失败**——避免「到底发哪」不可解释。

### 飞书（feishu）

```yaml
opspilot:
  incident:
    notify:
      ui-base-url: https://ops.example.com   # 卡片深链基址；空=feishu 卡片构造失败并回落带签名 text
      channels:
        feishu-oncall:
          format: feishu
          url: ${FEISHU_BOT_WEBHOOK}
          secret: ${FEISHU_SIGN_SECRET}
```

**原生签名（请求体）**：`secret` 非空时，OpsPilot 按飞书自定义机器人协议在请求体顶层写
`timestamp`（发送时刻 epoch 秒字符串）与
`sign = base64(HMAC-SHA256(key = timestamp + "\n" + secret, msg = b""))`（标准 Base64）。
`secret` 为空时请求体不含 `timestamp`/`sign`。Java 出口与 `scripts/notify.py` 同协议，
由两侧测试的同一固定 golden vector 互锁（[ADR-0059](../adr/0059-alert-incident-feishu-delivery.md)）。
`secret` 非空时仍会发 OpsPilot 自己的 `X-OpsPilot-Timestamp` / `X-OpsPilot-Signature: sha256=<hex>`
（按**最终 rawBody** 计算，含飞书 `timestamp`/`sign`），`Idempotency-Key` 不变。

**默认消息形态：interactive 卡片**：

```json
{
  "msg_type": "interactive",
  "card": { "...": "飞书卡片 JSON：摘要 + 深链按钮" },
  "timestamp": "1700000000",
  "sign": "<base64>"
}
```

卡片摘要只用 outbox 行已有字段，文案与面板口径一致：

- 优先级（空显示「未定」）、指纹（事故单号 `incidentId`）、标题；
- 时间（创建时间，ISO-8601 UTC；有 `dueAt` 时另列时限）；
- 计数（投递记录 id）、负责人（空显示「未指派」）、事件类型（新建/指派/SLA 临期/SLA 超时/重新打开）；
- 一个「查看事故单」深链按钮：`<safeUrl(ui-base-url)>/?inc=<URL 编码的 incidentId>`
  （基址先去 userinfo/query/fragment，只允许 http/https，与面板 `inc` 深链口径一致）。

卡片不含 query 原文、诊断正文、评论正文、引用片段、secret 或 `sign`。
`ui-base-url` 为空/非法或卡片构造失败时，回落为**带签名**的 `text` 信封
（`{"msg_type":"text","content":{"text":"..."},"timestamp":...,"sign":...}`；`secret` 为空时不含签名键），
照常发送/重试；回落原因脱敏后写入 `last_error = feishu card fallback: <原因>`，text 送达后该说明仍保留，
让降级可见而不静默丢告警。

**业务码回执（不假绿）**：`format=feishu` 的 2xx 响应读取有界响应体（最多 64 KiB，超出截断），判定：

| 2xx 响应体 | 判定 | `last_error` |
| --- | --- | --- |
| 空 body（0 字节） | `sent` | — |
| JSON 对象，`code`/`StatusCode` 为 `0` 或缺省 | `sent` | — |
| JSON 对象，业务码非 0 | 可重试失败（退避；达 `max-attempts` 转 `dead`） | `feishu code=<code> msg=<≤120 字符>` |
| 非空但非 JSON，或根不是 JSON 对象 | 可重试失败（同上） | `feishu non-JSON response status=<status> bytes=<n>` |

`code` 缺失/`null`/空白时回退取 `StatusCode`；`msg` 依次取 `msg`/`message`/`StatusMessage`，
先截 120 字符再过脱敏（整体 ≤500 字符）。业务码失败时 `last_status` 记该 2xx 状态码；
不标 `sent`、不计 `ok` 指标。所有非 0 业务码统一按可重试失败处理，不猜飞书错误码分类表。

**业务码排查表**（只列协议已证实案例，未证实的码以飞书文档/响应 `msg` 为准）：

| `lastStatus` / `last_error` | 含义 | 处理 |
| --- | --- | --- |
| `200` / `feishu code=19021 msg=sign match fail` | 飞书签名校验失败（协议/实测已知例：secret 不匹配、缺 `timestamp`/`sign` 或时间戳偏差过大） | 核对频道 `secret` 与机器人「签名校验」密钥一致、服务器时钟准确；修好后管理端点手动 retry |
| `200` / `feishu code=<其它非 0> msg=...` | 飞书业务拒绝（具体码义以飞书文档/响应 `msg` 为准，OpsPilot 不内置猜测表） | 按 `msg` 与飞书文档处理；修好后手动 retry |
| `200` / `feishu non-JSON response status=200 bytes=<n>` | 2xx 但响应体不是 JSON 对象（如代理/网关错误页） | 检查 webhook 路径与中间代理；修好后手动 retry |
| `200` / `feishu card fallback: ...`（`status=sent`） | 卡片构造失败已回落 text 并送达 | 修 `ui-base-url` 等配置后新事件恢复卡片；这是可见降级，不是失败 |

## 2. 载荷与安全

`generic` 载荷：

```json
{
  "text": "[OpsPilot] 事故通知 · 新建\n事故：INC-1127-0042 支付网关 502\n优先级：P1\n负责人：t1-alice\n时限：...\n链接：https://ops.example.com/?inc=INC-1127-0042",
  "incidentId": "INC-1127-0042",
  "kind": "created",
  "priority": "P1",
  "recipient": "t1-alice",
  "url": "https://ops.example.com/?inc=INC-1127-0042",
  "deliveryId": 42
}
```

**不会出现**：query 原文、诊断正文、评论正文、引用片段、secret。
（飞书 interactive 卡片与 text 回落同样遵守：摘要只取 outbox 行字段，深链走 `safeUrl` 口径。）

请求头：

- `Idempotency-Key: <event_key>:<channel_id>`（接收端应按它去重）
- `X-OpsPilot-Timestamp: <epoch seconds>`（仅配了 secret）
- `X-OpsPilot-Signature: sha256=<hex>`（仅配了 secret）

验签（Python 示例）：

```python
import hashlib, hmac

def verify(secret: bytes, timestamp: str, raw_body: bytes, header: str) -> bool:
    expected = "sha256=" + hmac.new(
        secret, timestamp.encode() + b"." + raw_body, hashlib.sha256
    ).hexdigest()
    return hmac.compare_digest(expected, header)
```

时间戳建议允许 ±5min 偏差；超出即拒绝，防重放。

### 网络限制

- 非 loopback 必须 `https`；`http` 只允许 `localhost` / `127.0.0.0/8` / `::1`。
- 启动期拒绝 URL userinfo 与 fragment。
- 运行期禁止跟随重定向（3xx 视为失败进死信）。
- 可选 `allowed-hosts: alerts.example.com,feishu.example.com`；不命中启动失败，
  运行期再校验一次。

## 3. 投递语义

- 一个业务事件对同一频道只入一行；`created` 用 `c:<incidentId>`，
  站内通知用 `n:<dedupeKey>`（SLA/reopened 多收件人天然合并）。
- 单线程轮询，按 `outbox_id` 顺序；每频道默认 5 条/秒。
- 2xx → `sent`（`format=feishu` 另判响应体：空 body 或业务码 `0`/缺省才算成功；非 0 业务码、
  非空非 JSON/非对象按可重试失败处理，见 §1 飞书业务码回执）；429 → `Retry-After`；
  5xx/408/超时 → 指数退避；其他 4xx/非法 URL/频道不存在 → `dead`；最多 8 次。
- `sent`/`dead` 保留 90 天；`pending` 永不清理。进程重启后 pending 自动续投。

## 4. 排查死信

只读查询（平台管理员，`role=platform` 且 `auth_level>=3`）：

```bash
curl -s -H "Authorization: Bearer $TOKEN" \
  "http://127.0.0.1:8081/api/v1/admin/notifications/deliveries?tenant=tenant-1&status=dead&limit=50"
```

响应每行：

```json
{"id":42,"tenant":"tenant-1","incidentId":"INC-1127-0042","kind":"created",
 "priority":"P1","channel":"oncall","status":"dead","attempts":8,
 "lastStatus":404,"lastError":"HTTP 404","nextAttemptAt":"...","sentAt":null,
 "createdAt":"..."}
```

不含 URL/secret/载荷。`lastError` 已脱敏并截断 500。

手动重试（只允许 `dead`/`pending`；`sent` 返回 409；跨租户/不存在 404）：

```bash
curl -s -X POST -H "Authorization: Bearer $TOKEN" \
  "http://127.0.0.1:8081/api/v1/admin/notifications/deliveries/42/retry?tenant=tenant-1"
```

重试会把行重置为 `pending`、`attempts=0`、`next_attempt_at=now`，并写 admin 审计。

### 常见原因

| `lastStatus` / `lastError` | 含义 | 处理 |
| --- | --- | --- |
| `404` / `HTTP 404` | webhook 路径错或机器人被删 | 修 URL 后重试 |
| `401/403` | 机器人 token 失效 | 换 URL/secret 后重试 |
| `429; retry after Ns` | 上游限速 | 等自动重试；持续则降频或加频道 |
| `feishu code=<非 0> msg=...` | 飞书 2xx 业务码拒绝（如 `19021` 签名失败） | 按 §1 飞书业务码排查表处理；修好后手动 retry |
| `feishu non-JSON response status=...` | 飞书 2xx 但响应体不是 JSON 对象 | 检查 webhook/代理返回；修好后手动 retry |
| `feishu card fallback: ...` | 卡片构造失败已回落带签名 text（送达后仍保留在 `lastError`） | 修 `ui-base-url` 等配置；不影响告警送达 |
| `channel not configured or disabled` | 频道被删/禁用 | 恢复配置后重试，或让死信保留 |
| `host not allowed` | URL host 不在 allowlist | 改 URL 或 allowlist 后重试 |
| `HttpTimeoutException` | 上游慢/不可达 | 检查网络；确认 `request-timeout-ms` |

### 指标

```promql
sum by (channel,result) (rate(aiops_incident_push_total[5m]))
aiops_incident_push_pending
histogram_quantile(0.95, rate(aiops_incident_push_latency_seconds_bucket[5m]))
time() - aiops_incident_push_last_success_timestamp
```

`aiops.incident.notify.webhook{result}` 仍保留给 `default` 通道（旧面板兼容），
但不再产生 `dropped`。
