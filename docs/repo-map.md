# 仓库地图与文档分工

> **读者 = 接手的人 / 维护 Agent**（不是访客——访客看 [README.md](../README.md)）。
> 本文由 README 的「目录与文档地图」整节移入（2026-09-27），因为那份内容是维护者向的：
> GitHub 访客扫不到底，而接手的人需要它。**新文档一律先进 `docs/`，确实属于必读门面才升到根**
> （见文末「收纳规矩」第 4 条——本文自己就是按这条办的）。

## 文档分工（根目录只留 README/OPS/LICENSE；开发态备忘收在 docs/）

| 你在做什么 | 打开哪份 |
| --- | --- |
| 判断这项目值不值得看 | [README.md](../README.md)（展厅：定位/指标/架构/快速开始） |
| 起服务 / 跑演示 / 录屏 | [DEMO.md](DEMO.md)（六幕主线 + 幕⑦/幕⑧，前置 `scripts/demo.sh` 自检） |
| 日常运维：开号、离职、配额、告警、债务闹钟 | [OPS.md](../OPS.md)（管理员速查——**债务与触发线的单一事实源是它的 §5 / §5.1**） |
| 对齐领域词汇（Query / Chunk / 指纹…） | [CONTEXT.md](CONTEXT.md)（术语表——**改名词先改这里**） |
| 定位自证：AIOps 谱系 / 与朴素 RAG 的差异 / 与 agent 的关系 | [positioning-aiops.md](positioning-aiops.md)（五域三分类表 + 五条机制级差异） |
| 已经做完什么、证据在哪 | [docs/ops/production-readiness-2026-09-12.md](ops/production-readiness-2026-09-12.md)（生产就绪度台账） |
| 缺陷与验证的原始记录 | [docs/qa/](qa/)（台账按事件开：Persona 测评 / 模块复验 / 自举闭环验收 / 外部告警接入…新台账都落这里） |
| 架构决策与否决理由 | [docs/adr/](adr/) |

## 目录职责

