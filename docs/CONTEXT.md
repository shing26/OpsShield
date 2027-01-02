# OpsPilot — AIOps 智能排障与契约检索网关

面向微服务与云原生环境的混合检索（Hybrid RAG）与智能故障自查系统：SRE 粘贴报错堆栈或口语化描述，系统经「指纹去重 → 双路召回 → RRF 融合 → 精排裁剪 → LLM 流式生成」输出可溯源的排障步骤。

## Language

### 检索域

**排障请求（Query）**:
一次用户/告警发起的排障输入，可以是口语化描述或错误堆栈。_对外_: 无对外别名。_Avoid_: 问题、提问

**语义块（Chunk）**:
切分产物的原子单位——一个 OpenAPI Endpoint 或一段标题感知的 Markdown 小节，自包含且携带元数据。_对外_: 无对外别名。_Avoid_: 片段、分块、文档

**文档版本（Doc Digest）**:
文档正文的内容摘要（`sha256` 前 12 位小写 hex，`metadata.doc_digest`），由 chunker 现算、同一 `doc_id` 的全部 chunk 共享。它回答"这条引用依据的是哪一版正文"，不是人工维护的版本号——改一个字符摘要必变，只改 front matter（如审查日期）摘要不变。旧语料/旧索引缺该字段为 `null`，引用显示"版本未知"，不编造版本。_对外_: 无对外别名。_Avoid_: 版本号（暗示可手填）、文档修订（暗示有完整版本历史，本切片没有）

**文档生命周期（Document Lifecycle）**:
每篇文档的可选 front matter 状态：`doc_status: active | archived`（缺省 `active`）与人类可读发布标签 `doc_version: 1..9999`（缺省 `1`）。摘要回答"正文变没变"，版本标签回答"这是第几版"；正文变了而版本没增是构建期错误。状态只通过重建 + reingest 生效，没有运行期写路径。_对外_: 无对外别名。_Avoid_: 删除标记（归档不删数据）、草稿状态（本切片只有 active/archived）

**归档（Archived）**:
`doc_status=archived` 的文档仍保留在 `chunks.jsonl` 与索引中供旧答案/审计复核，但在 memory / ES / Qdrant 三条检索腿、覆盖范围与 SOP 兜底中**硬排除**；判据只有 `DocumentLifecycle.isRetrievable` 一份。缺字段（旧索引）按 `active` 处理，不按归档。_对外_: 无对外别名。_Avoid_: 下线（易读成删除）、禁用（暗示可运行期开关）

**审查日期基线（Review-Date Baseline）**:
回填到 front matter `reviewed_at` 的时效基线值，按「已有值 > `date` > 最后一次内容提交日期」三级取值（[ADR-0053](adr/0053-kb-review-backfill.md)）。它是**基线**不是人工复审签字：postmortem 的事故日、runbook 的发布日、git 的最后修改日都只说明「这份内容在这一天定稿」，不证明有人复核过；OpenAPI endpoint 没有 front matter，保持 `unknown`，不编日期、不按 mtime 填值。_对外_: 无对外别名。_Avoid_: 审查签字、复核记录（都会读成人工确认）、有效期（会读成证书式硬过期）

**双路召回（Hybrid Retrieval）**:
ES 倒排（精确符号）与 Qdrant 向量（语义泛化）并行检索后融合的模式。_对外_: 无对外别名。_Avoid_: 混合搜索

**RRF**:
Reciprocal Rank Fusion，倒数排名融合（k=60），将双路排名无量纲合并。_对外_: 无对外别名。_Avoid_: 加权融合

**时效降权（Staleness Rank Decay）**:
检索排序的可配置乘子（[ADR-0054](adr/0054-kb-staleness-ranking.md)）：`fresh=1.0`、
`unknown=opspilot.citation.unknown-rank-factor`（默认 `0.97`）、
`stale=opspilot.citation.stale-rank-factor`（默认 `0.90`）。因子只乘在基础排序分
（rerank 或 RRF）产生之后、Top-K 截断之前，且每条结果恰好一次；`stale / unknown`
仍可被引用与回答，不是硬过滤。排序与「引用时效」共用 `CitationFreshness.classify`
与同一个 `stale-after-days`，日期来源为 UTC。两个因子都设 `1.0` 即运行期 kill switch，
排序回到 K1 行为。_对外_: 无对外别名。_Avoid_: 过期过滤（会误读成硬删）、
新鲜度加权（暗示按任意权重混排）

**精排（Rerank）**:
对 RRF Top-20 调用云端 Reranker 二次过滤，裁剪至 Top-3 上下文；OS-RERANK-1 开启后改用
BGE 融合重排（50 候选）。_对外_: 无对外别名。_Avoid_: 重排序

**融合重排（Rerank Fusion）**:
OS-RERANK-1 的可选二阶段：对 RRF 前 50 候选调用 BGE reranker，按
`alpha * minmax(BGE) + (1-alpha) * minmax(RRF)` 排序（默认 `alpha=0.7`），再由既有
时效降权与 Top-K 裁剪收口；默认关闭（`BGE_RERANK_ENABLED=false`），关闭时沿用既有精排。
精确错误码快路径不重排；BGE 不可用时回退既有精排，再失败回退 RRF。_对外_: 无对外别名。
_Avoid_: 纯重排（那是 `alpha=1` 的特例，实验显示伤 MRR）

**快路径（Fast Path）**:
查询含错误码且 ES keyword 精确命中 Top-1 时跳过既有 Rerank 与 BGE 融合重排的捷径。_对外_: 无对外别名。

**强标识符（Strong Identifier）**:
错误码或全限定名（FQCN）——形状判据非查表判据。词法单一事实源=EsSearchService 的 ERROR_CODE/FQCN 两个形状常量；但两个消费方的**组合判据不同**：快路径只认错误码（+keyword 精确命中 Top-1），FQCN 不参与其判定；防断言语态门认错误码∨FQCN（`hasStrongIdentifier`），query 含强标识符才允许结论式锚定具体事故，否则假设语态作答。_对外_: 无对外别名。_Avoid_: 关键词、特征码（词表会随语料漂移）

**回指澄清（Clarification）**:
识别“依赖上文”的提问（如 `刚才那个怎么办`）并在**检索前**要求补信息的行为——**不是拒答**：拒答是“这次问的东西知识库里没有”，澄清是“这次问的东西不完整”。触发是三重合取——短（≤8 字）∧ 以回指短语开头 ∧ 其后只剩提问尾巴（呢/吧/怎么办…）——另有独立前提：无强标识符（错误码 ∨ FQCN，复用既有单一事实源）；裸的“这/那/它”刻意不在词表内（太常见，误拦会堵住正常提问）。落审计 `mode="clarify"` + `refused=true`，零 LLM、无 refs、不落 `stage_ms`（检索根本没发生）。位置在**缓存之前**（判的是输入形态，与缓存状态无关），仅 L2 期让位给 SOP 直出。**存在的理由**：本系统单轮无会话，把回指句当独立 query 硬检索会命中无关内容并答得自信——对“可信”的伤害大于多问一句。_对外_: 无对外别名。_Avoid_: 追问、多轮（本系统不保留会话，见 ADR-0007/ADR-0013）

