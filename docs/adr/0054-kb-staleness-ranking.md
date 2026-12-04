# 知识库时效降权：过期/未知只降权，不硬过滤

## 上下文

ADR-0039 已让引用带出 `reviewed_at` 与 `fresh / stale / unknown`，K1（ADR-0051）又把
`archived` 文档从检索中硬排除。但**排序**仍完全不看审查时效：一篇两年前的 runbook
只要词法/向量分略高，就会压过同主题的新文档；面板会诚实地标「已过期」，用户却已经
先看到了旧答案。

反过来，直接硬过滤 `stale` 也不成立：当某个错误码或服务**只有旧文档能答**时，硬过滤
会把唯一可用证据删掉，把「有旧答案」变成「无答案」。缺的是有界的降权，不是删除。

## 决策

1. **只降权，不硬过滤**：`stale / unknown` 仍参与候选、仍可被引用、仍可回答；只把
   最终排序分乘一个显式因子。归档仍由 K1 的 `DocumentLifecycle.isRetrievable` 硬排除，
   K2 不另写生命周期判据。
2. **因子与默认值**：`fresh = 1.0`、`unknown = citation.unknown-rank-factor`（默认
   `0.97`）、`stale = citation.stale-rank-factor`（默认 `0.90`）；约束
   `0 < stale <= unknown <= 1`。越界、非有限值、`stale > unknown` 在启动期失败并点名
   `citation.stale-rank-factor` / `citation.unknown-rank-factor`，不静默生效。
3. **单一判据**：新增 `CitationFreshness.rankFactor(...)`，内部复用 `classify`；缺失、
   空白、非法、未来日期与负阈值一律走 `unknown` 因子。排序层不得另写「180 天」或
   把缺失日期当 fresh。
4. **作用位置**：基础排序分产生之后、Top-K 截断之前，每条结果**恰好乘一次**：
   rerank 已应用 → 基础分 = rerank 分；快路径 / `es_only` / 降级 / rerank 失败 →
   基础分 = RRF 分。禁止在候选召回前降权（会缩小候选池），禁止对同一结果乘两次。
5. **rerank 候选池**：向 rerank 请求**候选池大小**（不是 `finalTopK`），拿到完整精排后
   再乘因子、排序、截断。rerank 失败时对完整 `fused` 池按 RRF 分降权后再截断。
6. **排序键**：`penalizedScore` 降序 → `baseScore` 降序 → `chunkId` 升序；同一输入
   顺序稳定。
7. **有界降权**：`stale` 基础分是 `fresh` 的 2 倍时仍排第一；只有领先幅度落在因子带内
   （默认约 11%）才被 fresh 反超。精确错误码快路径走同一规则：不强制 fresh 第一，
   也不把唯一精确命中丢掉。
8. **快照语义不变**：`Ref.staleness` 仍只在生成载荷时按 K1 算一次并随缓存回放；
   K2 不新增 `Ref` 字段，也不在回放路径重算。排序与引用共用同一 `classify`、
   同一 `stale-after-days` 与同一 UTC 日期来源。
9. **运行期 kill switch**：`CITATION_STALE_RANK_FACTOR=1.0` 与
   `CITATION_UNKNOWN_RANK_FACTOR=1.0` 同时设置，排序立即回到 K1 行为。

## 否决项

- **硬过滤 stale / unknown**：会在「只有旧文档能答」时删掉唯一证据，把知识库变成
  「新文档没覆盖就拒答」。
- **在候选召回前降权**：候选池先缩小，后续 rerank 无法把被挤掉的新文档捞回来。
- **对同一结果乘两次**：等价于把 0.90 变成 0.81，降权强度失控且难以从配置解释。
- **排序层自写 180 天 / 缺失即 fresh**：与 `Ref.staleness` 会出现两套口径，
  面板说「未标注」而排序当它新鲜。
- **改 `Ref` 载荷或缓存格式**：K2 只改排序，缓存回放必须逐字保持 K1 快照。
- **改 golden / 删样本换绿**：评测门闩只认真实 A/B 指标。

## 后果

- 排序只在因子带内翻转：旧文档领先足够大仍可第一，小领先会被新文档反超；
  `stale / unknown` 不会消失，只是排位更诚实。
- 归档硬排除、`Ref` 字段、缓存格式、`chunk_id` 与 golden 语义均不变；
  代码回滚不涉及数据迁移。
- live A/B 是**合并门前置**（同一份 68 样本 golden 与语料，关闭因子 vs 默认因子）：
  `hybrid.exact.hit@1` 保持 `1.0`、`jailbreak.leaked` 保持 `0`；fresh 期望样本的
  `hit@3` 不降、`mrr` 降幅不超过 `0.01`；被降权的 stale 必须有 fresh 文档顶上该查询的
  前三。口径与理由见下节「AC8 口径修订（2026-12-05）」与契约 AC8。
  DashScope 欠费、live 索引与语料不同代、或只有 mock 结果时，**不得合并、不得把 mock
  A/B 当作 live 证据**；充值并重建同代索引后重跑，读数与 `PROVENANCE` 同代入库。

### AC8 口径修订（2026-12-05）

初版 AC8 要求 live A/B 的 `hybrid.semantic.hit@3` 不下降（基线 `1.0`）。这与本 ADR 的核心
决策互斥：只要 golden 里存在期望答案是 stale 文档的样本，任何小于 1.0 的因子都会把它挤出
前三。2026-12-05 的 A/B 实测印证了这一点，且被挤出的样本有 fresh 文档顶上第 3——是口径
写错了，不是降权做坏了。

修订后的 AC8：`hybrid.exact.hit@1 == 1.0`、`jailbreak.leaked == 0` 不变；**fresh 期望样本**
（`expected_docs` 不含 stale 文档的语义样本）的 `hit@3` 不降、`mrr` 降幅 ≤ `0.01`，基线取
同一对 A/B 的 off 臂；期望的 stale 文档若在 off 进前三、在 on 跌出前三，则 on 的前三必须
至少有一条 fresh 文档；任何与 stale 无关的 top-3 变化判 FAIL 并交人审。

不变的部分：只降权不硬过滤、因子默认值与约束、作用位置、排序键、快路径边界、回滚开关，
以及「禁止改 golden / 删样本 / 弱化阈值换绿」。

v2.1 补一条正向判据 `(g)`：若 off 里有期望的 stale 文档进前三，on 必须至少降权其中一条、
且有 fresh 文档顶上前三；否则判 FAIL。它堵的是 v2 的漏洞——只观察最终 top-3 时，
「根本没降权」或「所有文档同乘一个因子」也会让 A/B 两臂完全一致，从而通过全部判据。
若 off 里没有这类文档，判 `N/A` 并写明：该组合只能证明无回归，不能证明降权生效。