| 路径 | 是什么 | 入库 |
| --- | --- | --- |
| `src/main/java/com/opspilot/` | 在线面：`gateway`(协议/编排) `retrieval` `llm` `resilience` `auth` `cache` `storm` `metrics` `health` `ingest` `chunk` `alert`(告警台账/Alertmanager webhook) `slo`(SLO 看板) `config` `common`(跨层控制信号) `store`(存储接缝) | ✅ |
| `src/main/java/com/opspilot/store/` | **存储接缝**（[ADR-0022](adr/0022-standalone-storage-mode.md)）：`KvStore` 窄接口（15 操作）+ `RedisKvStore`/`MemoryKvStore` 两实现 + `StoreConfig` 按 `opspilot.storage.mode` 装配。内存实现**刻意复刻 Redis 语义**（TTL 仅建于创建、闭区间窗口裁剪、成员去重、`mapValues` 无顺序承诺）——不是"够用就行"，否则两套实现会在窗口计数/配额水位上悄悄分叉 | ✅ |
| `src/main/java/com/opspilot/retrieval/` | 检索腿接缝（[ADR-0022](adr/0022-standalone-storage-mode.md)）：`RetrievalLeg` 接口（ES/Qdrant 与内存腿同形）+ `IdentityFilter`（`tenant × auth_level` 过滤**单一事实源**，检索与覆盖范围共用）+ `DocumentLifecycle`（`doc_status` 生命周期判据，memory/ES/Qdrant/SOP 共用，[ADR-0051](adr/0051-kb-doc-lifecycle.md)）+ `InMemoryIndex`/`InMemoryLegs`/`Vectors`（内存词法+向量腿，词法哈希非神经语义）+ `RetrievalWiring`（`lexicalLeg`/`vectorLeg` 命名 bean）+ `CitationFreshness`（引用时效分类与降权因子纯函数，[ADR-0039](adr/0039-citation-provenance.md) / [ADR-0054](adr/0054-kb-staleness-ranking.md)）+ `HybridSearchService` 在基础分之后、Top-K 之前恰好乘一次因子（只降权不硬过滤）。**权限/生命周期过滤复用同一份判据是构造保证**，不是多套实现各自承诺 | ✅ |
| `src/main/java/com/opspilot/slo/` | **SLO 领域包**（[ADR-0055](adr/0055-slo-dashboard-readonly-prometheus.md)）：`SloProperties`（环回 URL/超时/门禁校验，启动即拒非法值）+ `HttpPrometheusClient`（JDK HttpClient，http+环回、无 userinfo、不跟随重定向、1 MiB 上限）+ `SloService`（一次 `evaluated_at` 的可用性 `1 - failed/total` 与 TTFT `le="3.0"` 两条 SLI、错误预算、5m/1h/6h/30d 燃烧率、7d `up` 覆盖门禁）+ `SloView`（键字面量装配，缺失一律 `null`）+ `SloConfiguration`。只读：无 DB、无写端点、无新告警规则；Prometheus 断流仍 200 + `status=unavailable` | ✅ |
| `src/main/java/com/opspilot/agent/` | **有界排障运行域**（A3 契约 + [ADR-0056](adr/0056-agent-run-result-trust-closure.md)）：`AgentRunService` 预算固定 2、终态单向、超时/异常收口、90 天清扫；`AgentRunStore` 所有 SQL 带 tenant，终态与 `result_json` 同一 UPDATE；`result_json`（V16，单列五键 answer/refs/actions/trace/finished_at）在 finish 时落账，done 严格门槛（answer/refs 非空）、服务端脱敏、UTF-8 64KB 上限（413 不截断）、读取端按 owner 遮蔽；`AgentRunLauncher` 以短时 JWT 拉起仓外编排器 | ✅ |
| `src/test/java/` | 单测与集成（848 用例，`@Test` 声明数） | ✅ |
| `src/main/java/com/opspilot/incident/` | **事故域**（[ADR-0032](adr/0032-incident-persistence.md) / [ADR-0033](adr/0033-incident-responsibility.md) / [ADR-0034](adr/0034-incident-comments.md) / [ADR-0037](adr/0037-incident-notification.md) / [ADR-0038](adr/0038-incident-history-cursor.md) / [ADR-0045](adr/0045-alert-push-outbox.md) / [ADR-0059](adr/0059-alert-incident-feishu-delivery.md)）：服务端事故单、同租户分配、转交（条件更新 owner + append-only `incident_assignments` 同一事务）、服务端「我的」筛选、按优先级派生的 SLA（`due_at` / `sla_state`）与 `@Scheduled` 幂等跃迁；事故历史键集分页（`(sla_rank, updated_at DESC, incident_id DESC)`、不透明游标绑定筛选、`openCount` 全租户统计、V11 索引）；追加式评论（insert-only、服务端解析正文里的 @、单事故 200 条上限）与基于 `commentId` 水位的会话内未读；站内通知（V10，`(tenant, recipient, dedupe_key)` 去重、与事故变更同事务、90 天留存）与可选 IM 外发（V12 `incident_push_outbox` 同事务入队、多通道按优先级/kinds/静默期路由、单线程重试与死信、90 天留存；`format=feishu` 原生签名 + `FeishuCardBuilder` interactive 卡片（构造失败回落带签名 text 并记 `last_error`）+ 2xx 有界响应体业务码判失败不假绿）；阈值只来自 `opspilot.incident.*` | ✅ |
| `src/main/java/com/opspilot/alert/` | **告警台账 + Alertmanager webhook 适配**（[ADR-0035](adr/0035-alert-intake.md) / [ADR-0047](adr/0047-alert-history-cursor.md) / [ADR-0058](adr/0058-alertmanager-webhook-adapter.md)）：`AlertIntakeStore` 以 `(tenant, alert_id)` 为键做幂等 upsert（`seen_count+1` / `last_seen` 前移 / 缺失字段不覆盖旧值）；`AlertIntakeService.record` 是 best-effort（失败只 warn，不拖垮排障）；`/admin/alerts/recent` 跨租户增量只读、`/admin/alerts/history` 键集分页回看保留窗口（`(last_seen DESC, tenant DESC, alert_id DESC)`、微秒不透明游标、V13 索引）、`/admin/alerts/{id}/incident?tenant=` 以台账行为唯一事实源建单；30 天 / 每租户 500 条由 `@Scheduled` 清理，阈值来自 `opspilot.alert.*`。OS-ALERT-1 新增 `AlertmanagerPayloadParser`/`AlertmanagerWebhookController`/`AlertmanagerWebhookService`（`POST /api/v1/integrations/alertmanager/webhook`：Bearer 机器鉴权、配置租户、fingerprint→`alertId`→既有 `FingerprintService.identity` 收敛、resolved 关闭幂等、firing 先落库 + V17 `diagnosis_status` 降级直通） | ✅ |
| `src/main/java/com/opspilot/domain/` | **领域包**（[ADR-0031](adr/0031-second-reference-implementation.md) 薄切片）：`DomainPack` 是不可变 record，五字段（id / 语料默认路径 / 止损段 / 诊断段 / 排除词），从 classpath 固定路径严格加载（未知键/schema/空段/相交/正则元字符/越界路径一律启动失败、不回落）；`DomainRegistry` 按 `opspilot.domain` 单值解析并以 lite `@Bean` 供构造器注入。无 SPI / 热加载 / 全局默认。段名来源离开 `ingest/` 与 `action/`；Prompt/文案与命令判定机制本切片零改动 | ✅ |
| `src/main/resources/domain/` | 领域包 manifest（当前 `sre` / `dba` 两份 `domain.json`），只声明语料默认路径与段名集合；无 prompt 槽位 | ✅ |
| `offline/domains/` | 第二领域语料根（当前 `dba/corpus/`，≥5 篇 + `chunks.jsonl`），用既有 `build_chunks.py --corpus/--out` 生成；**不进** `offline/corpus/` 的 glob，SRE 计数/`provenance` 不漂移。每篇 `source_incident` 指回既有事故，错误码限定既有集合，诊断段命令必须过现有 L0 策略 | ✅ |
| `src/main/resources/policy/readonly-command-policy.json` | **L0 只读命令策略白名单内容**（[ADR-0029](adr/0029-reuse-boundary-trust-base-vs-domain-plugins.md) 第二个切面：内容走数据、机制留 `action/`）：工具/动词/子动词三张成员关系表的唯一事实源，由 `action/ReadOnlyCommandPolicyData` 在启动期严格加载——未知 schema/顶层键/工具/动词家族/子动词键、重复项（含重复 JSON 键）、通配/正则/大写工具/元字符/空白、空集、类型错误、文件缺失或不可读一律失败，不静默忽略、不回落默认值；只从 classpath 固定路径读取，没有环境变量/HTTP/按租户覆盖/热加载面。契约 [plans/readonly-policy-data-accept.md](../plans/readonly-policy-data-accept.md) | ✅ |
| `src/main/java/com/opspilot/action/ReadOnlyCommandPolicyData` | L0 数据文件加载器：类级 Javadoc 保留"有意不收的解释器/变更器/流量捕获/落盘下载/执行器/网络配置四件套"的安全理由；`KNOWN_TOOLS`（62）与 `VERB_TOOLS`（9）是代码字面量，不从数据派生；四层判定、逐工具旗标/尾部校验、SQL 判据与注入/重定向扫描仍留在 `ReadOnlyCommandPolicy` | ✅ |
| `src/main/resources/policy/command-policy.json` | **L1 命令策略白名单内容**（[ADR-0029](adr/0029-reuse-boundary-trust-base-vs-domain-plugins.md) 首个切面：内容走数据、机制留 `action/`）：前缀/旗标/宾语闭集的唯一事实源，由 `action/CommandPolicyData` 在启动期严格加载——未知 schema_version/顶层键/家族键/家族 id、通配/正则、首尾空白、`--flag=value`、重复项、空前缀/旗标/宾语集、文件缺失或不可读一律失败，不静默忽略、不回落默认值；只从 classpath 固定路径读取，没有环境变量/HTTP/按租户覆盖/热加载面 | ✅ |
| `docs/adr/` | 59 项架构决策（每份含否决项与后果）——**改架构先写 ADR**；0027=MCP 入口、0028=L1 受控行动契约、0029=可复用边界（底座 vs 插件分层，2026-11-16 设计评审 accepted、Lead 已签收；首个切面=L1 命令策略内容外置为数据文件，实现已通过独立验证并合并（PR #85 / `7760c40`），契约 [plans/command-policy-data-accept.md](../plans/command-policy-data-accept.md)）、0030=遥测消费与统计基线预警（谱系 ①② 边界修订）、0031=第二个参考实现：数据库值班领域包（薄切片契约 [plans/second-domain-accept.md](../plans/second-domain-accept.md) 已冻结；实现只动语料来源与段名，Prompt/文案另立契约）、0032=事故单持久化与分配边界、0033=事故单责任流转（转交 append-only / 服务端「我的」/ 优先级派生 SLA，契约 [plans/incident-responsibility-accept.md](../plans/incident-responsibility-accept.md)）、0034=事故评论（append-only 讨论 / 服务端 @ 解析 / 会话内未读水位，契约 [plans/incident-collaboration-accept.md](../plans/incident-collaboration-accept.md)）、0035=告警入口（`(tenant, alert_id)` 台账 / 一键建单幂等 / 30 天·500 条有界留存，契约 [plans/alert-intake-panel-accept.md](../plans/alert-intake-panel-accept.md)）、0036=单实例调度边界（SLA 扫描与告警清理的定时任务、审计环、Single-Flight 的副本数触发线）、0037=事故单通知（V10 站内持久化 / 同事务与收件人判定 / 提交后异步群机器人外发 / 90 天留存，契约 [plans/incident-notification-accept.md](../plans/incident-notification-accept.md)）、0038=事故历史键集分页（服务端唯一排序事实源 / 不透明游标绑定筛选 / `openCount` 全租户统计，契约 [plans/incident-history-cursor-accept.md](../plans/incident-history-cursor-accept.md)）、0039=引用溯源（正文摘要作版本 / `reviewed_at` 作时效事实源 / `Ref` 只加字段且回放不重算，契约 [plans/citation-provenance-accept.md](../plans/citation-provenance-accept.md)）、0040=浏览器级 E2E（真进程不 mock 网络 / 五条核心旅程 / 零 flake / 稳定钩子优先，契约 [plans/playwright-e2e-accept.md](../plans/playwright-e2e-accept.md)）、0041=RCA 检测/定位研究切片（先离线证伪；v1 不接产品面，契约 [plans/rca-benchmark-accept.md](../plans/rca-benchmark-accept.md)）、0042=RCA v2 双检测臂 + 自适应融合（RE1-SS 外部验证：定位/端到端通过，检测误报 6% 未过；不接产品面，契约 [plans/rca-v2-accept.md](../plans/rca-v2-accept.md)）、0043=RCA v3 置信加权秩融合（第三个系统 RE1-TT 纯 holdout：0.744 vs 3σ 0.448，+29.6pp，五类故障均不回退；检测零样本误报 67.2% 未迁移，不接产品面，契约 [plans/rca-v3-accept.md](../plans/rca-v3-accept.md)）、0044=RCA 入口迟滞 B0（δ=120s 时 SS −21.3pp / OB −5.3pp，告警入口路线作废，转自建检测，契约 [plans/rca-entry-robustness-accept.md](../plans/rca-entry-robustness-accept.md)）、0045=告警/事故外发 outbox（持久化待发 / 多通道 / 有界重试与死信 / HMAC，契约 [plans/alert-push-accept.md](../plans/alert-push-accept.md)）、0046=RCA A1 检测新特征（C/D/P 过滤器 0/16 合规：OB 最好 0.493/21.3%，SS 0.840/0；机制只能减报警，OB 误报非瞬态，契约 [plans/rca-detection-a1-accept.md](../plans/rca-detection-a1-accept.md)）、0047=告警历史键集分页（`(last_seen DESC, tenant DESC, alert_id DESC)` / 微秒不透明游标 / 只覆盖保留窗口 / V13 索引，契约 [plans/alert-history-cursor-accept.md](../plans/alert-history-cursor-accept.md)）、0048=Boot 4.2 / ES 9 兼容性 spike（Boot 4.2 直接采纳，static-gate 仅 README 版本行；ES 9 客户端机械迁移可编译/全绿，但 8.14 服务端不在官方兼容矩阵，DEFER 到服务端 9.x，报告 [docs/ops/boot42-es9-spike.md](ops/boot42-es9-spike.md)）、0049=RCA A2 独立 CUSUM（能新增检出 SS +5 / OB +24，但合规集仍 0/16：OB 覆盖 0.760/误报 14.7%，SS 0.893/5.3%；检测不产品化，已签收 FAIL，契约 [plans/rca-detection-a2-accept.md](../plans/rca-detection-a2-accept.md)）、0050=复盘报告→独立案例库（事故快照确定性渲染 / 人工确认归档 / append-only 一个结单周期一例 / 不写主知识库，V14，契约 [plans/incident-report-case-accept.md](../plans/incident-report-case-accept.md)）、0051=知识库文档生命周期（`doc_version` 人读标签 / `doc_status` 归档硬排除 / 检索·覆盖·SOP 共用一份判据，契约 [plans/kb-doc-lifecycle-accept.md](../plans/kb-doc-lifecycle-accept.md)）、0052=历史迁移可移植性修正（V5/V7/V14/V15 的 6 个 CLOB→TEXT 就地修改 / 为什么不用 V16 / repair 升级与回滚，契约 `opshield-schema-portability-clob`）、0053=知识库审查日期基线回填（已有值 > `date` > 最后提交日三级取值 / 回填值是时效基线不是人工复审签字 / OpenAPI 25 条保持 `unknown`，契约 [plans/kb-review-backfill-accept.md](../plans/kb-review-backfill-accept.md)）、0054=知识库时效降权（只降权不硬过滤 / stale·unknown 因子带 / rerank 与 RRF 各乘一次 / UTC 同口径与 kill switch，契约 [plans/kb-staleness-decay-accept.md](../plans/kb-staleness-decay-accept.md)）、0057=可选 BGE 融合重排（默认关闭 / alpha 0.7 融合而非纯重排 / 50 候选延迟预算 / 权重不入库，契约 [plans/os-rerank-1.md](../plans/os-rerank-1.md)）、0058=Alertmanager 标准 webhook 原生入口（配置租户 + Bearer 机器鉴权 / fingerprint→alertId 收敛 / resolved 关闭幂等 / V17 `diagnosis_status` 先落库再诊断与推理不可用直通，契约 [plans/OS-ALERT-1.md](../plans/OS-ALERT-1.md)）、0059=事故外发飞书真送达（请求体原生签名 / interactive 卡片构造失败回落带签名 text 且记 `last_error` / 2xx 有界响应体业务码非 0 可重试失败不假绿 / 不猜码表，契约 [plans/os-alert-2.md](../plans/os-alert-2.md)） | ✅ |)
| `docs/agents/` | **engineering skills 的 repo 配置**：issue tracker 约定 / triage label 映射 / 领域文档位置与消费规则（根级 `AGENTS.md` 的 `## Agent skills` 块指向这里）。由 `/setup-matt-pocock-skills` 写入，切换 tracker 或从头开始时才需重跑 | ✅ |
| `docs/qa/` | 红队缺陷台账 / 模块复验台账（缺陷与验证的单一事实源） | ✅ |
| `docs/ops/` | 生产化就绪度台账（现行状态置顶 + 历史归档） | ✅ |
| `docs/ops/alertmanager-webhook.md` | Alertmanager 标准 webhook 原生入口运维手册（[ADR-0058](adr/0058-alertmanager-webhook-adapter.md)）：配置/`http_config.authorization`/映射/降级直通/回放命令 | ✅ |
| `LICENSE` | MIT 许可（**根级唯一许可文件**；不纳入证据快照，理由见 README §许可） | ✅ |
| `offline/chunkers/` | Python 切分管道（OpenAPI AST / 标题树 / 错误码三切分器 + `build_chunks.py`） | ✅ |
| `offline/corpus/` | 语料源（openapi / runbooks / postmortems）+ 生成物 `chunks.jsonl` | ✅ |
| `offline/eval/` | golden dataset、`evaluate.py`（评测并自动刷新出处登记；`--detail-out` 落盘 hybrid 逐样本明细）、`ac8_gate.py`（AC8 v2 离线判定：读 manifest + 两份 detail + 语料 `reviewed_at`，不联网、不重跑检索）、评测报告与 `eval/reports/ac8/` | ✅ |
| `offline/rerank/` | OS-RERANK-1 可选 BGE 二阶段（[ADR-0057](adr/0057-rerank-fusion.md)）：`fusion.py` 纯融合排序、`models.py` 从仓库外 `HF_HOME`/`--cache-dir` 加载 BGE 权重（缺依赖/权重抛 `ModelUnavailable`，不 mock）、`server.py` 环回 sidecar（`GET /healthz` / `POST /rerank`）；`requirements-bge.txt` 为可选依赖 | ✅ |
| `offline/eval/rerank_fusion.py` | OS-RERANK-1 三档一键复跑与离线门禁（`scripts/rerank_eval.sh`）：原始 459 chunks / 68 golden 上输出 baseline / pure_rerank / fusion 整体+exact+semantic 的 Recall@5、MRR 及单查询/4 并发延迟；判据冻结于 `rerank_thresholds.json`，失败非零退出且建议默认关闭 | ✅ |
| `offline/eval/gate_matrix.py` | **门控混淆矩阵 + 阈值扫描**：误拒率/漏拒率 + 0.1/0.2/0.3/0.4 四档。走 `/search` 取门控信号，故**一次遍历算完任意阈值**（无需重启网关）且不含 L1/L2 缓存（排除"缓存回放绕过门控"的混淆） | ✅ |
| `offline/eval/refuse_set.jsonl` | 门控矩阵的"应拒答"半集（幽灵错误码 + 域外提问）；**位于 `corpus/` 之外**（探针词进语料会污染评测指标），其"幽灵码确实不在语料里"的前提由测试现算锁死 | ✅ |
| `offline/rca/` | **RCA 检测/定位研究切片**（[ADR-0041](adr/0041-rca-detector-slice.md) / [ADR-0042](adr/0042-rca-v2-dual-arm.md) / [ADR-0043](adr/0043-rca-v3-third-system.md) / [ADR-0044](adr/0044-rca-entry-lag.md) / [ADR-0046](adr/0046-rca-a1-detection-features.md) / [ADR-0049](adr/0049-rca-a2-cusum.md)）：RCAEval 三套数据（RE1-OB 回归护栏 + RE1-SS 外部验证 + RE1-TT 第三系统 holdout，per-suite provenance）、Top-1/Top-3/MRR + 分故障/配对 CI 评测、random/static/3σ/BARO/MAD 基线、v1 `topo-first`、v2 `dual-arm`、v3 `dual-arm-rrf`（置信加权秩融合）、dev 选参（`tune_detect.py`/`tune_rank.py`）、数据审计与 v1 回归护栏。依赖隔离在 `offline/rca/.venv`，数据与 venv 不入库；v1 不接产品面（`reports/M2-report.md`）；v2 按冻结契约失败（合规 RRF 在 dev 0/36 达标，`weighted` 变体仅探索性；检测误报 6%）；v3 在 RE1-TT 上复现定位增益（0.744 vs 3σ 0.448，+29.6pp，五类均不回退），但检测零样本误报 67.2%，仍不接产品面（`reports/V3-report.md`）；B0 入口迟滞判 FAIL（δ=120s 时 SS −21.3pp / OB −5.3pp），告警入口路线作废、转自建检测（`reports/R4-report.md`、ADR-0044）；A1 新特征过滤器亦判 FAIL（合规 0/16，OB 最好 0.493/21.3%，`reports/A1-report.md`、ADR-0046）；A2 独立 CUSUM 亦判 FAIL（合规 0/16，OB 最好 0.760/14.7%，SS 0.893/5.3%；能新增检出但兑换率不足，`reports/A2-report.md`、ADR-0049，已签收 FAIL） | ✅ |
| `offline/eval/observed_probe.py` | **真实输入探测（G4）**：在系统自己跑出的 query 上测三件**无需真值**的事（零召回率 / 快路径命中率 / 门控拒答率）。query 集不入库，报告只含聚合 | ✅ |
| `offline/provenance.py` | **报告↔语料同代判据**（面一）：CI 门闩 `--check` + 出处登记 `--stamp`（内容摘要，非 mtime） | ✅ |
| `offline/doc_numbers.py` | **文档数字↔产物同代判据**（面二）：按 `doc_numbers.json` 每次**现算**产物真值比对文档字面量（不存快照、无 `--stamp`） | ✅ |
| `offline/slo_report.py` | **门禁 6/7 周报/月报生成器**：读 Prometheus + `live-concurrency-*.json`，把抓取连续性与逐样本判定固化成可提交的 `.md/.json`。读不到写"无数据"、证明不了写 `UNPROVEN`——连续性靠周报固化，不赌 30 天后 Prometheus 还记得。**覆盖口径（2026-11-16 修订）**：单日 ≥240 个 **up=1** 抓取点才算覆盖——旧口径把 `up=0` 也计入，实测让停摆 6 天的一周拿到 7/7。**末日防呆（2026-11-16 R2）**：窗口末日裁到最后一个已满 24h 的 UTC 日、`window.requested_end` 记原始请求——Prometheus 把未来求值钳到"现在"，未完结的日子写进周报后数小时就翻。**TTFT 诊断（B28-SLO-OBS）**：§1 在旧 TTFT 行后追加观测数/桶区间（单桶标“单桶插值”）/样本不足/窗口内 ≤3.0s 占比诊断行（非 30d 看板 SLI、非判据）；`_fmt` 与 JSON 序列化对 NaN/Inf 写“无数据”/`null`（标准 JSON） | ✅ |
| `offline/load/` | Locust 压测脚本与报告 | ✅ |
| `offline/load/sweep.py` | **并发-延迟曲线**：扫 25/50/100/200/300/500 六档出 P50/P95/P99 + 失败率 + RPS，标出**首次 L1 触发档**与各档**实到并发/在途峰值**。原始 locust 产物留本地（`.gitignore`），只入汇总报告 | ✅ |
| `offline/load/cache_savings.py` | **缓存节省账**：受控混合负载 → 命中/未命中延迟差 × 命中率 = 单请求平均节省。归因靠本脚本自己的负载（`hits/total_requests` 的分母含 Single-Flight follower，是浑的） | ✅ |
| `offline/tests/` | pytest（切分器不变量 + 告警投递 seam / 生产者判定 + 本地 HTTP 契约 + 行动契约/预设探针的判据极性/变异，**不触网**由 fixture 强制） | ✅ |
| `e2e/` | **浏览器级 E2E**（[ADR-0040](adr/0040-browser-e2e.md)）：Python + Playwright + Chromium headless；session 级夹具起真 fat jar（memory/mock + 全新 H2 + 随机端口），登录走 UI、业务数据只走公开 API；九条旅程（登录 / 排障 SSE+引用 / 事故协作 / 历史分页 / 告警幂等 / 复盘报告→案例库 / 有界排障运行回放 / 升级接管 / 运行卡错误态），失败留 screenshot + trace + `server.log` | ✅ |
| `offline/requirements-dev.txt` | 开发/验证依赖的**锁定版本**（运行时代码零第三方依赖，全 stdlib） | ✅ |
| `offline/localapi.py` | **验收/评测脚本的本机 HTTP 单点**（SSRF 白名单 + token 路径解析；基址可用 `OPSPILOT_BASE` 覆盖）——新增脚本复用它，别再造轮子 | ✅ |
| `offline/acceptance_a2.py` / `acceptance_a3.py` | A2 机制验收 / A3 综合验收 | ✅ |
| `offline/qa_gen_quality_probes.py` | 生成质量门禁的 live 六道（V2/V3/V4/V5/V7/V9）+ chat 预算闸；V9 复用 V2/V4 答案故不占预算。V1/V6/V8 分属 Java 单测、ZSET 用例、文档核对 | ✅ |
| `offline/grounding.py` | **答案接地判据**（V9 的纯函数实现）：答案中的错误码是否都落在本轮 refs 覆盖内——防幻觉链路的**事后**环（前几道管"没证据就不答"，这项管"答了的都有据"）。词法复用 `chunkers/errorcode.py`，不另立副本 | ✅ |
| `offline/console_client.py` | 控制台演示客户端（SSE 打字机 / 风暴模拟） | ✅ |
| `offline/alert_delivery.py` | **Bridge / Producer 共用的告警投递 seam**（[ADR-0024](adr/0024-alert-delivery-seam.md)）：`deliver(attempt, policy)` 统一认证、来源闸门、401、响应/引用投影与 JSONL；四态结果为 Skipped / Delivered / Rejected / TransportFailed。闸门顺序由来源 policy 显式保留，不做行为归一 | ✅ |
| `offline/alert_producer.py` | **自举告警生产者**（[ADR-0011](adr/0011-self-bootstrapped-alert-source.md)）：读运行态真相面 → 命中后经共享投递 seam 以 `source=alert` 回打自身链路；异常判定仍在本脚本 | ✅ |
| `offline/predictive_alerts.py` | **统计基线预警**（[ADR-0030](adr/0030-telemetry-consumption-and-baseline-alerting.md)，插件形态）：只读 Prometheus `/api/v1/query_range` 的**既有**时序 → 中位数/MAD modified z + 双阈值判定（MAD=0 显式走绝对差分支）→ 经同一投递 seam 以 `source=alert` 打进既有编排链。不自建采集、不新增端点/指标/权限、无第三方依赖；用法见 [docs/ops/predictive-alerts.md](ops/predictive-alerts.md) | ✅ |
| `scripts/alert_bridge.py` | **Alertmanager webhook 桥**（外部监控 adapter 的第一个真实输入端）：收 `/api/v2/alerts` → 逐条摊平 → 翻译成 `ChatRequest` → 共享投递 seam。停宿主（复用 `localapi` 的环回白名单，不新开产品面、不新增鉴权维度）；**不判重**——firing 与 resolved 照转，重复必须真的打到网关才看得见 L1 与单飞。**两件身份的产地**：`alert_id`（单条告警，四元组派生）与 `incident_id`（`am-…`，groupKey+最早 startsAt 派生，走 `X-Trace-Id` 头当**关联键**，[ADR-0019](adr/0019-incident-boundary-owned-by-upstream.md)） | ✅ |
| `offline/action_contract_probe.py` | **只读行动契约的活体复核探针**（[ADR-0017](adr/0017-read-only-action-contract.md)）：把单测已锁的四条不变式搬到线上流量——`actions` 帧形状 / 命令逐字于来源 chunk / 契约⊆引用（含段名闸、写操作段黑名单、编号连续）/ 破坏性形态绊线 / 缓存回放保真 / 跨租户不出界（含 tenant-acme 零围栏块⇒契约必须空）/ 拒绝计数器单调。**自己也只读**：只 login+chat+actuator，`/admin` 一条不打（连 cache/flush 也不打——没有判据需要它），HTTP 复用 localapi。判据极性由 `tests/test_action_contract_probe.py` 用合成坏响应逐条钉住 | ✅ |
| `offline/preset_probe.py` | **左栏预设与覆盖范围的活体复核探针**（[ADR-0023](adr/0023-public-surface-terminology.md)）：P-1 预设 query **从 `index.html` 现读**（改了页面不改探针即红）/ P-2 每个预设的 `gate` 精确断言、命令条数**只锁有无不锁产额**（沿用 action_contract_probe 的取舍）/ P-3 `GET /api/v1/copilot/coverage` 的三个计数与两份清单必须与 `corpus/chunks.jsonl` 按 (tenant, auth_level≤level) 现算的结果**逐项相等**，外加"低密级⊆高密级"与"外部租户不出内部独有服务"（真值取自语料而非回包，防自证式空转）。**只读**：login + chat/stream + coverage，`/admin` 一条不打 | ✅ |
| `ops/alerting/` | **告警侧配置**（`alerting` profile）：`prometheus.yml`（抓宿主 8081 的 `aiops_*`）+ `rules/opspilot.yml`（三条规则，两种错误码粒度）+ `alertmanager.yml`（投递到宿主 bridge；`group_by: ["job"]` 是**上游对"一次事故"的定义**、`group_interval: 1m` 是从 5m 换来的迟到成本，两行都不宜随手改）。抓取与投递目标都是宿主，两容器都需 `extra_hosts: host.docker.internal` | ✅ |
| `scripts/` | 运维与入口脚本，逐个见下表 | ✅ |
| `data/` | H2 用户主库（含凭据散列） | ❌ |
| `logs/` | 运行日志 + `audit.jsonl` 合规审计 | ❌ |
| `backup/` | `backup.sh` 产出，按 7/14 天策略自清 | ❌ |
| `_archive/` | **历史归档区**（本机留档，不入库）：外部评估报告、一次性演练产物；目录内有说明 | ❌ |
| `target/` | Maven 构建产物 | ❌ |