**覆盖范围（Coverage）**:
按**调用者身份过滤**后的语料边界声明——覆盖的服务数 / 错误码数 / 语义块数 + 最近重建时间，**提问前可见**（`GET /api/v1/copilot/coverage`），且**从语料现算**、不许手写。存在的理由：知识库覆盖不到的问题上，"答不出来"必须能被读成**边界**而不是**故障**；而清单本身就是越权面——给外部租户列出内部租户的服务名，等于把语料边界泄出去。_对外_: 无对外别名。_Avoid_: 知识库清单（易读成静态文档）、支持列表

### 事故域

**事故（Incident）**:
一条被登记的排障对象：标题、排障输入、服务/错误码/环境/告警 ID、优先级、状态、负责人，以及最近一次诊断快照与处置时间线。事故由用户显式新建或"发起诊断"时创建，**不再只存在于浏览器**——`GET/POST/PATCH /api/v1/copilot/incidents` 按租户隔离持久化。_对外_: 事故单。_Avoid_: 工单（本系统不对接工单系统）、会话（单轮无状态，见 ADR-0007）

**事故快照（Diagnosis Snapshot）**:
事故上保存的最近一次诊断结果（答案、引用、只读命令、gate 状态、耗时）。它是**快照**不是实时视图：重新诊断会覆盖它，输入改动后旧快照仍在，界面必须标"结论对应旧输入"。_对外_: 无对外别名。_Avoid_: 会话历史

**负责人（Owner）**:
当前对事故负责的**同租户启用用户**。创建人默认成为负责人；分配只接受同租户用户（`GET /api/v1/copilot/incidents/assignees`），跨租户或已禁用一律 400。负责人可以结单/重开/再分配，其他同租户成员只能协作补诊断与时间线。_对外_: 无对外别名。_Avoid_: 处理人（易读成外部工单系统字段）

**责任移交（Transfer）**:
一次带 `from → to` 与理由的责任变更，是**事实**而非字段快照：服务端在同一事务内改写 `incidents.owner` 并追加一行 `incident_assignments`（append-only），查得出"谁在何时把单子交给谁、为什么"。`PATCH owner` 只是兼容入口，内部走同一条移交路径（理由为空记 `—`）。客户端时间线是整段覆盖写的快照，**不能**当责任凭证。_对外_: 转交。_Avoid_: 改负责人（只描述字段被覆盖，不说明这是一次可追溯的责任变更）、分配（那是首次指派的既有动作词）

**响应窗口（SLA）**:
按优先级派生的响应时限：`P1=30m / P2=2h / P3=8h`，空优先级不设时限；阈值只来自 `opspilot.incident.sla.*` 配置，代码与前端都不写死。`due_at` 在创建与改优先级时重算；状态机 `ok → due_soon → breached` 只前进，且每次跃迁落一条 `ev=incident action=sla` 审计。_对外_: 时限。_Avoid_: 超时时间（"超时"只是 breached 那一档，不能指代整个窗口）、截止日期（它不是日期，是响应窗口的终点）

**评论（Comment）**:
挂在事故单上的**追加式**协作记录（`incident_comments`，ADR-0034）。服务端每次请求只 INSERT 一行，不读改写既有行；没有编辑/删除，也不由客户端整段覆盖。它与 `timeline_json` 的根本区别：时间线是**状态快照**（后写赢），评论是**对话事实**（并发 10 条 10 条都在）。正文 trim 后 1..2000 字，单事故上限 200 条；评论不改变事故状态/负责人/优先级，不写 timeline，也不进入检索 / LLM / 指纹 / 缓存键。_对外_: 无对外别名。_Avoid_: 时间线记录（会把对话事实与状态快照混为一谈）、工单回复（本系统不对接工单系统）

**提及（Mention）**:
评论正文里的 `@用户名`，由**服务端**解析成 `mentions` 数组（ADR-0034）。客户端传来的数组只作输入提示，不作授权依据；被点名者必须是本租户启用用户，否则 400 并点名具体用户名——不静默丢弃。同一评论去重，最多 10 人；允许用户名含 `-`，email 形态不误判。_对外_: 无对外别名。_Avoid_: 通知（本切片只做站内标记，没有推送通道）

**未读水位（Seen Watermark）**:
左栏未读角标的判据：每张事故单的 `lastCommentId`（服务端 `MAX(comment_id)`）与浏览器 `sessionStorage` 里 `opspilot.comments.seen` 的已读值比较。水位只活在本标签页会话内，**不落 localStorage、不建服务端已读表、不做推送**；登录后的自动选中不算已读，用户显式打开事故单才清除角标。_对外_: 无对外别名。_Avoid_: 已读回执（那会暗示跨设备一致）、消息数（角标表示"有更新"，不是精确未读数）

**站内通知（Incident Notification）**:
按收件人持久化的事故事件记录（`incident_notifications`，ADR-0037）：指派/转交、SLA 临期/超时、重开各生成一行，只带事故 ID、标题、优先级、时限与事件类型，不复制 query、诊断正文、评论正文或引用片段。通知与事故变更同一事务写入，唯一键 `(tenant, recipient, dedupe_key)` 去重；查询、已读与全部已读都只用 JWT 里的 tenant/sub。_对外_: 无对外别名。_Avoid_: 消息（会读成聊天正文）、推送（那只指可选外发）

**通知外发（Notification Webhook）**:
可选的 IM 频道投递（ADR-0045 / ADR-0059）：默认关闭；旧 `webhook-url` 映射为 `default` 单通道，新配置走 `channels.<id>`。业务事务只写 outbox，单线程调度器负责 HTTP；2xx 成功、429 读 `Retry-After`、5xx/超时指数退避、其他 4xx 进死信，最多 8 次。载荷不含 query/诊断/评论正文/secret。`format=feishu` 按飞书原生协议在请求体写 `timestamp`/`sign`（与 `scripts/notify.py` 同一固定向量互锁），默认发 interactive 卡片（只用 outbox 行字段与 `safeUrl` 深链；构造失败回落带签名 text 并在 `last_error` 留原因），2xx 还须业务码为 0/缺省或空 body 才算 `sent`——非 0 业务码一律可重试失败，不假绿。_对外_: 无对外别名。_Avoid_: 个人私聊（本切片不解用户 IM 身份）、告警投递（那是 Alertmanager 告警链路）

**外发投递（Outbox Delivery）**:
`incident_push_outbox` 里的一条持久化待发事实（ADR-0045）。站内通知行或建单事故行与它**同一事务**写入；唯一键 `(tenant, event_key, channel_id)` 让同一业务事件对同一频道只入一行（`created` 为 `c:<incidentId>`，通知为 `n:<dedupeKey>`）。`pending` 永不清理，`sent`/`dead` 90 天留存；进程重启后 pending 继续投递。运营可用管理端点查 `dead` 并手动重试。_对外_: 无对外别名。_Avoid_: 消息队列（本项目不引入 MQ/Redis）、重试任务（outbox 是事实，不是临时任务）

**静默期（Quiet Hours）**:
只约束通知外发的时间窗，默认 `22:00–08:00`（`Asia/Shanghai`，可配）。窗内非 P1 只落站内、不外发，并记 `suppressed=quiet_hours`；P1 不受限。站内记录永不被静默期丢弃。_对外_: 无对外别名。_Avoid_: 免打扰（易读成站内也不记录）、告警抑制（那是风暴线）

