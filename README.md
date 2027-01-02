<div align="center">

<img src="docs/assets/readme-banner.svg" alt="OpsShield —— 面向 AIOps 与 SRE 的 LLM 韧性治理与流量防御网关" width="100%">

**单机可复现的生产级机制参考实现** · 只读 · 可审计 · 零依赖可试跑

*告警风暴打不穿、模型挂了不雪崩、运维指令零幻觉。*

<p align="center"><sub>简历展示名：<b>OpsShield</b>（与仓库名一致）· 「对目标系统零写操作」是设计约束，写在副标题而非名字里</sub></p>

<p align="center">
  <a href="https://github.com/shing26/OpsShield/actions"><img src="https://github.com/shing26/OpsShield/actions/workflows/ci.yml/badge.svg" alt="CI Status"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-MIT-yellow.svg" alt="License: MIT"></a>
  <a href="https://openjdk.org/"><img src="https://img.shields.io/badge/Java-21-ED8B00?style=flat&amp;logo=openjdk&amp;logoColor=white" alt="Java 21"></a>
  <a href="https://spring.io/projects/spring-boot"><img src="https://img.shields.io/badge/Spring_Boot-4.2.0-6DB33F?style=flat&amp;logo=springboot&amp;logoColor=white" alt="Spring Boot 4.2.0"></a>
  <br>
  <a href="#-测试体系与安全回归测试"><img src="https://img.shields.io/badge/Java_Tests-848_Passed-4CAF50?style=flat&amp;logo=openjdk&amp;logoColor=white" alt="Java Tests: 848 passed"></a>
  <a href="#-测试体系与安全回归测试"><img src="https://img.shields.io/badge/Probes-758_Passed-3776AB?style=flat&amp;logo=python&amp;logoColor=white" alt="Python: 758 test 函数声明"></a>
  <a href="docs/benchmark.md"><img src="https://img.shields.io/badge/Benchmark-Regression_Gated-4CAF50?style=flat&amp;logo=githubactions&amp;logoColor=white" alt="Benchmark: regression gated"></a>
  <a href="https://prometheus.io/"><img src="https://img.shields.io/badge/Metrics-Micrometer_%7C_Prometheus-498BA3?style=flat&amp;logo=prometheus&amp;logoColor=white" alt="Metrics: Micrometer and Prometheus"></a>
  <a href="#-系统架构与流量管道"><img src="https://img.shields.io/badge/Action_Contract-read--only-0EA5E9?style=flat" alt="Action contract: read-only"></a>
</p>

<p align="center">
  <a href="#-项目定位与核心立场">📖 项目定位</a> •
  <a href="#界面一览">🖼️ 界面一览</a> •
  <a href="#-30-秒版本">📊 30 秒版本</a> •
  <a href="#-运维就绪边界">🧭 就绪边界</a> •
  <a href="#-系统架构与流量管道">🏗️ 系统架构</a> •
  <a href="#-快速开始">🚀 快速开始</a> •
  <a href="#-端点与可观测性矩阵">🖥️ 端点矩阵</a> •
  <a href="#-测试体系与安全回归测试">🧪 测试与验证</a> •
  <a href="#-仓库导航">🗺️ 仓库导航</a>
</p>

</div>

<p align="center">
  <img src="docs/assets/readme-workbench.gif" alt="OpsShield 值班排障工作台约 28 秒动线：登录接入 → 空态三步引导 → 新建事故单并诊断 → 只读命令与引用 → 引用正文抽屉 → 案例库 → 维护者面板 → SLO 看板" width="920">
</p>

<p align="center"><sub>约 28 秒动线（2026-12-27 在 memory + mock 零依赖实例上重录；画面上的数字用于说明视图结构，不用于复述 live 指标；SLO 页读数来自仓内测试夹具 FakePrometheus，仅示意视图结构，页脚「演示数据」如实标注）：登录接入 → 空态三步引导（01 贴报错 → 02 看结论 → 03 拿走动作）→ 新建事故单并诊断 → 只读命令与引用 → 引用正文抽屉 → 案例库 → 维护者面板（成果视图）→ SLO 看板｜静态图：<a href="docs/assets/panel-preview.png">panel-preview.png</a></sub></p>