## `scripts/` 一览

| 脚本 | 用途 |
| --- | --- |
| `quickstart.sh` | 公开入口：一键冷启动（预检 buildx / compose 插件） |
| `run.sh` | 开发态起服务（加载 `.env` + `mvn spring-boot:run`，可透传 `--opspilot.ingest=true`） |
`redteam/runner.py` + `cases/` | **红队对抗套件**（6 类 21 用例，含 MCP 端到端攻击面）：manifest 防删用例、泄漏硬 0 判据、独立 runner；对外页 docs/redteam.md |
`mcp_server.py` | **MCP Server（stdio，stdlib-only，ADR-0027）**：把检索/可信问答/网关状态暴露为 3 个只读 MCP 工具；以配置用户登录网关，全部护栏留在网关侧；stdout 只出协议帧（强制 UTF-8） |
`mcp_smoke.py` | MCP 冒烟客户端：对真网关走 initialize→tools/list→tools/call 全链路，验收/排障第一入口（`--ask` 才消耗配额） |
| `start_gateway.sh` | **jar 形态起网关（本机生产/演示形态，OPS §6 形态取舍）**：端口占用预检并点名占用者 → jar 缺失拒启 → 轮询到日志 `Started` 才算成（不信 `/actuator/health`，它可能属于别的项目）。覆盖口 `SERVER_PORT`（默认 8081）/ `GATEWAY_HEAP` |
| `java_home.sh` | JDK 探测跨平台单点，被 `run.sh` 与 `start_gateway.sh` 共用（PATH 默认是 18，两者都要 21+） |
| `console_token.sh` | 取 `role=platform` 的 JWT 给 **curl / 探针 / 自动化**用（`--copy` 进剪贴板）；只在本机终端打印，不写盘。**页面侧的凭据入口不是它**——统一工作台在右上角账号胶囊里用用户名+口令换 token（ADR-0021 决策 4） |
| `demo.sh` | 演示前自检（健康 / 权限 / 面板契约 / live 键集合等七检） |
| `demo_self_alert.sh` | 自举告警闭环的一键演练（起生产者 → 观察收敛 → 命中自写复盘；对应 DEMO 幕⑧） |
| `backup.sh` | users 备份 + audit 打包（HTTP 优先，容器内 CLI 兜底） |
| `user_admin.sh` | 账号生命周期 CLI：`add` / `disable` / `passwd` / `backup` |
| `seed_demo_users.sh` | 幂等初始化四个账号：三演示角色（含跨租户矩阵靶）+ 告警主体 `sre-watcher` |
| `gen_tokens.py` | 生成红队畸形 token 样本（合法账号走 login，不预签 token） |
| `check_upstream.py` | **核色前置**：DashScope 三路（LLM / embedding / rerank）探活，全通过才 exit 0——降级会静默掩盖上游故障，故核色前必跑 |
| `liveness.py` | **外部存活探测**（补 OPS §5.1 盲区）：身份（`/` 的 `OpsShield` 锚点）+ 存活（health）双信号，只探不修，退出码给 cron/任务计划程序。**身份先于存活**是实测反推的——本机另一个 Spring Boot 应用的 health 同样回 `{"status":"UP"}`，只探 health 会在本应用全死时**报健康** |
| `watchdog_alerts.py` | **真实 Docker 告警源**（ADR-0011 的输入从"造的"变"真的"）：监视容器状态翻转（exited/unhealthy），翻转即以 `source=alert` 走完整编排链（指纹/收敛/检索）；**首见即刚死也算事故**（否则看门狗冷启动恰逢故障时静默漏报）。复用 `localapi.assert_local` 不自带 HTTP 客户端；自带 `.env` 装载（计划任务环境无人 source）。只观测不重启 |
| `alert_bridge.py` | **Alertmanager webhook 桥**：监听 `127.0.0.1:8089/api/v2/alerts`，逐条 alert 摊平成独立请求（合并会把 N 条压成一个指纹，测的就成了拼串手艺）。`labels.error_code` 是规则作者对桥的**交付契约**——有就拼、没有不补（缺失走语义路是设计的分支）。防自伤靠小时上限/配额保留线/单实例锁，**不做内容判重**。台账落 `logs/alert-bridge.jsonl`（指纹分布即本轮主要产出） |
| `check_coverage.py` | 覆盖率棘轮（读 jacoco 产物按 LINE 设闸、BRANCH 只报不闸；门槛贴实测值留 1pp 抖动余量） |
| `daily_usage.py` | 从审计日志聚合当日用量（cron 友好） |
| `check_panel_contract.sh` | 面板↔后端字面量契约（CI 零依赖，后端改名即红） |
| `check_public_copy.py` | **对外面用词门闩**（[ADR-0023](adr/0023-public-surface-terminology.md)）：canonical 词不得漏到 README + 页面文案；词表**从 `CONTEXT.md` 的 `_对外_` 行现取**（不手写，登记表空了即红）；反向启发式只报不闸。判据极性由 `tests/test_public_copy.py` 逐词变异钉住 |
| `check_domain_words.py` | **领域词词法门闩**（[ADR-0029](adr/0029-reuse-boundary-trust-base-vs-domain-plugins.md) R1）：扫干净底座包（`storm`/`auth`/`cache`/`store`/`metrics`/`llm/VerbatimGuard`/`resilience` 除 `SopFallbackService`）里的 SRE 命令/服务/主体/错误码词；标识符边界匹配（`redistribute` 不命中 `redis`），代码/字符串字面量命中 `file:line: word` 退 1，路径/IO 错或扫描面为空退 2。`action/` 按 R1 暂不纳入；注释命中默认同样退 1，只有 `EXEMPTIONS` 里具体行文本仍匹配的既有举例才降为 `EXEMPT`（`--strict` 可忽略例外做审计）。判据极性由 `tests/test_check_domain_words.py` 用 tmp_path 镜像钉住 |
| `live_concurrency.py` | **门禁 6 活体采样（schema 2）**：单租户 N 并发 + 另一租户对照，记录 429 的 `Retry-After`、`aiops_degradation_state` 与计数器增量（旧 schema 1 缺后两项，样本不可自证）；产物按日期命名，同名默认拒绝覆盖，避免重跑改写历史证据；B28 起输出顶层 `traffic_source: "live_concurrency"` 并采样两个 TTFT `_count` 增量（加法式，不改判定） |
| `check_observation.py` | **门禁 6/7 收口判定**（只读、不触网，可进 CI）：对已提交的 `docs/ops/slo-*.json` 求覆盖天数与样本并集——0 两条绿 / 1 有硬失败 / 2 观察期未满 |
| `py.sh` | Python 解释器三档探测（跨平台单点，被多个脚本复用） |
| `daily_stack.sh` | **门禁 6/7 时钟自动化**（2026-11-16 起）：Docker/ compose/ 网关幂等拉起 → readiness、`up=1`、保留期校验 → 周报到期则生成并提交推送；退出码分段定位失败环节，日志 `logs/daily-stack.log` |
| `register_daily_task.ps1` | 把 `daily_stack.sh` 注册为 Windows 计划任务 `OpsPilot Daily Stack`（每天 09:07）。应用内定时任务因模型下线静默失败 9 天，故改为确定性系统任务 |
| `pack_evidence.py` | 证据链一键打包：产出自述快照（`MANIFEST.md` 逐项注明出处与"当前模式能否复核"）；出包前自检"报告↔语料同代"，分叉即拒绝（`--allow-stale` 可显式放行并留痕） |