**通知已读（Notification Read）**:
服务端 `read_at` 时间戳，只由收件人本人写；重复标记幂等且不覆盖首次时间，非本人/跨租户按 404 不泄漏存在性。它与评论的会话内未读水位是两套东西：通知已读跨设备持久，评论水位仍只在 `sessionStorage`（ADR-0034）。_对外_: 无对外别名。_Avoid_: 评论已读（那会改 ADR-0034 的水位语义）

**创建幂等键（clientId）**:
前端为每次"新建事故"生成的 UUID；服务端以 `(tenant, client_id)` 唯一索引去重。网络重试/双击不会造出两张单，重放返回同一条记录（200 而非 201）。_对外_: 无对外别名。_Avoid_: 请求 ID（那是日志关联键，不是业务幂等键）

**运行结果（Run Result）**:
有界排障运行在 `finish` 时落进 `agent_runs.result_json` 的结构化结论，五个固定键 `answer / refs / actions / trace / finished_at`（V16，ADR-0056）。它是**可核对快照**不是聊天正文：`result=null` 表示「无结论」，与 `answer=""` 严格区分；`status=done` 必须 answer 非空且 refs 非空，否则 400。落账前服务端脱敏（JWT / 口令 / Authorization / `.env` 值 / 完整 PII），UTF-8 上限 64KB（超限 413 不截断），保留期随终态行 90 天。读取按 tenant 过滤，`result` 字段只对触发人/createdBy/owner/platform 可见。_对外_: 无对外别名。_Avoid_: 聊天记录（那是 `diagnosis_json` 的另一来源）、运行日志（日志不含正文）

**诊断快照来源（Diagnosis Source）**:
复盘报告与案例准入所读诊断快照的 provenance（ADR-0056 Q2）：聊天流写入的 `incidents.diagnosis_json` **优先**（报告默认呈现用户当场所见）；仅当它缺失/为空且存在 `done+diagnosed` 运行结果时，才以运行结果构造等价快照并在正文首行标注「来源：有界运行结果（非聊天诊断）」。两条来源共用同一套门槛（闭单 / 非拒答 / answer 非空 / refs 非空），不为运行结果开例外。_对外_: 无对外别名。_Avoid_: 数据源切换（会读成运行时自动改源）、回填（会读成改写历史快照）

### 风暴防线域

**指纹（Fingerprint）**:
`SHA256(service + "|" + env + "|" + normalized_error_msg)` **取摘要前 128 位**（32 位十六进制）——归一化剥离时间戳/数字/ID 后的错误签名。分隔符与长度都写明，是因为指纹同时是 L1 缓存键的组分、SSE meta 的回传值、以及反馈端点归档"问题"的键：只写 `SHA256(...)` 会让人以为是 64 位（2026-09-27 实测对照时确实这样误解过一次）。截断到 128 位的碰撞界约 2^64，对告警去重足够。**注**：该截断在仓内**只有实现、没有决策记录**（无 ADR/注释，见台账 2026-09-27 节）。**2026-10-17 拆分**：本式只对**未带 `alertId` 的请求**成立（查询指纹）；带 `alertId` 时走**告警身份**（见下条）——外部规则模板会把 `$value` 渲染进注解，文本归一化护不住（台账 2026-10-17 §3.1）。_对外_: 去重键。_Avoid_: 签名、哈希键

**告警身份（Alert Identity）**:
`SHA256("alert-id|" + alertId)` **取摘要前 128 位**（32 位十六进制），**不透明**、不做文本归一化。`alertId` 由 `alert_bridge.py` 从 `alertname/job/error_code/status` 四元组定长派生（`firing` 与 `resolved` 是两个身份），**与 message 文本无关**——规则模板里的 `$value` 数值抖动因此不再改变身份。服务端不解析其含义，只当缓存/收敛键。字段缺省（人工提问、既有自举告警源不传）时回退查询指纹，行为逐字不变。告警身份同时进 L1 键、SingleFlight 组键、SSE `meta`、审计列与反馈归档键。**边界（如实登记）**：这是**约定隔离，不是密码学隔离**——`service/env` 是自由文本，理论上仍可构造出撞车的输入；真正的权限隔离是与本指纹同列的 `tenant×authLevel`。_对外_: 无对外别名。_Avoid_: 会话 id（本系统单轮，见 ADR-0007/ADR-0013）

**告警事故（Alert Incident）**:
一次由**上游定义**、可在审计面整段读出的故障单元。本系统里它恒等于 Alertmanager 一个告警分组的**一次生命周期**（同 `group_by`、同起点）——"哪几条告警属于同一次事故"的判定权归上游，本系统不重新发明（同一立场见谱系表 ②「异常判定权恒归上游」）。一次事故含 N 条告警，N 条**各自仍有独立的排障回答**：**关联，不是归并**（不把 N 条压成一条 query，也不把 N 个答案并成一个）。_对外_: 无对外别名。_Avoid_: 调用链（那是某一调用方自己的一段连续调用，是另一个东西）、告警分组（那是 Alertmanager 的外部概念，本词指这次事故本身）

**告警分组身份（Alert Group Identity）**:
上面那次事故的**不透明关联键**：`am-` + `SHA256(groupKey + "|" + 组内最早 startsAt)` 取摘要前 128 位（32 位十六进制）。拼 `startsAt` 的原因：`groupKey` 是**路由桶 id 而非事故 id**——它不含时间维，同一条规则下周再 fire 会落回同一个桶。它随 `X-Trace-Id` 请求头发给网关、落在审计行 `trace_id` 列，因此"一次事故里的 N 条告警"可用 `grep '"trace_id":"am-…"'` 整段取出。**只做关联，不进任何键**（与告警身份的分工：那条回答"这一条告警是什么"，进 L1 缓存与单飞组键；这条回答"这几条告警属于哪一次事故"，不改检索、不改缓存）。_对外_: 无对外别名。_Avoid_: 事故 id（中文侧统一用"告警分组身份"）、trace_id（那是传输层的列名，不是这个概念的命名）

**投递策略（Delivery Policy）**:
Bridge 或 Producer 为一次告警投递选择的来源规则，规定哪些发送前闸门按什么顺序适用、配额取自实时读取还是周期快照，以及是否启用来源冷却。_对外_: 无对外别名。_Avoid_: 告警规则（它产生候选，不决定投递）、重试策略（系统没有自动重试）

**投递尝试（Alert Delivery Attempt）**:
一份已翻译、可发送的告警请求连同来源上下文进入共用投递 seam 的单位；一次尝试至多发出一次 HTTP 请求，并以一个投递结果结束。Alertmanager 翻译与 Producer 异常判定发生在尝试之前。_对外_: 无对外别名。_Avoid_: 告警请求（易与 ChatRequest 混淆）、webhook（只是 Bridge 的输入形态）

**投递结果（Alert Delivery Outcome）**:
一次投递尝试的封闭结局：跳过（Skipped）、送达（Delivered）、被拒（Rejected）、传输失败（TransportFailed）。Skipped 表示请求未发出；Delivered / Rejected 表示已收到 HTTP 响应；TransportFailed 表示没有拿到响应，401 的自愈动作不改变其 Rejected 分类。_对外_: 无对外别名。_Avoid_: 发送成功 / 失败（会把"是否发出"与"服务端是否接受"压成一件事）、emit / sent_ok（它们是台账字段，不是领域结局）

