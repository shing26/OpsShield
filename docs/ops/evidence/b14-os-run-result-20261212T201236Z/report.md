# 事故复盘报告：B14 证据单-2f286986ff

> 本报告由事故快照确定性渲染，未调用 LLM、未访问网络。
> 生成时间：2026-12-12T20:12:51Z

## 1. 元数据

| 字段 | 值 |
| --- | --- |
| 事故 ID | INC-1213-2392 |
| 标题 | B14 证据单-2f286986ff |
| 服务 | payment-service |
| 错误码 | 50012_DB_TIMEOUT |
| 环境 | — |
| 优先级 | — |
| 负责人 | e2e-owner |
| 来源 | manual |
| 告警 ID | — |
| 创建时间 | 2026-12-12T20:12:50Z |
| 结单时间 | 2026-12-12T20:12:51Z |
| 结单人 | e2e-owner |
| 诊断门控 | none |

## 2. 症状

50012_DB_TIMEOUT 怎么排查

## 3. 诊断结论

【来源：有界运行结果（非聊天诊断）】
## 问题定位
订单创建超时排查手册（50012_DB_TIMEOUT） > 排查步骤 > 第一步：确认是数据库慢还是连接池满（来源 [参考1]）

### 排查 · 订单创建超时排查手册（50012_DB_TIMEOUT） > 排查步骤 > 第一步：确认是数据库慢还是连接池满（来源 [参考1]）
```sql
-- 查看当前活跃连接与等待
SELECT * FROM information_schema.processlist
（此处原文较长，不便逐字展示，请查看引用来源文档）= 'Sleep' ORDER BY time DESC LIMIT 20;
```

（此处原文较长，不便逐字展示，请查看引用来源文档）
（此处原文较长，不便逐字展示，请查看引用来源文档）

### 根因 · Session 服务 Redis 连接拒绝复盘（50022_REDIS_CONN_REFUSED） > 根因分析（来源 [参考2]）
（此处原文较长，不便逐字展示，请查看引用来源文档）
```
com.ordercenter.user.SessionService.createSession(SessionService.java:58)
（此处原文较长，不便逐字展示，请查看引用来源文档）（此处原文较长，不便逐字展示，请查看引用来源文档）```

生产 Redis 集群拓扑（敏感，auth_level=3）：

```yaml
（此处原文较长，不便逐字展示，请查看引用来源文档）cluster:
  nodes:
    - redis-session-0.prod.internal:6379
（此处原文较长，不便逐字展示，请查看引用来源文档）
### 参考 · Order Center API > payment-service > POST /api/v1/payments/notify（来源 [参考3]）
API Endpoint: POST /api/v1/payments/notify
所属服务: payment-service
摘要: 支付结果异步回调
（此处原文较长，不便逐字展示，请查看引用来源文档）
响应 200: 回调处理成功
（此处原文较长，不便逐字展示，请查看引用来源文档）

## 4. 证据（3 条）

1. · order-service · 时效：未标注 · 订单创建超时排查手册（50012_DB_TIMEOUT） > 排查步骤 > 第一步：确认是数据库慢还是连接池满
2. · user-service · 时效：未标注 · Session 服务 Redis 连接拒绝复盘（50022_REDIS_CONN_REFUSED） > 根因分析
3. · payment-service · 时效：未标注 · Order Center API > payment-service > POST /api/v1/payments/notify

## 5. 只读命令（1 条，网关不执行）

**#1** 第一步：确认是数据库慢还是连接池满

```text
SELECT * FROM information_schema.processlist WHERE command != 'Sleep' ORDER BY time DESC LIMIT 20;
```

## 6. 处置时间线（最近 20 条）

- 2026-12-12T20:12:50.674723800Z `created` 事故单创建 · 来源 manual

## 7. 结单结论

扩容连接池并回滚配置后恢复

## 8. 边界声明

- 报告由事故快照生成，未调用 LLM；同一快照与固定时钟产出字节相同的 Markdown。
- 案例库与主知识库（ES / Qdrant / corpus）隔离；本报告不会自动进入 RAG 语料。
- 命令只读，网关未执行任何命令；需要写操作时由值班人核对后自行执行。