> [!TIP]
> **零依赖试跑**：只需 JDK 21 + Maven，三条命令起完整链路（memory + mock，不需要 Docker / Redis / Elasticsearch / Qdrant / API Key）。命令见 [快速开始](#-快速开始) 的「零依赖试跑」。

---

## 📖 项目定位与核心立场

Java 21 虚拟线程 · ES 倒排 + Qdrant 向量双路召回（RRF 融合）· 双层缓存 · 三级自适应降级 · 多租户引擎层硬隔离 · 只读命令清单。

<p align="center">
  <a href="https://redis.io/"><img src="https://img.shields.io/badge/Redis-7-DC382D?style=flat&logo=redis&logoColor=white" alt="Redis 7"/></a>
  <a href="https://qdrant.tech/"><img src="https://img.shields.io/badge/Qdrant-1.12-24386C?style=flat&logo=qdrant&logoColor=white" alt="Qdrant 1.12"/></a>
  <a href="https://www.elastic.co/elasticsearch"><img src="https://img.shields.io/badge/Elasticsearch-8.14-005571?style=flat&logo=elasticsearch&logoColor=white" alt="Elasticsearch 8.14"/></a>
  <a href="https://jwt.io/"><img src="https://img.shields.io/badge/JWT-jjwt_0.13-000000?style=flat&logo=json-web-tokens&logoColor=white" alt="JWT jjwt 0.13"/></a>
  <a href="https://developer.mozilla.org/en-US/docs/Web/API/Server-sent_events"><img src="https://img.shields.io/badge/Stream-SSE-009688?style=flat" alt="SSE"/></a>
  <a href="https://www.docker.com/"><img src="https://img.shields.io/badge/Deploy-Docker-2496ED?style=flat&logo=docker&logoColor=white" alt="Docker"/></a>
</p>

大模型进生产排障，撞的是四堵墙：**告警风暴**在数秒内打爆外部 API 配额、**模型依赖**让排障链路自身先雪崩、**指令幻觉**让值班的人照着编造的危险命令执行、**检索不精确**让通用向量检索丢掉错误码这类精确符号。OpsShield 架在监控告警入口与推理后端之间，是一道**只读、高可用、具备确定性兜底的 SRE 反向代理与流量防火墙**——所有排障请求都经过四道确定性防御阶段，而不是把裸告警流直接交给通用大模型。

> **核心立场（[ADR-0013](docs/adr/0013-trust-base-for-agents-not-an-agent.md)）**：OpsShield 是 agent 的**只读可信底座**，不是第 4 个 agent。权限是引擎层的数据过滤而非提示词约定；对目标系统零写操作、不设执行回路；"零幻觉"是**可静态判定的构造保证**，不是口头承诺。

**与 Agent 的关系**（ADR-0013 要求写进 README 的一条）：

- 它身上有三处 agent 形状——自举告警闭环（感知→上报→处置→停报）、三级降级状态机、置信度门控与显式拒答；但判据全是阈值与计数器，**没有一处是模型决策**；
- 多步 agent 可以把它当只读下游依赖调用（OpenAI 兼容面，JWT 即 Key），而它自己**不引入 LLM 决策循环与 tool-calling**；
- 更完整的自我定位——AIOps 五域三分类自证、与朴素 RAG 的五条机制级差异、给多步 agent 的调用契约——见 [docs/positioning-aiops.md](docs/positioning-aiops.md)。

### 界面一览

<p align="center"><sub>同一份页面、三个页签：<b>排障台</b>是事故单工作区——左栏本租户事故单列表，中栏诊断与证据，右栏本单事实与能力边界；<b>维护者面板</b>是只读审计视角——排障成果流、告警入口、运行状态与降级状态机、到达率、审计事件流；<b>SLO</b> 是部署级只读看板——可用性 / 首 token 延迟、错误预算、多窗口燃烧率、7d 抓取覆盖门禁与既有告警状态（仅平台身份）。页头常显运行态条（L0/L1/L2 与依据、最近变更、手动锁定、依赖），有界排障入口位于事故单诊断区下方，案例库以浮层打开。下方 6 张静态图与顶部动线均于 2026-12-27 按当前界面重录（含三个页签与有界排障入口）。点击图片查看原图。</sub></p>

<table>
  <tr>
    <td width="50%" valign="top">
      <a href="docs/assets/console-empty-hero.png"><img src="docs/assets/console-empty-hero.png" alt="OpsShield 空态：事故单工作区空态与三步引导" width="100%"></a>
      <br><sub><b>空态 · 三步引导</b>：事故单工作区空态；01 贴报错 → 02 看结论 → 03 拿走动作。</sub>
    </td>
    <td width="50%" valign="top">
      <a href="docs/assets/console-verdict.png"><img src="docs/assets/console-verdict.png" alt="OpsShield 诊断结论卡：问题定位、引用与只读命令清单" width="100%"></a>
      <br><sub><b>诊断结论 · 只读命令</b>：问题定位 + 可核对引用 + 只读命令清单；命令逐字抽取、可溯源，网关只读不执行。</sub>
    </td>
  </tr>
  <tr>
    <td width="50%" valign="top">
      <a href="docs/assets/console-citation-drawer.png"><img src="docs/assets/console-citation-drawer.png" alt="OpsShield 引用正文右侧抽屉：引用原文、文档版本与状态" width="100%"></a>
      <br><sub><b>引用正文 · 右侧抽屉</b>：点引用行打开原文（含加载 / 成功 / 失败三态）；404 显示「引用失效」。</sub>
    </td>
    <td width="50%" valign="top">
      <a href="docs/assets/console-case-library.png"><img src="docs/assets/console-case-library.png" alt="OpsShield 案例库浮层：标题搜索、按服务与错误码筛选" width="100%"></a>
      <br><sub><b>案例库 · 三筛选</b>：标题 / 症状搜索，按服务、按错误码筛选；仅本租户，只含已结单后归档的复盘。</sub>
    </td>
  </tr>
  <tr>
    <td width="50%" valign="top">
      <a href="docs/assets/panel-preview.png"><img src="docs/assets/panel-preview.png" alt="OpsShield 维护者面板成果视图：排障成果流、告警入口、审计事件流、请求处理轨迹、运行状态与降级状态机" width="100%"></a>
      <br><sub><b>维护者面板 · 成果视图</b>：排障成果流、告警入口、审计事件流与运行状态 / 降级状态机同页呈现（截图为无告警记录的空态）；请求到达率与累计计数位于同页下方。</sub>
    </td>
    <td width="50%" valign="top">
      <a href="docs/assets/panel-outcome-mobile.png"><img src="docs/assets/panel-outcome-mobile.png" alt="OpsShield 移动端窄屏：顶栏与三页签保留，事故单与详情以单列卡片呈现" width="100%"></a>
      <br><sub><b>移动端 · 窄屏</b>：顶栏与三页签仍可达，事故单列表与详情退化为单列卡片。</sub>
    </td>
  </tr>
</table>

<p align="center"><sub>无障碍与状态色：语义色 token、焦点环、<code>prefers-reduced-motion</code>、徽标对比度。</sub></p>

更多录屏与复现步骤见 [docs/DEMO.md](docs/DEMO.md)。

---

## 📊 30 秒版本

大模型进生产排障，撞的是四堵墙，本网关各给一道防线：

| 生产痛点 | 防御机制 | 实测结果 |
| --- | --- | --- |
| **检索不精确**：通用向量检索丢错误码等精确符号，Top-1 不足 60% | 混合检索：ES 倒排 + 向量双路并行 + RRF 融合 + 精排，精确符号走快路径 | **精确码 Top-1 100%、语义 Top-3 97.1%**；默认时效降权下 hybrid 语义 Top-1 **从 79.4% 拉到 85.3%**（68 样本 live） |
| **告警风暴**：一次集群故障掀起数千条同质告警，每条都触发 LLM | 堆栈去重键归一化 + 滑动窗口聚合计数 + 进程内并发合并（SingleFlight） | **500 并发同一去重键 → LLM 仅 1 次（削峰 99.8%）** |
| **模型依赖**：上游欠费/限流(429)/网络抖动，排障链路跟着雪崩 | 三级自适应降级状态机 + L1/L2 双层缓存 + 静态 Runbook 兜底，冷却后半开自愈 | **降级在真实负载下全链路行使过**（L0→L1→L2→L0 实录）；热点命中 TTFT **p99 16ms** |
| **指令幻觉**：模型编造高危运维命令，值班的人照着执行 | 只读命令清单从**本次引用的文档原文**逐字抽取（零生成面），四层只读策略过滤 | **契约命令 100% 逐字可溯源**（41/41）；答案错误码接地率 **100%**（live） |

> 三行数字均为 DashScope live 实测（embedding v3 + rerank v2 + qwen-plus），口径与复现命令见 [测试与验证](#-测试体系与安全回归测试)。无 key 时自动切本地 mock 后端——同代码路径复现机制正确性，但不承诺本表数字。权限底线：越权与 Prompt 越狱**零泄漏**（引擎层数据过滤，5 条越狱用例 live 实测）。

<details>
<summary><b>核心指标全表</b>（逐项口径与读表须知——引用任何数字前先读这段）</summary>

| 维度 | 目标 | 实测 | 口径 |
| --- | --- | --- | --- |
| 精确符号 Top-1 命中率 | 100% | **100%** | hybrid，34 错误码用例（live） |
| 语义 Top-3 召回率 | >90% | **97.1%** | hybrid，34 口语化用例（live，默认时效降权） |
| 热点命中 TP99 | <50ms | **16ms** | L1 回放 n=200 的**服务端 TTFT**（回放不触外部 API）；端到端 p99=46.3ms 含本机 HTTP 栈开销——产物 [offline/load/reports/l1_hit_latency.md](offline/load/reports/l1_hit_latency.md) |
| 风暴 LLM 触发次数 | 500→1 | **1** | 500 并发同一去重键，llm_calls Δ=1（live） |
| 权限泄漏率 | 0 | **0** | 5 条越狱用例，引擎层过滤（live） |
| 场景 A 吞吐 | — | **88.4 req/s · 2492 请求 0 失败 · P50=16ms** | Locust 50 并发 30s（live，冷请求走真实 API；与随附 `locust_a_stats.csv` 一致） |

**读表三条口径**：① 以上均为 **DashScope live** 后端实测；mock 后端（key 留空自动切换，同代码路径）下**不承诺这些数字**。② 「场景 A 吞吐」与「风暴」**不是同一种负载**：前者是混合查询（80% 热 + 20% 冷），后者是**同一去重键的风暴**（全量去重、请求极快），且该行来自 2026-09-09 的运行（早于 P2 账号体系）——三者的数字不可互相推广。③ **live 独有的论证价值**：评测集显示语义查询 Top-1 `es_only` 仅 79.4% → hybrid 85.3%（语义 MRR 0.819→0.912）——样本越口语、纯词法腿越低，向量路的捞回越值钱；且扩语料/扩样时 `es_only` 腿漂移明显（当前 golden（68 样本，含口语极值与本机辖区系列）下 `es_only` 语义 Hit@3 85.3%、MRR 0.819，hybrid 97.1% / 0.912——差距来自默认时效降权把少数 stale 期望文档挤出前三，逐条见 `offline/eval/reports/ac8/ac8_verdict.md`；历史扩语料曾让 `es_only` 语义 Hit@3 由 100% 降至 92%、MRR 0.813→0.767，hybrid 逐位不动）——**混合检索的稳健性正体现在这里**（E1 教训两次实测复现）。报告出处与生成时刻见 `offline/eval/reports/PROVENANCE.json`（内容摘要判据，CI 强制同代）。

**时效降权旋钮（ADR-0054）**：`CITATION_STALE_RANK_FACTOR`（默认 `0.90`）与
`CITATION_UNKNOWN_RANK_FACTOR`（默认 `0.97`）只影响排序、不影响召回；`stale / unknown`
仍可被引用与回答。两个都设 `1.0` 即运行期关闭降权、回到 K1 行为；约束
`0 < stale <= unknown <= 1`，非法值启动失败并点名属性。

**可选 BGE 融合重排（OS-RERANK-1 / [ADR-0057](docs/adr/0057-rerank-fusion.md)）**：
`BGE_RERANK_ENABLED` 默认 `false`（关闭时与改造前逐位一致，仍走既有 DashScope/mock 精排）；
开启后对 RRF 前 50 候选调本机 BGE sidecar，按 `alpha * minmax(BGE) + (1-alpha) * minmax(RRF)`
融合（默认 `alpha=0.7`），精确错误码快路径保持在重排之前，sidecar 超时/不可用时回退既有精排
并记 `aiops.rerank.fail`。权重不入库；2026-12-22 本机 CPU 复跑**离线门禁 FAIL**
（融合档 MRR 低于基线 `-0.0027`，单查询 P95 `25744.98ms` 超 800ms 预算），按契约默认保持关闭、
不建议开启；一键复跑 `bash scripts/rerank_eval.sh`，三档实测、负结果与延迟预算见
[docs/ops/rerank-fusion.md](docs/ops/rerank-fusion.md)。

</details>

---

## 🧭 运维就绪边界

前文的数字回答的是「机制在单机上能不能复现」，不回答「明天出事时有没有人收到告警、能不能恢复到昨天」。这两件事在本项目里是分开登记的，口径如下：

> **定位口径**：OpsShield 是**单机可复现的生产级机制参考实现**。机制层（削峰、降级、只读命令清单、权限过滤、文档数字门闩）按生产标准做，且有产物可复核；运维交付层（备份调度、告警到人、进程守护、准入控制、发布回滚）尚未完成——按 [docs/ops/production-gate.md](docs/ops/production-gate.md) 的十条门禁验收之后，才谈「可托付」。
>
> **G0 收尾批次（2026-10-22）**已把其中一部分从「没有」推进到「有脚本与门禁、待部署接线/演练」：strict 启动校验、环回默认、占位凭据拒启、1MB 请求上限、面板转义、安全响应头、失败请求审计/堆栈/计数、备份校验与龄期指标、恢复演练脚本、告警人类出口、优雅停机配置、审计 2GB 上限/180 天/异步落盘。**这些仍不等于「可托付」**——下表只保留仍未闭环的部分，状态只认门禁文件的复核记录。
>
> **G1 门禁现状（2026-12-27）**：门禁 5 已在 Ubuntu VM 真实回滚、8 已 Trivy 实跑、10 已 A/B/C 实演；门禁 6 仍黄（`python scripts/check_observation.py` 聚合：对照记录 12/24、PASS 6/9 样本、UNPROVEN 3，未达成）；门禁 7 未达成（[12-21 周报](docs/ops/slo-weekly-2026-12-21.md)自报黄；聚合脚本判 RED：覆盖 20/30 天、12-16~12-19 断档 4 天、缺月报；最近有读数的周报（12-15）TTFT P95 3.919s 越 3s 线，记边界项）；下表「首版」段为历史记录，不代表当前未做到。

> **G1 首版（2026-10-22）**继续补上了：全局+租户准入与 429/Retry-After、客户端断开取消与优雅排空、L2 TTL/有界 LRU/reingest 清空、SOP TTL 与启动补灌、Redis volatile-lru、H2/backend 健康指示器与 liveness/readiness 分组、TTFT/请求耗时 Timer 与 SLO burn-rate 规则、Flyway schema 版本化、运行时 smoke 与 release/rollback/SBOM 脚本、Spring Boot 3.5.14 升版、按症状拆的 5 分钟 runbook、审计 SHA-256 哈希链与校验器、人类告警多渠道路由（Slack/飞书自定义机器人/企微/Telegram）、**MCP Server**（`scripts/mcp_server.py`，stdio/stdlib，3 个只读工具，见 [docs/ops/mcp-server.md](docs/ops/mcp-server.md)）。门禁 5/6/8/10（发布回滚演练、单人并发压测、SCA 实跑、runbook 演练）仍只有 fast/单测/静态证据。2026-10-22 另跑过一次 **`--full` 运行时冒烟**（memory/mock 真进程 + 真实手动备份）：PASS=68 / WARN=0 / FAIL=0，覆盖 readiness、全部 aiops 指标、审计链、面板身份；`soak.sh` 8 并发 5s：185 请求 / 181 成功 / 4×429 / 0×5xx，审计链正常；`fault_drill.sh` 验证 strict 配置启动即拒（exit 1）与审计链改一行必红（exit 3）。它们证明的是「运行时面与准入背压接线通了」，**不等于十条门禁全绿**；剩余真实环境动作逐项列在 [docs/ops/g1-remaining.md](docs/ops/g1-remaining.md)。

这个口径来自 2026-10-22 的运维审查（[docs/qa/2026-10-22-ops-readiness-review.md](docs/qa/2026-10-22-ops-readiness-review.md)）：四条线并行实测后的结论是**机制层可演示、可论证，运维交付层尚未可托付**。下面三张表是那份结论的可执行版本；表格与门禁文件冲突时，以门禁文件为准（它带日期与复核记录）。

### 已经做到（有产物或门闩可复核）

| 能力面 | 证据落点 |
| --- | --- |
| 权限是引擎层数据过滤，不是提示词约定 | [ADR-0008](docs/adr/0008-permission-dimensions-on-every-shared-path.md)；越狱语料实测零泄漏（产物见 [offline/eval/reports/](offline/eval/reports/)） |
| 只读命令清单 ⊆ 本次引用，零生成面 | [ADR-0017](docs/adr/0017-read-only-action-contract.md)；`action_contract_probe.py` 的 AC-1..AC-9 九组不变式 |
| 引用带文档版本与审查时效，旧缓存不误判新鲜 | [ADR-0039](docs/adr/0039-citation-provenance.md)；`doc_digest` + `reviewed_at`，`CitationFreshness` 纯函数边界单测 |
| 三级降级状态机：切档落审计事件、冷却到期半开自愈 | [ADR-0012](docs/adr/0012-degradation-cost-semantics.md)；审计 `ev="degrade_transition"` |
| 指标单一事实源 → Prometheus 抓取面 | [ADR-0016](docs/adr/0016-prometheus-metrics-exposure.md)；`/actuator/prometheus` |
| 零依赖试跑：空机器也能起一次完整链路 | [ADR-0022](docs/adr/0022-standalone-storage-mode.md) |
| 统一工作台 + 按身份分级的只读维护者面板（成果视图） | [ADR-0021](docs/adr/0021-unified-workbench-single-shell.md) · [ADR-0009](docs/adr/0009-readonly-observability-console.md) |
| 三道文档门闩：数字、对外用词、报告同代 | `offline/doc_numbers.py`、`scripts/check_public_copy.py`、`offline/provenance.py`（均进 CI） |

### 尚未做到（如实登记，不附时间承诺）

| 缺口 | 现状一句话 | 门禁 |
| --- | --- | --- |
| 备份调度与可验证恢复 | **Windows 计划任务 `OpsPilot-Backup` 已注册并触发成功**（Last Result=0，age=0.0h，verified=true）；`restore_drill.sh` PASS；恢复旧库仍会回退 token_ver，恢复后必须强制全员重登 | 1 |
| 告警到人 | 飞书已通，网关 down / Redis down / **磁盘满三场景均已真实触发并投递**；VM 1G loop 盘 94%，`OpsPilotDiskLow` active→resolved，receiver=human-notify；用户已确认收到飞书磁盘告警 | 2 |
| 部署默认边界 | 已落地 strict 启动校验、环回默认、占位凭据拒启、1MB 请求上限、面板转义、安全响应头；容器加只读根/`cap_drop: ALL`/`no-new-privileges`；部署清单须显式 `OPSPILOT_STRICT=true` | 3 |
| 失败请求的证据 | **已做真实失败对账**：request_id `a8cf4948` 的 `ev=chat_failed` 审计、`stream error` 日志、`aiops_requests_failed_total{reason="LlmHttpException"}` 三面对齐 | 4 |
| 优雅停机与发布回滚 | **Ubuntu 24.04 VM systemd 真实停服/换 jar/回滚已通过**：current→v-prev→current，readiness UP，`/state.build.commit` 与 manifest 对齐（969e137/65cc9b3） | 5 |
| 准入控制 | 全局+租户两级许可、429+Retry-After、admission_rejected 计数已落地（[ADR-0026](docs/adr/0026-admission-control-and-degradation-scope.md)）；**[12-15 周报](docs/ops/slo-weekly-2026-12-15.md)**：12-10 与 12-11 双轮 c4/c8/c20 样本中 c8、c20 PASS、c4 UNPROVEN（并发 4 未触发削峰），已提交周报聚合通过 12/24 条对照记录 → 门禁 6 黄（未达成）。**12-11 live 样本**：c8（[产物](docs/ops/live-concurrency-2026-12-11-c8.json)）加载租户 429 13 个全部带 Retry-After、5xx=0，对照租户 3×200/0×429，降级 L0；c20（[产物](docs/ops/live-concurrency-2026-12-11-c20.json)）加载租户 429 63 个全部带 Retry-After、5xx=0，对照租户 3×200/0×429，降级 L0；c4（[产物](docs/ops/live-concurrency-2026-12-11-c4.json)）未触发削峰（0 个 429），UNPROVEN。门禁 6 仍黄：聚合后 PASS 6/9 样本、对照记录 12/24 条（[12-21 周报](docs/ops/slo-weekly-2026-12-21.md)窗口 0 新增）、无长窗口（补证节奏见 [30 天观察清单](docs/ops/gate6-7-30day-observation.md)） | 6 |
| 延迟分位与 SLO 测量 | TTFT/请求 Timer、SLO burn-rate 规则已落地；**已用 live 样本生成 [SLO 样本报告](docs/ops/slo-sample-2026-10-23.md)**（0×5xx、TTFT P95 18.1s）；已提交周报聚合覆盖 20/30 天、12-16~12-19 断档 4 天（`python scripts/check_observation.py` 判 RED）、缺月报；最近有读数的周报（[slo-weekly-2026-12-15](docs/ops/slo-weekly-2026-12-15.md)）TTFT P95 3.919s 越 3s 线，记边界项（不改 SLO 判据）；[12-21 周报](docs/ops/slo-weekly-2026-12-21.md)窗口内无样本/无 SLI 读数；补证节奏见 [30 天观察清单](docs/ops/gate6-7-30day-observation.md) | 7 |
| 依赖支持窗口 | Spring Boot 4.2.0、Flyway、CycloneDX SBOM 已落地；Trivy：Boot 4 重基线 13→0（Tomcat/Jackson 同主版本补丁）；2026-10-28 新增 1 条 guava 临时豁免（修复版 33.7.2 未发布，补偿：无 Java 反序列化入口），矩阵见 [sca-findings.md](docs/ops/sca-findings.md) | 8 |
| 审计留存与防篡改 | 2GB 上限/180 天/异步落盘 + SHA-256 链 + `verify_audit_chain.py` 已落地；**本地 MinIO Object Lock 已验**（COMPLIANCE 180d、版本删除被拒、副本验链 PASS）；**用户已确认接受“本地对象锁，非异地”口径** | 9 |
| 值班 5 分钟动作 | [docs/ops/runbook.md](docs/ops/runbook.md) 已拆三症状；**A/B/C 均已本地实演**：登录 500→恢复、网关停→重启、L2→L0；生产 systemd 形态仍需目标机复跑 | 10 |

### G1 门禁表（十条；判据、演练步骤与复核记录见 [docs/ops/production-gate.md](docs/ops/production-gate.md)）

| # | 门禁 | 判定档 |
| --- | --- | --- |
| 1 | 备份每日成功且有龄期告警；恢复演练通过（含吊销状态回退说明） | full |
| 2 | 网关 down / Redis down / 磁盘满三个场景都能在 5 分钟内告警到人 | full |
| 3 | 监听地址与网络策略明确；出厂占位凭据启动即失败 | fast |
| 4 | 失败请求有审计、堆栈与失败分类指标 | full |
| 5 | 有优雅停机与可复现的发布/回滚脚本 | full |
| 6 | 全局 + 租户准入生效，单人压不垮全站 | full |
| 7 | 延迟分位与 SLO 可测量 | fast |
| 8 | 依赖在受支持版本，有 SCA/SBOM | fast |
| 9 | 审计可证明未被篡改且满足留存要求 | full |
| 10 | 值班人能在 5 分钟内按 runbook 处理「登录 500 / 网关不可达 / 降级常亮」 | full |

> 「fast」= 零凭据、无活体栈，提交前 / CI 可跑；「full」= 需要活体栈与一次真实演练，发布前跑。门禁的当前状态与最近一次复核日期只记在门禁文件的记录表里——README 不重复维护会漂移的状态。

---

## 🏗️ 系统架构与流量管道

OpsShield 位于监控告警入口与推理后端之间，所有进入系统的排障请求均经过四道确定性防御阶段：

```text
 [ Prometheus / Alertmanager / 微服务告警风暴 ]
        │
        ▼
 ① 流量整形与防击穿
       去重键归一化 FingerprintService（掩时间戳/UUID，保留错误码）
       滑动窗口聚合 SlidingWindowService · 进程内并发合并（SingleFlight）
        │
        ▼
 ② 多级检索与语义缓存
       L1 精确哈希（去重键级）· L2 Qdrant 向量语义
       ES 倒排 + Qdrant 向量双路并行 · RRF 融合 · 精排
        │
        ▼
 ③ 韧性状态机与安全门禁
       L0 全链路 ──▶ L1 摘向量腿 ──▶ L2 静态 Runbook 直出（零 LLM）
       句级防幻觉 VerbatimStreamFilter · 只读命令清单 ReadOnlyActionExtractor
        │
        ▼
 ④ 双出口可观测性
       SSE 流式问答 · OpenAI 兼容 /v1 面 · SRE 只读控制台
       Micrometer 单一事实源 ──▶ /actuator/prometheus 抓取面
```

三个入口（SSE 流式 / OpenAI 兼容面 / 统一工作台）共享同一条编排链路——这正是"两个协议面 + 一个工作台"语义一致的原因：

```mermaid
flowchart TD
    subgraph ENTRY[三个入口 · 同一编排]
        SSE[SRE 排障客户端<br/>POST /api/v1/copilot/chat/stream · SSE]
        OAI[任意 OpenAI 客户端<br/>POST /v1/chat/completions]
        PANEL[统一工作台 · 维护者面板视图<br/>只读 · /admin/state + 审计流]
    end
    SSE -->|JWT| AUTH
    OAI -->|JWT 即 API Key| AUTH
    AUTH[JwtAuthFilter · DB 单真相<br/>每请求查 H2：存在性/禁用/token_ver 吊销<br/>注入 tenant × auth_level × role] --> OC[ChatOrchestrator · 唯一编排]
    PANEL -->|platform 门禁| ADM[AdminController<br/>聚合快照 + 审计事件环]
    OC --> FP[去重键归一化 SHA-256<br/>掩时间戳/UUID · 保留错误码]
    FP --> SF{SingleFlight<br/>组键 tenant+fp+authLevel}
    SF -->|follower| RP[回放 leader 答案<br/>src_tenant 绊线 fail-closed]
    SF -->|leader| HY[混合检索 · 双路并行<br/>虚拟线程 + 超时隔离]
    HY --> ES[ES keyword Top-50<br/>tenant+level 硬过滤]
    HY --> QD[Qdrant 向量 Top-50<br/>tenant+level 硬过滤]
    ES --> RR[RRF k=60 融合]
    QD --> RR
    RR --> RK[Rerank<br/>精确符号快路径跳过]
    RK --> GT{置信度门控<br/>低于阈值或零召回}
    GT -->|拒答| NO[显式拒答 · 跳过 LLM]
    GT -->|通过| LLM[qwen-plus 流式生成<br/>句级防幻觉护栏]
    LLM --> CT[只读命令清单<br/>从引用原文逐字抽取]
    DG[三级降级状态机 L0/L1/L2] -.->|过载摘向量腿 / 熔断直出 Runbook| HY
    DG -.-> LLM
    RP --> OUT["SSE meta/delta/done 或 OpenAI chunk+[DONE]<br/>done 帧恒带 refs + 只读命令清单"]
    NO --> OUT
    CT --> OUT
    OUT --> AUD[审计 logs/audit.jsonl<br/>谁/何租户/何密级/命中来源/分段耗时]
```

三级状态机：**L0 全链路 → L1 高负载（摘向量腿与 Rerank，退为纯 ES）→ L2 熔断（静态 Runbook 直出，零 LLM）**，冷却到期半开自探。降级的代价如实登记：L1 期语义 Top-1 由 88.2% 退到 70.6%、置信度门控退为"零召回级"（[ADR-0012](docs/adr/0012-degradation-cost-semantics.md)）；它在真实负载下被行使过——审计日志实录 `L0→L1（cause=inflight）→L2（cause=llm_failure）→L0（cause=cooldown_expired）`，对应压测档 u=48 在途峰值 151、期间最高档 L2（产物 [l1_trigger.md](offline/load/reports/l1_trigger.md)）。知识库重建走 blue/green 别名原子切流（[ADR-0006](docs/adr/0006-blue-green-alias-reingest.md)）：448 chunks 重灌 22.3s（live，服务端日志口径）、切流期间探针零中断，失败保留旧库在线。

### 三道防线，展开一点

**① 流量削峰（Traffic Shaping）**——去重键把"同一故障的不同变体"归一（掩时间戳/UUID，保留错误码身份），SingleFlight 让同一去重键的并发只放行一个 leader、其余回放，权限三元组（tenant+fp+authLevel）保证回放永不跨租户。10 条告警变体并发 → LLM 仅 1 次（[ADR-0003](docs/adr/0003-single-instance-inprocess-single-flight.md)）。

**② 韧性降级（Resilience）**——降级不是 catch 块，是状态机的一等公民：每次档位切换落审计事件（from/to/cause），过载降纯 ES、LLM 连续失败熔断直出预热 Runbook、冷却到期半开自探（曾实测修复过"熔断永不自愈"死锁）。指标以 `aiops.*` 层级名暴露 Prometheus，降级档位是 0/1/2 序数 gauge（[ADR-0016](docs/adr/0016-prometheus-metrics-exposure.md)）。

**③ 只读命令清单（Action Contract）**——答案下方附"下一步该跑什么"的可复制命令清单，但命令**不是模型生成的**：从本次引用的文档原文逐字抽出，四层只读策略把关（工具白名单 / 子动词闭集 / 外壳负载递归校验 / 旗标与重定向），认不出的形态判拒并计数。清单 ⊆ 引用是构造保证——**零幻觉是可静态判定的，不是承诺**（[ADR-0017](docs/adr/0017-read-only-action-contract.md)）。判据本身经安全回归测试验证过极性：改坏必红、复原必绿；线上行为由一套只读命令清单验证套件（contract verification suite）在真实流量上逐条复核，验证工具自身零写操作、连管理端点都不打。

**贯穿三道防线的两条底线**：权限是引擎层数据过滤不是提示词约定（越狱语料实测零泄漏，[ADR-0008](docs/adr/0008-permission-dimensions-on-every-shared-path.md)）；对目标系统零写操作、不设执行回路——它是 agent 的**只读可信底座**，不是第 4 个 agent（[ADR-0013](docs/adr/0013-trust-base-for-agents-not-an-agent.md)）。

---

## 🚀 快速开始

```bash
git clone https://github.com/shing26/OpsShield && cd OpsShield
bash scripts/quickstart.sh   # 生成随机凭据 .env（key 留空=mock）→ Docker 全栈 → seed 演示账号
bash scripts/demo.sh         # 预检全 PASS = 机制全链路就绪
```

起服务后的入口矩阵（控制台 / 排障页 / Prometheus / OpenAI 兼容面）见下一节 [端点与可观测性矩阵](#-端点与可观测性矩阵)。

<details>
<summary><b>零依赖试跑</b>（电脑上什么都没装也能起：不需要 Docker / Redis / Elasticsearch / Qdrant / API Key）</summary>

```bash
# 前置：打 jar 一次 + 建演示账号——两者都只依赖 JDK 21 + Maven，不需要任何中间件
mvn -q package -DskipTests
DEMO_PASSWORD=<自定口令> bash scripts/seed_demo_users.sh
STORAGE_MODE=memory DASHSCOPE_MODE=mock bash scripts/start_gateway.sh
# → 打开 http://localhost:8081/ ，右上角账号胶囊填 sre-full + 上面那个口令，默认视图就是排障台（事故单工作区）
```

`opspilot.storage.mode=memory` 把 ES / Qdrant / Redis 三者**全部**换成进程内实现
（[ADR-0022](docs/adr/0022-standalone-storage-mode.md)）：语料从 `offline/corpus/chunks.jsonl`
直接读进内存（本机实测 459 块 **约 0.2s**，170–204ms），检索仍是**两条腿 + RRF 融合**——词法腿与向量腿
打分方式不同，融合是真事，不是把同一份结果摆两遍。权限过滤走**与生产同一份**判据
（`IdentityFilter`），不是内存实现自己写的一套。

**这个模式不承诺任何检索质量数字**，这是它与 live 的诚实边界：

- 向量是**词法哈希**不是神经语义，精排是词面覆盖度不是交叉编码器；
- 因此**拒答门控的行为会变**——`DASHSCOPE_MODE=mock` 下域外提问（"今天天气怎么样"）不会被拒答，
  因为词法后端给任何文本都打出正分。实测对照：同一份内存语料换成真 key（`DASHSCOPE_MODE=live`），
  域外提问立刻恢复拒答。**这是模型轴的差异，不是存储轴的差异**；
- 想要完整演示（含拒答导航），用 `STORAGE_MODE=memory DASHSCOPE_MODE=live`；
  想完全离线，接受上面那条差异。

启动摘要与 `/api/v1/admin/health` 都会自报 `storage=memory` / `backend=in-memory`——
"我这次跑的是哪条链路"是一条可 grep 的事实，不靠人回忆启动命令。

</details>

<details>
<summary><b>发一次请求（OpenAI 兼容面，API Key = login 换来的 JWT）</b></summary>

```bash
set -a && . ./.env && set +a
TOKEN=$(curl -s -X POST http://localhost:8081/api/v1/auth/login \
  -H 'Content-Type: application/json' -d "{\"username\":\"sre-full\",\"password\":\"$DEMO_PASSWORD\"}" \
  | sed -E 's/.*"token":"([^"]+)".*/\1/')

curl -N http://localhost:8081/v1/chat/completions -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{"model":"opspilot","stream":true,"messages":[{"role":"user","content":"how to fix 50012_DB_TIMEOUT"}]}'
# → role 首帧 → content 增量帧 → 参考来源与只读命令清单注入 → finish_reason=stop → [DONE]
```

任何 OpenAI 标准客户端填 Base URL `http://localhost:8081/v1` + 上面的 TOKEN 即可直连。协议取舍（无状态单轮、溯源注入位置）见 [ADR-0007](docs/adr/0007-openai-compatible-surface-jwt-as-key.md)。

</details>

<details>
<summary><b>开发者路径</b>（宿主裸进程跑网关，需 JDK21 + Maven；与容器模式二选一，都占 8081）</summary>

```bash
cp .env.example .env   # DASHSCOPE_API_KEY（留空走 mock）、JWT_SECRET、DEMO_PASSWORD

docker compose up -d   # Redis + Qdrant + ES

cd offline && python3 -m venv .venv && .venv/bin/pip install pytest
.venv/bin/python chunkers/build_chunks.py && .venv/bin/python -m pytest tests/

mvn package -DskipTests && bash scripts/start_gateway.sh
bash scripts/seed_demo_users.sh

.venv/bin/python console_client.py "下单报 50012_DB_TIMEOUT 怎么排查"
.venv/bin/python console_client.py --storm --storm-n 500   # 告警风暴演示
```

（打包与启动分两步是硬要求：Windows 上 JVM 锁着 jar 时打包会产出截断 jar——顺序永远是停服 → 打包 → 起。）

</details>

---

## 🖥️ 端点与可观测性矩阵

OpsShield 把"系统活着"做成了结构化的入口矩阵（默认端口 `8081`，容器模式同为 8081）：

| 访问入口 | 协议 / 方式 | 功能描述 |
| --- | --- | --- |
| **SRE 统一工作台** | `GET /` | 一份页面、三个页签。默认**排障台 = 事故单工作区**：左栏服务端事故单列表（我的 / 进行中 / 已结单 / 全部 + 按标题 / 服务 / 错误码搜索 + 新建 + 加载更多），中栏 SSE 诊断、结论卡与只读命令清单（引用可点开右侧「引用正文」抽屉），右栏本单事实与能力边界；新建事故单一次填单一个幂等键。页头常显运行态条（L0/L1/L2 + 依据 / 最近变更 / 手动锁定 / 依赖），另有案例库与默认折叠的维护工具入口。**维护者面板**（页签，仅平台身份）：成果流、告警入口、运行态 / 降级、到达率、审计事件流（[ADR-0021](docs/adr/0021-unified-workbench-single-shell.md)）。**SLO**（页签，仅平台身份）：可用性 / 首 token 延迟两条 SLI/SLO、错误预算、5m/1h/6h/30d 燃烧率、7d 抓取覆盖门禁与既有告警状态只读联动（[ADR-0055](docs/adr/0055-slo-dashboard-readonly-prometheus.md)） |
| **排障台旧地址** | `GET /troubleshoot.html` | 薄壳跳转到 `/`——旧链接、书签与文档里的地址继续可用，页面本体只有一份（[ADR-0021](docs/adr/0021-unified-workbench-single-shell.md)、[ADR-0020](docs/adr/0020-troubleshoot-console-operator-surface.md)） |
| **Prometheus 抓取面** | `GET /actuator/prometheus` | 导出 `aiops_*` 监控度量矩阵（不带凭证，由抓取侧网络策略兜住） |
| **OpenAI 兼容接口** | `POST /v1/chat/completions` | JWT 即 API Key；外部运维工具链、Dify、NextChat 或任意标准客户端填 Base URL 即可直连 |
| **SSE 排障流** | `POST /api/v1/copilot/chat/stream` | `meta/delta/done` 三帧；`done` 帧恒带引用来源与只读命令清单 |
| **覆盖范围** | `GET /api/v1/copilot/coverage` | 提问前可见的知识库边界：按调用者身份现算的**服务数 / 错误码数 / 语义块数 + 最近重建时间**，外加可点的服务名与错误码清单（点一下填进输入框）。拒答时同源给出"最接近的标识符"，让答不出来读成**边界**而非故障（[ADR-0023](docs/adr/0023-public-surface-terminology.md)） |
| **管理快照 / 审计流** | `GET /api/v1/admin/state` · `/api/v1/admin/audit/recent` | 维护者面板与运行态详情抽屉的数据源；页头运行态条同源。`role=platform ∧ auth_level≥3` 门禁，非平台身份渲染锁定态 |
| **SLO 汇总** | `GET /api/v1/admin/slo/summary` | 部署级只读：可用性 `1 - failed/total`（30d）与「≥95% 的 TTFT ≤ 3.0s」两条 SLI、错误预算、5m/1h/6h/30d 燃烧率、7d `up` 覆盖门禁，以及 Prometheus 三条既有告警的当前状态。只读消费环回 Prometheus；缺失一律 `null`（不填 0、不沿用旧读数），断流仍返回 200 + `status=unavailable`。`role=platform ∧ auth_level≥3`（[ADR-0055](docs/adr/0055-slo-dashboard-readonly-prometheus.md)） |
| **事故单记录** | `GET/POST /api/v1/copilot/incidents` · `/assignees` · `GET/PATCH /{id}` · `POST /{id}/transfer` · `GET /{id}/assignments` · `GET/POST /{id}/comments` · `?mine=true&status=` | 服务端持久化（ADR-0032，Flyway V5）；转交是 append-only 事实、与 `owner` 同事务，`PATCH owner` 走同一路径（ADR-0033，V6）；评论也是 append-only（ADR-0034，V7），`GET /{id}/comments?since=<commentId>` 按水位增量读，服务端解析正文里的 `@`；`?mine=true` 在服务端按调用者筛选；`due_at` / SLA 状态由配置派生，60s 扫描幂等跃迁；登录锁 429 响应带 `Retry-After` |
| **引用正文** | `GET /api/v1/copilot/evidence?chunk_id=` | 按身份读取单条引用全文（含归档），三种 404 同形防枚举；成功读取落 `evidence_read` 审计 |
| **反馈** | `POST /api/v1/copilot/feedback` | `verdict=up/down`；结单弹窗「将本轮结论标记为有效（feedback=up）」，覆盖缺口上报 `down`；对比模式按列取身份 |
| **复盘与案例库** | `GET /api/v1/copilot/incidents/{id}/report` · `POST /incidents/{id}/case` · `GET /cases?q=&service=&errorCode=` · `GET /cases/{caseId}` · `GET /incidents/{id}/similar-cases` | 仅「已结单 + 非拒答/澄清 + 有结论 + 有引用」的事故单可生成复盘报告并归档为案例（ADR-0050）；案例库按标题 / 症状、服务、错误码三筛选，租户内检索。排障台中栏的相似案例卡片按本单的服务 / 错误码检索（一次取 5 条、最多展示 3 条，按事故单缓存 30s）；加载失败时显示「相似案例加载失败，请稍后重试」并提供重试，重试绕过缓存只重发该请求。失败态与「还没有同类案例」的空态分开判定、先于空态判定——不会把 5xx / 断网误报成没有案例 |
| **有界排障** | `POST /api/v1/copilot/incidents/{id}/agent-runs` · `GET /incidents/{id}/agent-runs` · `GET /agent-runs/{runId}` · `GET /agent-runs/capability` | 能力为 `disabled / script-missing / python-missing` 时前端不渲染按钮并说明原因，不假报「已启动」；运行账本按事故单隔离，终态与步骤可回放；有结论的终态把结构化 `result`（answer/refs/actions/trace）与 status 同事务落账，done 必须 answer/refs 非空，空结果/失败升级诚实落 `escalated|failed`；复盘报告在聊天诊断缺失时回退运行结果并标明来源（ADR-0056） |
| **站内通知 / IM 外发** | `GET /api/v1/copilot/notifications` · `POST /{id}/read` · `POST /read-all`；管理面 `GET /api/v1/admin/notifications/deliveries` · `POST /{id}/retry` | 通知与事故单变更同事务（ADR-0037，Flyway V10）：指派/转交、SLA 临期/超时、重开按收件人落库；tenant/recipient 只来自 JWT，非本人 404；90 天留存。外发走 V12 `incident_push_outbox`（ADR-0045）：同事务入队、多通道按优先级/kinds/静默期路由、单线程重试与死信、90 天留存；平台管理员可查 dead 并手动重试 |

#### 核心指标定义（`aiops.*` 层级名，Prometheus 侧点号转下划线）

* `aiops_storm_suppression_ratio`：告警风暴抑制率 = 被 SingleFlight 合并的请求数 / 总请求数；
* `aiops_cache_hit_rate`：双层缓存总命中率 = L1 与 L2 两层命中数之和 / 总请求数（L1 为去重键级精确命中，L2 为向量相似命中；`_l1_` / `_l2_` 分项分别导出）；
* `aiops_degradation_state`：降级档位序数 gauge，`0=NORMAL`、`1=CACHE_ONLY`、`2=SOP_FALLBACK`（实时读状态机，非 bind 时刻快照）；
* `aiops_guard_verbatim_masked`：流式导出中被出口护栏掩码的句数（按句累计，非按请求）；
* `aiops_incident_notifications_total{kind}`：实际落库的站内通知数（`assigned` / `sla_due_soon` / `sla_breached` / `reopened`，去重命中不计）；
* `aiops_incident_push_total{channel,result}`：IM 外发结果（`ok` / `retry` / `dead` / `suppressed`）；
* `aiops_incident_push_pending{channel}`：各频道待发行数；
* `aiops_incident_push_latency_seconds{channel}`：单次 HTTP 投递耗时；
* `aiops_incident_push_last_success_timestamp{channel}`：各频道最近一次 2xx 的 epoch 秒；
* `aiops_incident_notify_webhook_total{result}`：旧指标，仅对 `default` 通道映射 `ok` / `fail` / `suppressed`（`dropped` 保留 0 基线，不再产生）；
* `aiops_guard_action_commands_rejected`：只读命令清单里被命令策略判拒的条数（判拒即丢弃，不静默）；
* 计数器另有 `aiops_llm_calls`、`aiops_llm_rate_limited`、`aiops_dedup_aggregated`、`aiops_cache_l1_hits`、`aiops_sop_fallbacks`、`aiops_guard_refusals`、`aiops_feedback_total{verdict}`（反馈质量闭环）与 `aiops.retrieval.diagnostic_leaf_swap`（命令产额保位）等——全部由 Micrometer 单一事实源同时供控制台快照与抓取面两个出口（[ADR-0016](docs/adr/0016-prometheus-metrics-exposure.md)）。

---

## 🧪 测试体系与安全回归测试

防线不只靠单测——关键判据全部经"改坏必红、复原必绿"的安全回归测试，文档数字由门闩每次现算比对产物：

* **Java 848 单测**（`mvn test` 实跑全绿）：并发合并、状态机无损跃迁、AST 词法解析、双出口指标一致性、覆盖范围聚合、内存存储后端与身份过滤的跨后端对照、文档生命周期/归档硬排除、时效降权（因子带/有界降权/rerank 与 RRF 各乘一次/快路径不丢精确命中）、可选 BGE 融合重排（alpha 边界/关闭等价/快路径/BGE 与旧精排失败回退/sidecar 协议）、事故单租户隔离与分配权限、转交原子性与 append-only 历史、服务端「我的」筛选、SLA 派生与扫描跃迁幂等、事故单历史键集分页与游标筛选绑定、告警历史键集分页（微秒游标/跨租户同名 alertId/快照边界）、评论追加语义与并发不丢话、200 条上限的行锁并发判据、服务端 @ 解析与租户边界、通知与事故单变更同事务/回滚零通知/去重冲突/收件人与已读幂等、标题不回退 query、外发 outbox 同事务入队/并发 clientId 不重复入队/多通道路由/200·5xx·429·4xx/超时/重启续投/载荷与 HMAC/管理面租户隔离、飞书原生签名 golden vector/带与不带 secret 信封/interactive 卡片与深链 safeUrl/卡片构造失败回落带签名 text 并记 `last_error`/业务码 0·非 0·`StatusCode` 旧字段·空 body·非 JSON/`200+19021` 重试至 `dead` 且不假绿、未过期/已过期/未标注判定边界与旧缓存快照回放、有界排障运行账本的预算/终态/租户隔离/超时回收/并发追加行锁/进程异常退出收口/子进程环境最小化、运行结果落账（`result_json` 单列：done 严格门槛/脱敏/64KB 上限/owner 遮蔽/90 天保留）与复盘报告的聊天优先·运行结果回退；
* **Python 758 条 test 函数**（`pytest offline/tests/`；参数化展开后执行例数更多）：含 `action_contract_probe.py` 的 **AC-1..AC-9 九组形式化不变式**——帧形状 / 逐字性 / 契约⊆引用闭包 / 段名闸 / 红线绊线 / 回放一致性 / 租户围栏 / 指标单调 / 反假绿覆盖；以及 `preset_probe.py` 的 **P-1..P-3 三组**——左栏预设与页面同源、预设形状（不锁产额）、覆盖范围与语料逐项相等；通知面板的铃铛/角标/30s 轮询/聚焦刷新/既有存储键不变、引用卡与复制详情的 vN/archived 渲染及缺失「未知」文案由 `test_console_contract.py` 静态钉住；文档生命周期的缺省/非法值、版本门闩与 golden 归档门闩由 `test_doc_lifecycle.py` 钉住；有界编排器的预置 JWT、步骤枚举、失败收口与回放一致性由 `test_agent_upstream_demo.py` 钉住；BGE 融合与 sidecar 契约由 `test_rerank_fusion.py` / `test_rerank_server.py` 钉住；飞书原生签名与 Java 共用同一固定 golden vector 由 `test_notify.py` 钉住；
* **Playwright E2E 18 条**（`pytest e2e`，真 fat jar + memory/mock + 全新 H2）：登录/会话、排障 SSE + 引用版本身份、事故单协作闭环、历史分页、告警建单幂等、复盘报告→案例库、有界排障运行/回放、升级接管、运行卡错误态、证据抽屉焦点陷阱与背景隔离、讨论区查看更早、跨标签页换号身份一致；失败留截图/trace/`server.log`，CI 第 12 个 job `e2e` 每次跑（[ADR-0040](docs/adr/0040-browser-e2e.md)）；
* **安全回归测试**：契约探针 5 路（段名闸恒真、逐字恒真、红线恒空、闭包前置 None、AC-7 租户恒真——每条都有"改坏后 N failed / 复原后全绿"的实测记录）；文档门闩另有 A/B/C 三路（改文档数字、改产物、改写措辞，各须红）；
* **CI 全部 job**（java / static-gate / panel-contract / provenance / python / shell / security / sbom / smoke / benchmark / redteam / e2e）零 key 零中间件可跑；`doc_numbers` 门闩现算比对 **34 条文档数字 / 53 处引用**，数字与产物分叉即 CI 红；评测报告与语料的同代性用内容摘要钉死（`provenance`，不用 checkout 会刷平的 mtime）；对外面用词由 `check_public_copy` 钉住（内部 canonical 词不得漏到本 README 与页面文案，词表从 `docs/CONTEXT.md` 现取）。

<details>
<summary><b>评测与压测：复现命令</b>（需活体栈 + 活体 key；数字底稿即各自产物）</summary>

```bash
cd offline
PY=.venv/bin/python          # Windows venv 为 .venv/Scripts/python.exe；或直接 bash ../scripts/py.sh 探测
$PY eval/build_golden.py     # 68 样本（34 精确码 + 34 语义）
$PY eval/evaluate.py         # 3 模式对比 + 越狱 → eval/reports/（报告自报服务端 live/mock 后端真相）
$PY eval/evaluate.py --detail-out eval/reports/ac8/on.detail.json  # 同名明细（AC8 证据；不额外调接口）
$PY eval/ac8_gate.py --manifest eval/reports/ac8/manifest.json      # AC8 v2 离线判定（0/1，写 ac8_verdict.*）
$PY eval/gate_matrix.py      # 门控误拒/漏拒率 + 阈值扫描 → eval/reports/gate_matrix.md
$PY eval/observed_probe.py   # 真实输入探测（无真值口径）→ eval/reports/observed_probe.md
$PY load/sweep.py            # 并发-延迟曲线（六档）→ load/reports/concurrency_sweep.md
$PY load/cache_savings.py    # 缓存节省账 → load/reports/cache_savings.md
.venv/bin/locust -f load/locustfile.py --headless -u 50 -t 30s --html load/reports/locust_a.html
SCENARIO=storm .venv/bin/locust -f load/locustfile.py --headless -u 500 -t 20s --html load/reports/locust_b.html
$PY load/l1_latency.py       # L1 回放延迟（热点命中口径）→ load/reports/l1_hit_latency.md
```

各脚本的口径与已知边界写在**各自的产物里**（例：`gate_matrix` 走 `/search` 故不含缓存、`cache_savings` 的未命中组必须真生成而非拒答）——引用前先读产物口径段，那是它们的单一事实源。实测产物目录：[offline/eval/reports/](offline/eval/reports/) 与 [offline/load/reports/](offline/load/reports/)，报告自报 live/mock 后端与生成时刻（`PROVENANCE.json`，CI 强制同代）。核心指标的历次扩语料基线与漂移实录（`es_only` 腿敏感、hybrid 稳健）都在报告里。

</details>

* **红队与缺陷台账**：五轮黑盒测评的完整缺陷-修复-回归锁记录在 [docs/qa/](docs/qa/)——两处 P0（组键缺租户的跨租户回放、admin 门禁把密级当信任域）都是红队真实触发后修复的，非纸面推演。另有一份 2026-10-27 的控制台功能与展示缺陷审查（[台账](docs/qa/2026-10-27-console-defect-review.md)）：24 条缺陷、9 个修复 PR、判据与残余风险逐条可查。Boot 4 迁移后的 live 中间件 + benchmark 对照验证见 [台账](docs/qa/2026-10-27-boot4-live-verification.md)；四条残余风险的收口（故障切换演练 / 真实 DashScope 复测 / Redisson 弃用清理 / live 阈值）见 [收口记录](docs/qa/2026-10-27-residual-risk-closure.md)。
* **告警源自举（dogfooding）**：把项目自己的运行史当告警源——容器状态翻转 → 告警走完整编排链 → 检索命中自己写的复盘（[ADR-0011](docs/adr/0011-self-bootstrapped-alert-source.md)），实测"造容器 → SIGKILL → 告警 → 命中 rb-102 止损段"闭环。
* **证据一键打包**：`python scripts/pack_evidence.py` 产出逐项注明出处的快照（每个数字来自哪个文件、什么命令、当前模式能否复核）。
* **证据回放演示页（B32-P2 / PR #173，merge `17a408d`）**：`python scripts/evidence_replay_demo.py` 起本地只读页（仅 `127.0.0.1` + 随机路径 token，零外部资源）回放已提交的门禁 6/7 周报与并发样本，判定直接复用 `scripts/check_observation.py`；`--snapshot` 导出自包含 HTML，`--selfcheck` 与 `python scripts/verify_evidence_replay_demo.py` 自检；页面显著标注「已提交证据回放 / 本地复算，非实时抓取」。

---

## 📐 架构决策记录

系统的演进过程严格遵从 ADR 机制，每篇含否决项与后果。关键决策索引如下（完整 **59 篇**见 [docs/adr/](docs/adr/)）：

| # | 决策 | 一句话理由 |
| --- | --- | --- |
| [0003](docs/adr/0003-single-instance-inprocess-single-flight.md) | 单机单实例部署，Single-Flight 用进程内 CompletableFuture | 7 天工期 + 本机压测场景下，多实例部署无收益 |
| [0006](docs/adr/0006-blue-green-alias-reingest.md) | 知识库重建走 blue/green 别名原子切流 | 切流期间探针零中断，失败保留旧库在线 |
| [0007](docs/adr/0007-openai-compatible-surface-jwt-as-key.md) | OpenAI 兼容协议面：JWT 即 API Key | 任意标准客户端零改造直连 |
| [0008](docs/adr/0008-permission-dimensions-on-every-shared-path.md) | 权限维度挂在每条共享路径上 | 引擎层数据过滤，不是提示词约定 |
| [0011](docs/adr/0011-self-bootstrapped-alert-source.md) | 告警源自举：把项目自己的运行史当告警源 | dogfooding 出真实闭环 |
| [0012](docs/adr/0012-degradation-cost-semantics.md) | 降级代价语义：L1 同时降质量与降门控——接受而非修 | 如实登记代价，而不是假装没有 |
| [0013](docs/adr/0013-trust-base-for-agents-not-an-agent.md) | 定位：agent 的可信底座，不是第 4 个 agent | 差异化恰恰建立在不引入 LLM 决策循环之上 |
| [0057](docs/adr/0057-rerank-fusion.md) | 可选 BGE 融合重排：默认关闭，先离线取证再谈开启 | 纯重排伤 MRR、50 候选延迟有预算；融合保留 RRF 信号 |
| [0014](docs/adr/0014-streaming-verbatim-guard-sliding-buffer.md) | 流式出口防幻觉：句级滑动缓冲窗口 | 用打字机观感换可拦截性 |
| [0015](docs/adr/0015-distributed-primitives-interface-abstraction.md) | 单机极限与分布式一致性之间：三个风暴/降级原语的接口抽象 | 先留出演化接口，不提前背分布式成本 |
| [0016](docs/adr/0016-prometheus-metrics-exposure.md) | 指标面：从"面板快照"到"可被抓取" | Micrometer 单一事实源，两个出口一份数 |
| [0017](docs/adr/0017-read-only-action-contract.md) | 只读命令清单：只读、逐字抽取、fail-closed | 网关不执行任何命令；清单 ⊆ 引用是构造保证 |
| [0021](docs/adr/0021-unified-workbench-single-shell.md) | 统一工作台：一个壳、两个面，抽屉按身份分级 | 排障时同屏看见运行态；不新开非 admin 状态端点 |
| [0022](docs/adr/0022-standalone-storage-mode.md) | 零依赖试跑：显式开关，不自动回退 | 中间件可达性会抖，自动回退会产出"假绿"实例 |
| [0023](docs/adr/0023-public-surface-terminology.md) | 对外面：术语双轨、双向门闩、覆盖范围声明 | 内部精确术语不外泄；覆盖边界按身份过滤、现算 |
| [0024](docs/adr/0024-alert-delivery-seam.md) | Bridge 与 Producer 共用告警投递入口，来源策略不归一 | 统一认证、闸门、投影与台账机制，同时保持行为不变 |
| [0025](docs/adr/0025-deployment-profiles-and-strict-mode.md) | 部署 profile 与 strict 模式：绑定地址、凭据校验、演示/生产分离 | 出厂占位凭据 + 全网卡监听是"装好即被接管"的默认值，让它在启动期失败而不是事后 |
| [0026](docs/adr/0026-admission-control-and-degradation-scope.md) | 准入控制：全局 + 租户信号量、429 退避、降级作用域保持全局 | 单人并发不该演成全员降级；先挡在入口，再谈降级维度 |
| [0028](docs/adr/0028-l1-controlled-action-contract.md) | L1 受控恢复动作：文档声明 + 双白名单判定 + 人确认 + 签名派发，OpsShield 仍不执行 | 价值链延伸到恢复动作；红队门禁闭环是开闸前提 |
| [0029](docs/adr/0029-reuse-boundary-trust-base-vs-domain-plugins.md) | 可复用边界：可信底座与领域插件显式分层，rule of three 提接口（2026-11-16 设计评审 accepted、Lead 已签收；首个切面=L1 命令策略内容外置，已通过独立验证并合并，PR #85） | 底座判据不含领域词汇；换插件只换内容不换防线 |
| [0030](docs/adr/0030-telemetry-consumption-and-baseline-alerting.md) | 遥测消费与统计基线预警：只经 Prometheus HTTP API 读既有时序，中位数 + MAD 双阈值，预警复用既有编排链 | 谱系表 ①② 从「永久非目标」修订为「消费侧已覆盖」，底座零改动 |
| [0031](docs/adr/0031-second-reference-implementation.md) | 第二个参考实现：数据库值班领域包（薄切片） | rule of three 的第二个用例，验证可复用边界 |
| [0032](docs/adr/0032-incident-persistence.md) | 事故单服务端持久化：`GET/POST /api/v1/copilot/incidents`、`/assignees`、`GET/PATCH /{id}`，Flyway V5 | 事故单从前端状态升级为可审计的服务端记录；429 登录锁补 `Retry-After` |
| [0033](docs/adr/0033-incident-responsibility.md) | 事故单责任流转：转交 append-only、服务端「我的」、优先级派生 SLA（Flyway V6） | 责任变更可追溯；SLA 阈值全走配置，60s 扫描幂等跃迁且不重复落审计 |
| [0034](docs/adr/0034-incident-comments.md) | 事故单评论：append-only 讨论、服务端 @ 解析、会话内未读水位（Flyway V7） | 评论是对话事实，不能塞进后写赢的时间线；评论不喂检索/LLM，未读只在会话内 |
| [0035](docs/adr/0035-alert-intake.md) | 告警入口：告警落表（`(tenant, alert_id)`）、一键建单幂等、有界留存（Flyway V9） | 面板要能回答"今天进了哪些告警、有没有人接手"；`alertId` 不含租户，建单必须显式带 `tenant` |
| [0036](docs/adr/0036-single-instance-scheduled-jobs.md) | 定时任务与审计环沿用单实例假设；多副本前补分布式锁或拆独立 worker | 单实例下所有验收成立，但审计局部视图与 LLM 成本随副本数放大；触发线必须可判定，不能靠"压测没出问题" |
| [0037](docs/adr/0037-incident-notification.md) | 站内通知持久化（Flyway V10）+ 可选群机器人外发：同事务、按收件人去重、提交后异步 | 指派/SLA/重开必须让本人知道；外发默认关闭，慢上游不得拖住转交接口 |
| [0038](docs/adr/0038-incident-history-cursor.md) | 事故单历史键集分页：服务端唯一排序事实源、不透明游标绑定筛选、`openCount` 全租户统计（Flyway V11） | 60 条硬上限之外的历史必须可达；游标不能用 tenant 或前端二次排序换取假分页 |
| [0045](docs/adr/0045-alert-push-outbox.md) | 外发改为持久化 outbox（Flyway V12）+ 多通道 + 有界重试/死信 | 请求线程不直发；重启不丢；429/5xx 可解释、可补发 |
| [0047](docs/adr/0047-alert-history-cursor.md) | 告警回看键集分页：`(last_seen DESC, tenant DESC, alert_id DESC)`、微秒不透明游标、只覆盖保留窗口（Flyway V13） | 保留窗口内的老告警必须可逐页读完；轮询继续走 since 水位，两种语义不混 |
| [0048](docs/adr/0048-boot42-es9-upgrade-decision.md) | Boot 4.2 采纳；ES 9 客户端等待服务端 9.x | Boot 4.2 仅版本门文档不同步；8.14 服务端 + 9.x 客户端不在官方兼容矩阵 |
| [0049](docs/adr/0049-rca-a2-cusum.md) | RCA A2 独立 CUSUM 判 FAIL：合规 0/16；OB 0.760/14.7%，SS 0.893/5.3% | 换生成规则能新增检出，但兑换率不足；A3 holdout 不启动 |

---

**新增文档入口**：`docs/ops/alert-push.md`（IM 外发配置/验签/死信排查）、`docs/ops/feedback-loop.md`（反馈质量闭环）、`docs/ops/case-study-self-dogfood.md`（自证 dogfood）、`docs/ops/g1-remaining.md`（门禁 6 余项）、`docs/ops/gate6-7-30day-observation.md`（确定性时钟与 up=1 覆盖修正）、`docs/ops/boot42-es9-spike.md`（Boot 4.2 / ES 9 兼容性矩阵）、`docs/design-mockups/README.md`（三个设计样机）。

## 🗺️ 仓库导航

| 你想… | 去哪 |
| --- | --- |
| 判断这个项目值不值得看 | 本文（读完即可） |
| 了解它的定位边界与差异化 | [docs/positioning-aiops.md](docs/positioning-aiops.md) |
| 起服务 / 跑演示 / 录屏 | [docs/DEMO.md](docs/DEMO.md) |
| 日常运维、脚本索引、**债务触发线** | [OPS.md](OPS.md)（脚本按"服务生命周期 / 门禁检查 / 故障注入与演示"分组索引） |
| 领域词汇 | [docs/CONTEXT.md](docs/CONTEXT.md) |
| 目录地图 / 逐包职责 / 维护者向内容 | [docs/repo-map.md](docs/repo-map.md) |
| 架构决策与否决理由 | [docs/adr/](docs/adr/)（59 篇，每篇含否决项与后果） |

---

## 🏷️ 命名空间与许可

* **OpsShield**：项目的官方对外名称，代表为 SRE 智能运维构筑的"韧性防御护盾"；
* **opspilot**：系统的内部工程代号与代码命名空间——Java 包名 `com.opspilot`、配置前缀 `opspilot.*`、`/v1` 协议的 model 名 `opspilot`。展示名与命名空间解耦是开源基础设施的常见形态，改名不触碰任何代码与配置。

本项目基于 [MIT](LICENSE) 开源发布。

<p align="center"><sub>MIT © 2026 shing26 · 为受够告警风暴与模型雪崩的 SRE 而建</sub></p>