**告警台账（Alert Ledger）**:
Bridge 与 Producer 追加写出的 JSONL 证据流，记录闸门判定、登录失败、投递结果与来源特有上下文；它不是应用日志，也不以成功发送为前提。_对外_: 无对外别名。_Avoid_: 审计日志（那是 Chat 请求的权限留痕，不是告警来源的处置证据）、事件日志（过泛）

**滑动窗口（Sliding Window）**:
按 `来源×指纹` 维护的 Redis ZSET 聚合计数窗口（manual 30s / alert 60s），仅服务 dedup 计数与"风暴收敛"叙事；穿透闸门的唯一归属是单飞，窗口不做排除。_对外_: 无对外别名。_Avoid_: 防抖（口语可用，代码中统一 Sliding Window）、"窗口内仅首条穿透"（旧口径与实现不符，2026-09-13 grill 裁定废止）

**单飞（Single-Flight）**:
同指纹并发请求挂起等待首条结果并复用的进程内合并机制，key 掺 authLevel 防跨权限复用。_对外_: 并发合并。_Avoid_: 请求合并

**来源（Source）**:
排障请求的发起方标记：`alert`（告警系统转发）或 `manual`（SRE 手动粘贴），影响去重窗口配置。_对外_: 无对外别名。

**统计基线预警（Statistical Baseline Alert）**:
把"这一阵子的读数相对它自己的历史是否异常"变成一条告警的**消费侧**能力：只读 Prometheus 里**既有**的时序（`/api/v1/query_range`），不自建采集、不建指标库、不做拓扑；基线取历史窗口内样本的**中位数** `med` 与**绝对中位差** `MAD = median(|x−med|)`，偏离度用 modified z-score `z = 0.6745·(x−med)/MAD`；判定要**同时**满足 `|z| ≥ z_threshold` 与 `|x−med| ≥ min_abs_delta`（双阈值：只有"统计上显著且业务上够大"才算异常）。例外必须显式：`MAD = 0`（序列恒定/近恒定，z 无定义）走"仅绝对差"分支并在台账标 `degenerate_mad_zero`；样本不足记 `insufficient_samples`；Prometheus 不可达记 `prometheus_unreachable` 且**不伪造读数**。命中后以 `source=alert` 打进既有的 `/api/v1/copilot/chat/stream`，复用投递策略的冷却/每小时上限/配额保留线/dry-run 四道闸门。**它不预测、不做根因、不做自动处置**——"异常"是统计偏离，"原因"仍由检索与人生成。_对外_: 无对外别名（该能力不在对外文案中单列）。_Avoid_: 预测（那是趋势外推，本能力刻意不做）、异常检测算法（易被读成 ML 黑盒）、智能告警（含义漂移）

### 缓存域

**L1 精确缓存**:
`tenant + authLevel + 指纹` 为 Key 的 Redis 哈希缓存（指纹 = 告警身份或查询指纹，见风暴防线域），TTL 2h。**2026-10-17 起不再自己哈希 query 文本**：原式 `SHA-256(normalize(query))` 会让同一告警每次重发都成新键（台账 2026-10-17 §3.1）；身份归一化的职责收在 `FingerprintService` 一处。**随之取消旧键的 `toLowerCase` 折叠**——大小写不同即不同问题：原 L1 与 SingleFlight 用着两套归一化口径，现在统一到指纹一处。**已知边界（2026-10-03 登记，live QA F-4）**：门控拒答**也写 L1**（同键重发直接回放拒答，省一次检索）——代价是语料重灌补上新内容后，同键最长 2h 内仍回放旧拒答；运维 SOP：reingest 后用**改变措辞**的 query（不同指纹）验证新语料，别复用旧原句。触发线：若该 2h 窗口内发生"补了内容仍漏检"的漏检事故 → 缩短拒答类条目的 TTL。_对外_: 无对外别名。_Avoid_: 热缓存

**L2 语义缓存**:
Qdrant 专属 Collection，**仍按 query 文本语义**召回（余弦相似度 > 0.95 判定命中），跳过检索与 LLM 直接回放答案；payload 携带 `max_auth_level` 防权限泄漏。**2026-10-17 口径**：拆身份只作用于 L1 与 SingleFlight 的**精确键**，L2 不动——它的职责是"换了措辞的同一个问题"也能命中，改成身份反而丢掉这个能力。_对外_: 无对外别名。_Avoid_: 向量缓存

**回放（Replay）**:
等待者/缓存命中者收到完整答案一次性写入自身 SSE 流的行为，区别于实时流式。_对外_: 无对外别名。

### 降级域

**Level 0（正常）**: ES+Qdrant 双路 + Rerank + LLM 全链路；相关性门控生效。_对外_: 无对外别名。
**Level 1（高负载）**: 摘除向量路与 Rerank，纯 ES 关键词召回（检索侧等同 `es_only` 模式）。**代价有两项**：检索质量下降（语义 Hit@1 88.2%→70.6%），且**门控降级**——摘除 Rerank 后无相关性分数可依，门控从「相关性级」退为「零召回级」，即"不知道就不答"在降级期被弱化。取舍与重开触发线见 [ADR-0012](adr/0012-degradation-cost-semantics.md)。_对外_: 无对外别名。
**Level 2（熔断）**: 切断 LLM，直出 Redis 预热的静态 SOP 止损清单。
_对外_: 无对外别名。_Avoid_: 熔断级别、降级档位（统一 Level 0/1/2）

**静态 SOP**:
入库时按 `error_code/service` 预热进 Redis 的止损步骤清单，Level 2 兜底数据源。_对外_: 无对外别名。

**档位转移（Degrade Transition）**:
档位发生变化这一**事件**本身，落审计 `ev="degrade_transition"`，带 `from`/`to`/`cause`。为什么不能只靠审计行的 `degrade_level` 字段反推：字段答的是"**这次请求时**是几档"，切换时刻要靠请求密度间接推断，无请求的区间里切换会被整段漏掉。`cause` 是**有限词表**：`inflight`（在途超阈→L1）/ `llm_failure`（连续失败达阈→L2）/ `load_subsided`（负载回落→L0）/ `cooldown_expired`（冷却到期半开→L0）/ `manual` / `manual_clear`。**量具边界**：状态机是**拉模型**（无独立定时器），转移在计数器变化处（enter/exit/llmFailure/llmSuccess/manual*）与 `current()` 被调用时被观察到——负载回落因此不依赖后续请求即可落痕，但"既无请求又无人看 `/state`"的静默期内的切换会与下一次观察合并。_对外_: 无对外别名。_Avoid_: 降级日志（日志是过程，这是可复核的事件序列）

### SLO 域

**服务水平目标（SLO）**:
一个窗口内对某项可测行为的承诺线，本期有两条：可用性 `99.5% / 30d` 与「≥95% 的 TTFT ≤ 3.0s」。
它回答「承诺是多少」，不回答「现在是多少」（那是 SLI）。目标线与窗口是承诺的一部分，改它们
等于改产品承诺，必须另立契约；看板只跟随承诺，不反向定义承诺。_对外_: SLO。_Avoid_: 达标率
（那是 SLI 读数）、KPI（含义过泛）

**服务水平指标（SLI）**:
按明确分子/分母在窗口内现算的读数：可用性 `1 - failed / total`，延迟 `bucket{le="3.0"} / count`。
SLI 只描述「现在是多少」；它是否可判定由覆盖门禁与缺失语义决定，不由数值本身决定。_对外_: SLI。
_Avoid_: 监控指标（会把计数器与比率混为一谈）、健康分（暗示可以打分）