## 收纳规矩（防止再乱）

1. 新证据与报告 → `offline/*/reports/`；DoD 要求入库，且**数字必须与正文同代**（E1 教训：语料扩后旧报告会让 README 数字陈旧）。**2026-09-18 起由 `offline/provenance.py` 在 CI 强制**——语料变了不重跑评测，`provenance` job 直接转红，不再靠人发现。**2026-09-21 补上另一面**：面一只保证"报告↔语料"同代，不保证"人抄进文档的数字"是对的（实测：README 曾写「121 用例」而当时实际已是 131——现量以登记表为准，本句不再复述具体数字）。故新增 `offline/doc_numbers.py`：按登记表现算产物真值比对文档字面量，同批进 CI。登记表只收**可从产物确定性派生**的数字——live 实测时长等含波动的读数刻意不登记（会假红的门闩比没有门闩更快被关掉）。
2. 一次性产物、外部评估、过时台账 → `_archive/`，git 忽略，不污染根视图。证据快照产物（`scripts/pack_evidence.py`）也落这里。
3. 例行数据备份 → `backup/`，交给 `backup.sh` 的 7/14 天策略，勿手工堆积。
4. 根目录只留四份文档 + 构建入口；**新文档先进 `docs/`**，确实属于必读门面才升到根。（唯一例外是根级 `AGENTS.md`：它是 agent 工具约定文件、位置由工具链固定，不计入文档数。）
5. 改架构或口径 → 先更新 ADR / 术语表，再改代码；改完回来同步本地图。
6. 动语料 → 同批重跑 `build_golden.py` + `evaluate.py`（`provenance --check` 会拦住漏做的那一步）。

> **2026-09-27 一次自纠**：上述第 2、4 条此前被 9 个 JVM 崩溃/回放日志（`hs_err_pid*.log` / `replay_pid*.log`）违反——
> 它们躺在根目录、全仓零引用、也不属"构建入口"。已删除。**根视图的整洁靠人守，没有门闩**（这类杂物过不了任何门闩，
> 因为它们本来就被 `*.log` 忽略）——这条记在这里，是提醒接手的人：`ls` 一眼看过去不像"四份文档 + 构建入口"时，就是它又乱了。