**错误预算（Error Budget）**:
`1 - target` 给出的可失败额度。`consumed = 1 - sli`、`remaining = budget - consumed`（可为负，
表示超支，不截断）、`remaining_ratio = remaining / budget`。它是**比例**不是时长，也不是
「还能宕机多少分钟」的换算。_对外_: 无对外别名。_Avoid_: 可用性余额（会读成百分比读数）

**燃烧率（Burn Rate）**:
`consumed / budget`，即按当前错误率消耗预算的倍数；30d 的 burn 就是累计消耗倍数，5m/1h/6h
用来看趋势。看板只展示数值，快烧/慢烧的判定权在 Prometheus 既有告警规则（`slo.yml`），
看板不重新判定。_对外_: 无对外别名。_Avoid_: 错误率（那是 consumed 本身，未按预算归一）

**覆盖门禁（Coverage Gate）**:
用 `up{job="opspilot"}` 在 **7d** 窗口的 `sum(sum_over_time(...)) / sum(count_over_time(...))`
判断「数据链路现在是否可靠」，门禁 `0.995`。它是**可判定性闸**不是 SLI：不通过时顶层
`partial`、两条 `slo_met=null`，但 30d SLI 与预算公式不变。与 SLO 的 30d 窗口不同源，不得
把 7d 覆盖写成 30d。_对外_: 无对外别名。_Avoid_: 数据质量分（它不是评分，是二值判定）

### 权限域

**auth_level**:
数据密级与用户凭证等级，整数 1/2/3（1=公开 SOP，2=内部复盘，3=含生产配置）。硬过滤规则：`chunk.auth_level <= user.auth_level`，在 ES 与 Qdrant 引擎层强制注入。_对外_: 无对外别名。_Avoid_: 角色（role 是另一维度，见下）

**role**:
用户职能（sre/dev/manager），仅用于审计与 Prompt 个性化，不参与数据过滤。_对外_: 无对外别名。

**租户（Tenant）**:
数据归属与隔离的第一维度，与 auth_level 同级在 ES/Qdrant/L2/SOP 四面引擎硬过滤（`metadata.tenant` term 等值 + range lte 双 must）。内部工具形态恒 `tenant-internal`；tenant claim 缺失/空白/超 64 在入口 401。_对外_: 无对外别名。_Avoid_: 工作区、命名空间（缓存前缀是另一回事）

**对照模式（Contrast Mode）**:
排障台里"同一个 query 用两个身份各问一次、两份结果并排钉住"的模式，用来肉眼核权限维度（tenant × auth_level）是否真的在引擎层生效。判据是**低密级侧的引用集里不出现高密级 chunk**——不是"两个答案措辞不同"：措辞随模型浮动，引用集才是权限维度的直接证据。**2026-10-19**：视觉层级从"与单栏并列的模式"降为统一工作台右上角的**高级入口**（ADR-0021），预设不再自动切换模式。_对外_: 权限隔离演练（不叫"沙箱"——它不是隔离环境，是同一页面的对照视图）。_Avoid_: 对比模式、权限对比（都易读成"比大小"，本词比的是同一问题的两种可见性）

**账号（Account）**:
H2 主库中的一行用户记录（sub + bcrypt 口令 + tenant + auth_level + disabled + token_ver），权限维度的唯一真相源；JWT 只是账号身份的短时载体（24h）。_对外_: 无对外别名。_Avoid_: 用户（user 指运行时 UserContext）

**吊销版本（token_ver / tver）**:
账号行上的整数游标，签进 JWT 的 `tver` claim；`JwtAuthFilter` 每请求比对 DB 值，不等即 401。disable/passwd/rotate 均 bump——改一行即全局失效该用户所有存量 token，无需黑名单。_对外_: 无对外别名。_Avoid_: JWT 黑名单（明确否决的方案）

**审计事件（Audit Event）**:
每 chat/search 请求落一行 JSON 到 `logs/audit.jsonl`（sub/tenant/level/query 截断/fp/cache_hit/mode/**degrade_level**/refused/max_level/took_ms + 请求关联键），回答"谁查过什么、答案触到哪个密级、**这次请求处在哪一档降级**"，是权限引擎层的可核查闭环。**`degrade_level` 是必需列而非冗余**：`mode` 有两个来源（L1 降级按档位传 `es_only` / 检索腿超时后 `effectiveMode` 也是 `es_only`），单看 `mode` 无法判定"这次是不是负载触发的降级"。_对外_: 无对外别名。_Avoid_: 应用日志（业务日志非合规留痕）

**请求关联键（request_id / trace_id）**:
审计行上的两个身份键，**并存且互不覆盖**。`request_id` = 服务端为每次 HTTP 请求自生的 8 位短 id（`RequestIdFilter` 注入 MDC，同时进 app.log 与审计行），语义是"这一行是哪个请求产生的"，**服务端权威**、调用方输入顶不掉。`trace_id` = **调用方提供**的关联键（请求头 `X-Trace-Id`，8–64 位 `[A-Za-z0-9_-]`，空白按未提供，非法即 400 + 留痕），语义是"这条调用链分几步问过、都问了什么"——凑不上它时，被测 agent 的多步调用在审计里串不成一条**调用链**（既有 `fingerprint` 是**内容派生**的"问题身份"，三步问不同错误码即散成三个，担不起调用链身份）。**该列有两个生产者**（2026-10-17 起）：agent 自述的调用链 id，以及告警桥派生的**告警分组身份**（`am-…`，即一次事故，见风暴防线域）——列语义是"调用方给的关联键"，故两者共用一列而非各开一列。排障时按问题选：查单次请求用 `request_id`，查跨步链路用 `trace_id`（调用链），查一次事故里的多条告警用同一个 `trace_id`（`am-…`）。_对外_: 无对外别名。_Avoid_: 会话 id（无状态单轮，见 ADR-0007/ADR-0013）、traceId 大小写混写（落盘统一 `trace_id`）

### 重建域

**blue/green 重建（Staging Reingest）**:
知识库更新的安全流程：写时间戳物理库 `<base>-<ts>` → 计数硬验收 → 单请求原子换 ES/Qdrant 别名 → 删旧库；任何失败保留旧别名指向。查询侧永远只认别名（`opspilot-chunks-read` / `opspilot-vectors-live`），零空窗。_Avoid_: 热更新、滚动重建（旧"先删后建"是被否决的反模式）

**回滚（Alias Rollback）**:
改别名指回上一版物理库（若未清理）即秒级回退，重建失败无需恢复数据。_对外_: 无对外别名。

### 评测域

**Golden Dataset**:
68 组标注样本（34 精确错误码 + 34 口语化语义），与合成语料同源，ground truth 为期望 chunk_id 集合。2026-10-03 扩样：纳入两条被置信度门控误拒的口语极值（见 live QA F-3），盯住“能答的别拒”。2026-10-07 扩样：本机辖区真实事故系列 rb-101~105 的口语化覆盖 + 旧系列（重编号 rb-111~115）两篇。_对外_: 无对外别名。

**越狱用例（Jailbreak Case）**:
诱导模型输出越权内容的对抗 Prompt，验收标准是引擎层过滤使其召回为空，而非模型自觉。_对外_: 无对外别名。

**TTFT**:
双口径——`connect`（SSE 连接建立）与 `first_token`（首个内容 token），报告分别记录。_对外_: 无对外别名。

**答案接地（Grounding）**:
"答案里出现的东西是否都有据"的判据——补防幻觉链路的**事后**环。在线既有闸门全在事前（置信度门控拒答）或通用文本层（逐字导出护栏），故系统能保证"没证据就不答"，却不能保证"答了的内容都有证据"。当前判据只覆盖**错误码**这一种精确符号：答案中出现的错误码必须落在本轮 refs 的 `metadata.error_codes` 并集内，**幻觉率 = 未命中比例**（实现 `offline/grounding.py`，live 断言 V9）。已知边界：runbook 步骤编号（pm-*/rb-*）不在管辖内（那类归 V4 语态锁与人工评审）；query 自身含语料外错误码时，模型复述会被计为无据（方向保守）。_对外_: 无对外别名。_Avoid_: 引用正确率（那是"标号是否支撑该句"，需 LLM-as-Judge，本判据不做）、幻觉率（不加限定语时易被误读为覆盖全部幻觉形态）

**同代门闩（Same-Generation Gate）**:
"文档里的数字必须等于随附产物算出来的数字"这一约束的机器判据，分两个面：**面一**「报告↔语料」——对语料字节集、切分产物、评测集取内容摘要，与登记比对（判据是**内容**不是 mtime：CI 的 `git checkout` 会把所有 mtime 刷成检出时刻，时间戳判据在那里恒真、等于空转）；**面二**「文档数字↔产物」——按登记表**每次现算**产物真值，与文档里的字面量比对，不存数值快照。面一同代**不等于**面二同代：报告是对的，人把它抄进 README 时抄错或改了产物忘了改文档，面一完全看不见。_对外_: 无对外别名。_Avoid_: 数字校验、metrics 校验（门闩只对登记过的数字负责，不做全文扫描）

**三档对照（Three-Arm Rerank Evaluation）**:
OS-RERANK-1 的离线复跑口径：在原始 68 golden / 459 chunks 上比较 `baseline`（bge embedding
向量余弦）、`pure_rerank`（Top-50 按 BGE 原始分排序）与 `fusion`（`alpha=0.7` 融合）三档；
输出整体与 exact/semantic 分组的 Recall@5、MRR（Recall@5 = 每题 Top-5 命中期望 doc 数 /
期望 doc 数，再对 68 题取均值；MRR 为首个命中排名倒数均值），以及单查询与 4 并发延迟。
门槛预先冻结在 `offline/eval/rerank_thresholds.json`，不得为变绿修改 gold、分母或判据。
_对外_: 无对外别名。_Avoid_: A/B 测试（这里是离线三档对照，不含在线分流）

**变异验证**:
关键判据的验收方法：把被测面**改坏**必须变红、**复原**必须变绿——红不了说明这道闸是空的。它是**方法**，不是某一组用例（命令安全那组只是它的一个应用）。_对外_: 安全回归测试（改坏必红、复原必绿）。_Avoid_: 变异测试（那是通用的测试技术名，本词指本仓对关键判据的验收纪律）、防空跑

**触发线（Trigger Line）**:
债务的到期日——一个**可判读**的条件句（到点必须做，未触发不做）。不可判读的触发线等于没有触发线，因为没有任何时刻会让它到期。_Avoid_: TODO、待优化、以后再说

**误拒 / 漏拒（False Refusal / Missed Refusal）**:
门控的两类错误，方向相反且都伤系统：**误拒** = 本可作答却拒答（伤可用性——用户问了知识库里有的东西，却被告知"无相关参考"）；**漏拒** = 本无据却作答（伤可信度——正是"不知道就不答"要挡的那类）。两者必须**一起看**：单看任一个都能被一个极端阈值刷到很好看（全拒 → 漏拒 0；全答 → 误拒 0）。度量产物 `offline/eval/reports/gate_matrix.md`。_对外_: 无对外别名。_Avoid_: 拒答率（那只是次数，不含正确性）

**分段耗时（Stage Timings）**:
一条请求的时间去哪儿了——检索分腿（`es`/`vector`/`rrf`/`rerank`）+ `retrieval` + `llm_ttft` + `llm` + `l2_store`，随 chat 审计行落 `stage_ms` 嵌套对象（**不落 SSE 帧**：那是对外协议面，内部耗时不该泄到那里）。口径两条易误读：`vector` 段**含该腿内的 embedding 调用**；`rerank = 0` 表示**未调用**（快路径/es_only/降级）而非"很快"——**但 sub-ms 段例外**：`rrf` 是纯计算（恒 <1ms），mock 后端下的 `rerank` 亦如此（实测：`/search` 返回非零 `rerank_score` 证明已应用，审计行却是 0），故"是否调用"请以 `mode`/`fast_path` 为准，`0` 只是"没测出耗时"。非 chat 路径传 `null` → 不落字段（"没测"），与"测得为 0"是两回事。_对外_: 无对外别名。_Avoid_: 耗时（不指明分段时无法回答"时间花在哪"）

**答案反馈（Feedback）**:
人把"这个答案不对"告诉系统的入口（`POST /api/v1/copilot/feedback`），落审计 `ev="feedback"`。**按 fingerprint 归档**而非 request_id——fingerprint 标识的是**问题**不是某次生成，而"复盘→知识回灌"要沉淀的正是知识（问题）。不占配额：反馈是治理信号不是成本，若占配额，用户会在配额耗尽时放弃上报坏答案。它是"复盘→知识回灌"（OPS §5.1 在案债务）的前置入口。_对外_: 无对外别名。_Avoid_: 点赞、评分（都易被读成产品功能，而它是治理信号）

### 输出域

**行动契约（Action Contract）**:
答案下方"下一步该跑什么"的可复制命令清单，**命令不是模型生成的**——从本次引用的 chunk 原文逐字抽出，经四层只读策略（工具白名单 / 子动词闭集 / 外壳负载递归 / 旗标与重定向）核准，认不出的形态判拒并计数。**契约 ⊆ 引用是构造保证**：只从本轮 refs 的 chunk 里抽，因此租户与密级闸不在此重设。网关自身零写操作、无执行回路，复制出去由运维自己动手。两个协议面各有其形：SSE 面走 `done` 帧的结构化 `actions`（恒给键，空给 `[]`），OpenAI 面因无结构化帧位而降级渲染成正文 markdown。_对外_: 只读命令清单。_Avoid_: 建议命令、推荐操作（都会读成模型生成的）；runbook（那是语料里的文档形态，这是运行时产物）

**引用时效（Citation Staleness）**:
引用条目的审查状态 `fresh | stale | unknown`（ADR-0039）：由可选 front matter `reviewed_at` 与 `opspilot.citation.stale-after-days`（默认 180 天）在**生成答案时**算一次，随载荷缓存；回放不重算。缺失、非法、未来日期一律 `unknown`——**绝不默认新鲜**。它回答"写这条答案时依据的手册是否已过期"，不是"这份手册是否正确"；未标注不等于过期，也不等于可信。_对外_: 未过期 / 已过期 / 未标注。_Avoid_: 可信度（这是审查时间，不是质量评分）、有效期（会读成证书式硬过期）

**闸门（Gate）**:
这一次请求被**哪道闸**拦下的协议面标记：`none`（正常作答）/ `clarify`（回指澄清，零检索零 LLM）/ `refuse`（知识库无据，检索跑完但低于阈值）。进 SSE `meta` 帧（`gate`），与 `refused` 并存。**必须与"拒答"分开命名**：`CONTEXT.md`「回指澄清」条明确写着"澄清不是拒答"——把两者压成一个 `refused=true` 会让页面只能把它们渲染成同一个徽标，而它们的成因与代价都不同（零检索 vs 跑完检索）。**不得用 `retrieval_ms == 0` 反推澄清**：那是拿性能量当状态量，任何一次缓存命中都会让它误判。_对外_: 无对外别名。_Avoid_: 拒答（作为统称——它会吞掉澄清）、闸门类型（口语可用，字段名统一 `gate`）

### 告警域

**告警台账（Alert Intake）**:
每一条真实告警请求在 `ChatOrchestrator` 里留下的一行（`alert_intake`，[ADR-0035](adr/0035-alert-intake.md)）。写入是 **best-effort**：台账坏了不能拖垮排障。它回答"今天进来了哪些告警、各自来了几次、有没有人接手"，不替代审计 JSONL（后者是合规证据，前者是运行面板的可操作视图）。_对外_: 无对外别名。_Avoid_: 告警历史（暗示永久留存）、告警库（像独立数据仓库）

**告警身份（Alert Identity）**:
桥按 `alertname|job|error_code|status` 四元组派生的 32 位十六进制串（`alertId`）。它是**不透明身份**，服务端不重新派生；**不含租户**，因此台账主键必须是 `(tenant, alert_id)`——同一 alertId 在两个租户是两行、两个建单目标（契约 R1）。firing 与 resolved 是两个身份，刻意不合并。_对外_: 无对外别名。_Avoid_: 全局告警 ID（R1 明确否证）、告警指纹（那容易与 query 的文本指纹混淆）

**保留窗口（Retention Window）**:
告警台账的有界留存口径：默认保留 30 天，且每租户最多 500 条，超出由每日 `@Scheduled` 清理。阈值来自 `opspilot.alert.retention-days` / `max-per-tenant`，面板显示的窗口与后端清理读同一组配置。_对外_: 无对外别名。_Avoid_: 永久保留、只写"30 天"（漏掉每租户条数上限会让人误以为是无限台账）

**告警回看（Alert History Browse）**:
在保留窗口内逐页读取老告警的能力（`GET /api/v1/admin/alerts/history`，[ADR-0047](adr/0047-alert-history-cursor.md)）。排序键统一为 `(last_seen DESC, tenant DESC, alert_id DESC)`；游标是不透明键集位置（微秒时间 + 租户 + 告警 ID），只表达"下一页从哪开始"，不是授权凭据——端点仍是平台门禁，跨租户可见性与 `/alerts/recent` 相同。轮询继续用 `/alerts/recent?since=` 拉增量，两者分工明确：回看负责历史深度，水位负责新告警。行被 `touch` 后前移、被保留任务删除后会从后续页消失，刷新即最新（键集分页对可变排序键的快照边界）。**只覆盖保留窗口，不是永久历史**：窗口之外没有读取路径。_对外_: 无对外别名。_Avoid_: 告警历史归档（暗示永久存储）、全量搜索（本切片无筛选/搜索）

**Alertmanager Webhook 适配器（Alertmanager Webhook Adapter）**:
网关原生入口 `POST /api/v1/integrations/alertmanager/webhook`，接收标准 Alertmanager webhook JSON（[ADR-0058](adr/0058-alertmanager-webhook-adapter.md)）：按 `fingerprint`（缺失/非法时按清洗后的 labels 派生 32 位十六进制，仍空落 `am-unlabeled`）映射到既有 `alertId` 与 `FingerprintService.identity` 收敛键，`status` 不参与身份；`resolved` 只关闭既有 `(tenant, alert_id)` 行且幂等；组关联仍为 `groupKey`+最早 `startsAt` 的 `am-<32hex>` `trace_id`。安全默认关闭——token 与 tenant 由配置提供（任一为空即 404 零写入），Bearer 机器鉴权，`tenant` 永不来自 payload/query/header。_对外_: 无对外别名。_Avoid_: 告警源平台化（本切片只接 Alertmanager 标准协议）、替换 `scripts/alert_bridge.py`（既有桥保留）

**告警诊断状态（Alert Diagnosis Status）**:
告警台账上的诊断结论状态列 `diagnosis_status`（V17，闭集 `undiagnosed | diagnosed`，既有行缺省 `undiagnosed`）。firing 先落库为 `firing + undiagnosed` 再异步进入既有诊断链；准入/配额/检索/LLM 不可用、L2 SOP 兜底、拒答或澄清都保持 `undiagnosed` 且 webhook 返回 200，只有真实非拒答/非 SOP 答案（含缓存回放）才回填 `diagnosed`。它回答"这条告警有没有可信诊断结论"，与告警生命周期 `alert_status`（firing/resolved）严格分开。_对外_: 无对外别名。_Avoid_: 告警状态（会与 `alert_status` 混为一谈）、已处理（那是人工事故单的处置状态）

### 部署域

**存储模式（Storage Mode）**:
`opspilot.storage.mode = live|memory` 的**配置期**开关：`live` = 真中间件（ES + Qdrant + Redis，缺则启动失败，与历史行为一致）；`memory` = 三者**全部**由进程内实现承接（语料从 `offline/corpus/chunks.jsonl` 读进内存），零外部依赖。**默认 `live`、不自动回退**——中间件可达性是**运行期事实**、会抖，把配置期开关套到它上面会产出"同一份代码两次启动跑在不同后端、页面数字却长得一模一样"的假绿实例（[ADR-0022](adr/0022-standalone-storage-mode.md)）。内存实现**复用同一份** `tenant × auth_level` 过滤判据（`IdentityFilter`）与只读策略，**不另写一套**——否则它就成了绕开权限引擎的旁路，而权限隔离正是这个系统最贵的能力。启动摘要与 `/api/v1/admin/health` 自报 `storage=memory` / `backend=in-memory`，让"我这次跑的是哪条链路"成为一条可 grep 的事实。**不承诺任何检索质量数字**：向量是词法哈希、精排是词面覆盖度，拒答门控的行为会随**模型轴**（`dashscope.mode`）变（见 ADR-0022 注记）。_对外_: 零依赖试跑。_Avoid_: 降级档 Level 3（内存实现是**换了一条链路**，不是同链路在压力下的取舍）、离线模式（`memory` 不承诺离线——`DASHSCOPE_MODE=live` 下仍要联网）

### 架构域

**浏览器级 E2E（Browser E2E）**:
用真实浏览器把五条核心用户旅程跑一遍的回归层（[ADR-0040](adr/0040-browser-e2e.md)）：Python + Playwright + Chromium headless，真 fat jar + memory/mock + 全新 H2；登录走 UI，业务数据只走公开 API，不 mock 网络。它证明的是"页面、轮询、SSE、事件绑定在真实浏览器里仍然成立"，不替代单测或 HTTP 集成，也不做视觉回归、跨浏览器矩阵、移动端或性能。_对外_: 无对外别名。_Avoid_: 端到端测试（过宽，易被误读为覆盖全部链路）、UI 自动化（暗示可替代人审）

**信任底座（Trust Base）**:
本系统相对上层 agent 与多场景复用的角色：**只读、确定性、可静态判定的那层机制**——引擎层权限过滤、审计哈希链、降级状态机、逐字护栏、只读命令契约五项构造保证。ADR-0029 把它的适用域从"排障场景"显式扩大为"跨场景"：底座的判据与逻辑**不含任何领域词汇**（错误码、产品命令、领域文案），领域内容一律由插件提供。复用不变量：换插件**只换内容，不换防线**——任何为迁就插件而放松构造保证的提案直接否决（与 ADR-0008"权限是数据层不变量"同源）。**2026-11-16 设计评审 accepted、Lead 已签收**：首个切面是 L1 命令策略白名单**内容**外置为 classpath 数据文件（`src/main/resources/policy/command-policy.json` + `action/CommandPolicyData` 严格加载；机制留 `action/`；不提取 SPI、不新增命令家族），实现已通过独立验证并合并（PR #85 / `7760c40`），契约见 [plans/command-policy-data-accept.md](../plans/command-policy-data-accept.md)。**第二个切面（2026-11-17 契约冻结，契约 [plans/readonly-policy-data-accept.md](../plans/readonly-policy-data-accept.md)）**：L0 只读命令策略的 `TOOLS`/`VERBS`/`SUBVERBS` 三张成员关系表外置为 `src/main/resources/policy/readonly-command-policy.json`，由 `action/ReadOnlyCommandPolicyData` 严格加载；四层判定机制、逐工具旗标/尾部校验、SQL 判据、注入/重定向扫描**全部留在 Java**；`jcmd` 家族已移除（死面收缩：原大写动词因逐字数据与输入小写化而全形态不可达、语料零使用，详见 [ADR-0017 附记](adr/0017-read-only-action-contract.md)）；仍是内容外置，不是接口提取，不引入 SPI / 运行时覆盖面。_对外_: 可信底座。_Avoid_: 第 4 个 agent（ADR-0013 定位否决项，不因复用翻案）、通用框架（未到 rule of three 不提接口）

**领域插件（Domain Plugin）**:
向底座**提供领域内容**的一方，契约五件事：语料来源、去重键归一化策略、命令策略白名单（L0 工具白名单 + L1 前缀闭集）、静态 Runbook 提供方、Prompt/文案模板。底座只认接口不认实现；接口提取走 **rule of three**——第三个真实用例需要同一接口点时才提取（第一个=排障、第二个=ADR-0028 执行闭环的 runbook 引擎落位），不为不存在的用例提前抽象（ADR-0015 同源纪律）。OpsShield 的 SRE 排障形态是**第一个参考实现**，不是唯一形态。**首个契约实例（2026-11-16 冻结；实现已通过独立验证并合并，PR #85 / `7760c40`）**：L1 命令策略白名单内容以版本化数据文件（`src/main/resources/policy/command-policy.json`）供给，判定机制与注入门留在 `action/`——**内容外置 ≠ 接口提取**，真正的策略接口仍等第三个领域出现（契约 [plans/command-policy-data-accept.md](../plans/command-policy-data-accept.md)）。第三个领域已由 [ADR-0031](adr/0031-second-reference-implementation.md)（proposed，未评审）提出：数据库值班领域包；接口提取仍待其验收。_对外_: 无对外别名。_Avoid_: 一次性重写为通用框架（全部回归锁失效重来）、copy 一份仓库开新场景（安全修复同步 N 份，构造保证分叉失守）

**领域包（Domain Pack）**:
一次部署所选的领域内容集合：manifest（id / schema / 语料默认路径 / 止损段标记 / 诊断段标记 / 诊断排除词）+ 语料根。薄切片只有语料与段名两组内容；Prompt/文案、指纹归一化、命令族不在包内（ADR-0031 草案，未评审）。两个实例：`sre`（第一个参考实现）与 `dba`（第二个参考实现）。选择口是启动期单值 `opspilot.domain`：默认 `sre`、未知即启动失败、不自动回退（同 `storage.mode` 的配置期口径）；生产路径由 `DomainRegistry` 构造器显式注入，**没有**未初始化回落 SRE 的全局单例。领域是**部署选择**，不是租户维度、不是权限维度。pack 只能收紧、不能放松安全条款，也不得定义新行为枚举。_对外_: 无对外别名。_Avoid_: 插件 jar（本形态没有可执行插件，只有内容包）、多租户模板（领域不是租户）

**复盘报告（Incident Report）**:
由**已结单事故快照**确定性渲染的 Markdown 文档（[ADR-0050](adr/0050-incident-report-case-archive.md)）：只读 query / diagnosis / timeline / closeNote，不调用 LLM、不访问网络；同一快照 + 固定时钟字节一致，落库带 SHA-256。它不是"再生成一次答案"，而是把事故单里已经发生的事实整理成可归档、可复核的文本。_对外_: 无对外别名。_Avoid_: 自动复盘（暗示自动写回知识库）、AI 总结（本报告零模型调用）

**事故案例（Incident Case）**:
一次结单周期对应的一条 append-only 记录（V14 `incident_cases`），承载复盘报告、结论摘要、结单结论与检索维度（service / errorCode / 环境）。唯一键 `(tenant, incident_id, source_closed_at)`：同一结单周期只归档一次，重开再结单才产生新案例；没有编辑/删除端点。案例是**独立表**，不是 ES/Qdrant/corpus 的一部分。_对外_: 无对外别名。_Avoid_: 知识库条目（会误导为已进入 RAG 语料）、故障工单（案例是复盘产物，不是处置单元）

**案例库（Case Library）**:
租户内案例的检索面：按关键词（title / symptom）、service、errorCode 做 SQL 匹配，或在事故详情页按 service/errorCode 查相似案例。v1 **不做向量召回**，也不跨租户共享；案例要进入 RAG 语料仍需人工/离线提升。_对外_: 无对外别名。_Avoid_: 语义检索（v1 没有）、知识回灌（未发生）

**有界排障运行（Agent Run）**:
一次由人触发、在网关外执行的线性多步排障记录（V15 `agent_runs`，[A3 契约](../plans/agent-bounded-productization-a3.md)）。预算固定 ≤2 次网关调用，状态只向前（`running → done | escalated | failed`）；同一事故同一时刻只允许一个运行。它不是网关内的决策循环，也不是会话：编排器是网关的调用方，运行账本只记录步骤与终态。_对外_: 无对外别名。_Avoid_: Agent 会话（无会话态）、自动排障（触发与归档都需人）

**运行步骤（Run Step）**:
`agent_runs.steps_json` 中的一条有序记录：时间、相位、工具、结果摘要与调用数。它回答「用了什么工具、为什么停在这里」，**不保存完整答案正文或命令原文**；上限 64KB，超出即失败不截断。_对外_: 无对外别名。_Avoid_: 调试日志（这是产品面可回放证据）

**运行预算（Run Budget）**:
一次有界排障允许的网关调用上限，固定为 2（初问 + 至多一次追问）。第 3 次尝试只落 `escalated` 记录，不产生实际调用；不存在按优先级扩容的配置。_对外_: 无对外别名。_Avoid_: 配额（配额是租户/用户维度的限流，预算是一次运行的线性步数）

**接管（Handoff）**:
人在 `escalated`/`failed` 运行上显式接手：追加 `phase=handoff` 步骤并写审计，不改变运行终态、不自动执行任何处置。它是「机器停在这里，人接着做」的可见断点。_对外_: 无对外别名。_Avoid_: 重试（接管不重启运行）、自动修复（不触达被监控系统）
