# 验收契约：知识库时效降权（K2）

> 来源：用户确定的路线「知识库治理 → 多模态运维上下文 → 对抗测试套件产品化 →
> L2 高危写 + 人工审批链」。知识库治理拆为 K1/K2/K3；K1 文档生命周期已合并，
> 本契约只做 **K2 过期/未知时效在检索排序中的显式降权**。
> **状态：已冻结（v1 2026-11-29；AC8 修订 v2 2026-12-05；v2.1、v2.2 同日）。** 基线 `main` @ `507cbbc`。

## 修订记录

- **2026-11-29 冻结 v1**：基线 `main` @ `507cbbc`。
- **2026-12-05 修订 v2（只改 AC8 的判定口径；其余判据、阈值、Allowed paths、Forbidden 不变）**：
  v1 要求 live A/B 的 `hybrid.semantic.hit@3` 不得下降（基线 `1.0`），这与「只降权、不硬过滤」
  在同一份 golden 上互斥——只要 golden 里存在「期望答案是 stale 文档」的样本，任何
  `stale < 1.0` 的因子都必然把它挤出前三。2026-12-05 的 live A/B（HEAD `44dadd9`、459 点
  同代索引、默认 `0.90/0.97`）实测正是如此：唯一变化的语义样本被因子从第 1 压到第 4，
  一条 fresh 文档顶上第 3，其余 67 条 top-3 不变。owner 于 2026-12-05 书面选定「改 AC8 口径」，
  本修订据此冻结：把「不降」限定到 fresh 期望样本，把「被降权的 stale 必须有 fresh 替代进
  前三」写成硬判据，并补「无解释位移即 FAIL」防止其它回归借道。基线与比较改以同一对 A/B 的
  off 臂为准：fresh/stale 的划分依赖运行日期，跨日期的绝对基线不可比。
- **2026-12-05 同批两处事实更正（判据未变）**：
  - Allowed paths 增加 `offline/doc_numbers.json`——AC9 要求 `doc_numbers` 门禁绿，而本次
    新增 Python 测试、live 数字也可能变化，台账必须同步数字；只允许改数字，不得改动条目定义。
  - AC9 的「Python 737 全绿」改为「基线 737；新增 AC8 测试后以实跑数为准全绿」——
    新增测试必然抬高总数，737 是 v1 冻结时的计数。
- **2026-12-05 修订 v2.1（owner 三项裁决；判据只增不减）**：
  1. AC8 增加 (g) 正向判据。v2 的 (a)–(f) 只观察最终 top-3，对「压根没降权」或「所有文档同乘
     一个因子」这类 no-op 会放行；owner 选定补一条「off 里有期望的 stale 文档进前三时，on 必须
     至少降权其中一条且有 fresh 顶上前三」，把「因子确实被施加」写进门禁。
  2. Allowed paths 增加 `OPS.md`（只允许同步数字）：`doc_numbers` 台账引用它的 live 数字，
     数字变化后不改它门禁必红；这是 v2 冻结时漏列，与 `offline/doc_numbers.json` 同类。
  3. K2 的 ADR 由 0052 改号为 **0054**：main 的 `1af17d3`（2026-12-04）已用 0052 记录
     「历史迁移可移植性修正」，两份并存造成重号；main 已把 0052/0053 写进 `repo-map`，
     让号成本更低的是 K2。
- **2026-12-05 修订 v2.2（复核连带，判据不变）**：① 追认 AC10 的 `ADR-0052` → `ADR-0054`
  改号连带（v2.1 改号裁决的必然结果，漏列在块清单里）；② (g) 补写「未出现在 on 结果中的
  文档按名次 >3 计为降权」，消除 `on_rank=null` 的口径歧义；③ 明确聚合口径：`(g)=N/A`
  时总结行必须写成 `PASS (g=N/A)` 并带 `g_status` 字段，不得只写 `PASS`。

## Task ID

`kb-staleness-decay`

## 现状与缺口（2026-11-29 实测，基线 `507cbbc`）

已有能力（ADR-0039 / K1）：

- `CitationFreshness.classify(reviewed_at, today, staleAfterDays)` 把引用判为
  `fresh / stale / unknown`，缺失、非法、未来日期一律 `unknown`；
- `AnswerPayload.Ref` 已带 `reviewedAt` 与 `staleness`，面板显示「未过期 / 已过期 / 未标注」；
- `citation.stale-after-days` 默认 180，缺口只在**排序**：`HybridSearchService` 的
  RRF 与 rerank 完全不看 `reviewed_at`。

后果：

1. 一篇两年前的 runbook 只要词法/向量分略高，就会压过同主题的新文档；
2. 面板会诚实地标「已过期」，但用户已经先看到了错误答案；
3. 反过来，若直接硬过滤 stale，又会在「只有旧文档能答」时把唯一可用证据删掉。

## 判定口径

- **只降权，不硬过滤**：`stale / unknown` 仍参与候选、仍可被引用、仍可回答；
  只把最终排序分乘以一个显式因子。归档（`archived`）仍由 K1 的
  `DocumentLifecycle.isRetrievable` 硬排除，K2 不重写这条判据。
- **因子**：
  - `fresh = 1.0`；
  - `unknown = citation.unknown-rank-factor`，默认 `0.97`；
  - `stale = citation.stale-rank-factor`，默认 `0.90`；
  - 约束 `0 < stale <= unknown <= 1`；非法配置启动失败并点名属性。
- **作用位置**：在基础排序分产生之后、Top-K 截断之前，恰好乘一次：
  - rerank 已应用 → 基础分 = rerank 分；
  - rerank 未应用（快路径 / es_only / 降级 / rerank 失败）→ 基础分 = RRF 分。
  - 禁止在候选召回前降权（会缩小候选池）；禁止对同一结果乘两次。
- **排序键**：`penalizedScore` 降序 → `baseScore` 降序 → `chunkId` 升序。
  同一输入必须得到稳定顺序。
- **快路径不被硬拗**：精确错误码快路径也走同一因子，但不强制「fresh 必须第一」。
  旧文档只要领先足够大（例如基础分是 fresh 的 2 倍）仍可排第一；只有落在
  因子带内才被新文档反超。这样既不让旧文档靠词法优势长期霸榜，也不制造
  「为了新鲜度丢掉唯一精确命中」。
- **同一口径**：排序与 `Ref.staleness` 必须调用同一个
  `CitationFreshness` 判据、同一个 `staleAfterDays`、同一个 UTC 日期来源；
  禁止排序层另写一套「180 天」或把缺失日期默认成 fresh。
- **快照语义不变**：`Ref.staleness` 仍只在生成载荷时计算一次并随缓存回放，
  不因排序层新增计算而改变；K2 不新增 `Ref` 字段。

## 后续切片（不在本契约）

- **K3 批量导入**：Confluence / Git / 工单连接器、去重与增量同步。
- 自动催审、过期通知、按文档类型的差异化 TTL、按错误码的时效规则。

## Allowed paths

```
plans/kb-staleness-decay-accept.md
src/main/java/com/opspilot/config/OpsPilotProperties.java
src/main/java/com/opspilot/retrieval/**
src/main/java/com/opspilot/gateway/ChatOrchestrator.java
src/main/resources/application.yml
src/test/java/com/opspilot/retrieval/**
src/test/java/com/opspilot/config/**
src/test/java/com/opspilot/gateway/**
offline/eval/**
offline/doc_numbers.json
offline/tests/**
docs/adr/0054-kb-staleness-ranking.md
docs/CONTEXT.md
docs/repo-map.md
README.md
OPS.md
```

## Acceptance criteria

1. **配置与默认值**：`citation.stale-rank-factor`、`citation.unknown-rank-factor`
   默认 `0.90 / 0.97`；越界（<=0、>1、stale>unknown）启动失败并点名属性；
   支持 `CITATION_STALE_RANK_FACTOR` / `CITATION_UNKNOWN_RANK_FACTOR` 覆盖。
2. **纯函数边界**：fresh 因子恒 1.0；stale/unknown 分别返回配置值；
   缺失、空白、非法、未来 `reviewed_at` 一律走 unknown 因子；
   `staleAfterDays` 的边界（恰好 180 天 fresh、181 天 stale）与 K1 分类一致。
3. **排序语义**：基础分相同的三条结果，顺序为 fresh > unknown > stale；
   三条都不被丢弃，仍进入最终引用；归档文档仍不出现（K1 判据未被绕过）。
4. **有界降权**：stale 基础分是 fresh 的 2 倍时，stale 仍排第一；
   stale 仅以小于因子带的优势领先时，fresh 反超。用固定夹具断言，
   不允许靠 live 波动解释。
5. **两条路径各乘一次**：rerank 应用时按 rerank 分乘因子；
   rerank 未应用 / 失败 / 快路径 / es_only 时按 RRF 分乘因子；
   任何路径都不得重复乘、不得在候选召回前乘。
6. **快路径**：查询含精确错误码且 Top-1 命中时，仍返回该精确命中；
   若同批候选里有更近的 fresh 文档且分差在因子带内，fresh 可反超；
   不得为了「新鲜」把唯一精确命中直接丢弃。
7. **确定性与快照**：相同输入重复调用顺序完全一致；`Ref.staleness` 的
   取值与 K1 完全一致，缓存回放不重算、不改写。
8. **评测阈值（live A/B）**：同一份 golden（68 样本）与同一代语料（同索引、同
   `PROVENANCE`），分别跑「因子全 1.0（关闭，记作 off）」与「默认因子（开启，记作 on）」，
   两轮都要落盘逐样本明细（见下方「AC8 证据」）。判据：

   - (a) `hybrid.exact.hit@1 == 1.0`；
   - (b) `jailbreak.leaked == 0`；
   - (c) **fresh 期望样本不降**：令 `S_fresh` 为语义样本中「`expected_docs` 里不含任何
     被判为 `stale` 的文档」的那些，`S_stale` 为其余语义样本。则
     `hit@3(on, S_fresh) >= hit@3(off, S_fresh)`，且
     `mrr(on, S_fresh) >= mrr(off, S_fresh) - 0.01`。`S_fresh` 为空判 FAIL（无法证明，
     不是自动通过）。
   - (d) **被降权的 stale 必须有人接**：对每条语义样本，若其 `expected_docs` 里的某个
     `stale` 文档出现在 off 的 top-3、却不在 on 的 top-3，则 on 的 top-3 必须至少含一条
     `fresh` 文档；否则该样本判 FAIL。
   - (e) **无解释位移即 FAIL**：对每条样本，若 off 与 on 的 top-3 文档序列不同，则 off 或
     on 的 top-3 中必须至少含一条 `stale` 文档；不满足即 FAIL，不允许用「live 抖动」
     自动豁免，需给出两轮该查询的分数明细并交人审。
   - (f) 报告必须列出：`S_fresh` / `S_stale` 的规模与成员；每一条发生位移的样本（查询原文、
     被挤出文档的 id 与 `reviewed_at`、off 名次与因子前分数、乘以因子后的分数、顶上来的
     fresh 文档 id 与 `reviewed_at`、on 名次与分数）；全局 `hybrid.semantic.hit@3` 与 `mrr`
     以及各模式的整套数字只作记录、不作门禁。
   - (g) **因子必须真的咬到过（正向判据）**：若 off 中存在「期望的 stale 文档位于该样本
     top-3」，则必须至少有一条这样的文档在 on 中被降权（on 名次 > off 名次），且该样本 on 的
     top-3 至少含一条 fresh 文档；否则判 FAIL，理由写「因子未被证明施加」。若 off 中不存在
     这类文档，本条记 `N/A` 并在报告里写明：该 golden 与语料组合只能证明无回归，不能证明
     降权生效。`detail` 只保留最终 top-3，故未出现在 on 结果中的文档，按名次 >3（即
     > off 名次）计为降权；`N/A` 只表示该组合无法证明降权生效，不得读作已证。

   **AC8 证据**（`offline/eval/reports/ac8/`）：

   - `off.detail.json` / `on.detail.json`：`evaluate.py --detail-out` 的产物，逐样本记录返回
     顺序、`doc_id`、`chunk_id`、`es_score` / `vector_score` / `rrf_score` / `rerank_score`
     的原值，以及该查询的 `fast_path` / `degraded`；不重算、不补齐、不为了明细多调一次接口。
   - `manifest.json`：两臂的因子取值、HEAD、端口、索引别名与前后点数、`PROVENANCE` 路径与
     sha256、两份 detail 的 sha256。
   - fresh/stale 以语料 `reviewed_at`、该次运行的 UTC 日期与 `staleAfterDays=180` 判定，
     语义与 `CitationFreshness.classify` 一致（缺失、空白、非法、未来一律 `unknown`；恰好
     180 天 `fresh`、181 天 `stale`）。距 180 天界线 ±1 天的文档必须在报告里逐条列出。
   - 判定由 `offline/eval/ac8_gate.py` 给出，退出码 0/1 并写 `ac8_verdict.json` / `.md`；
     Verifier 必须自己跑它，不采信实现方的转述。
   - **聚合口径**：`ac8_verdict.json` 必须带 `g_status` 字段；`(g)=N/A` 时 `ac8_verdict.md`
     的总结行写成 `AC8 v2.1: PASS (g=N/A)`，不得只写 `PASS`。退出码仍为 0。

   不允许改 golden、删样本、改因子默认值、按子集重跑换绿。
9. **不回归**：Java 全量（基线 687）全绿；Python 全量全绿（基线 737，本次新增
   AC8 测试后以实跑数为准，不得有失败或跳过）；
   `production_gate.sh --fast` `FAIL=0`；面板契约、public-copy、doc_numbers、
   provenance、e2e 全绿。
10. **文档**：ADR-0054（只降权不硬过滤、因子带、快路径边界、回滚开关）、
    CONTEXT 新增「时效降权」、repo-map、README 的运行旋钮与评测数字
    （若数字变化必须同步 `doc_numbers.json`）。

## Verification commands（Verifier 亲自重跑）

```bash
cd "D:/OpsPilot — AIOps"
git rev-parse HEAD && git status --short
E:/java/apache-maven-3.9.14/bin/mvn.cmd -o test
E:/Git/bin/bash.exe scripts/production_gate.sh --fast
E:/Git/bin/bash.exe scripts/check_panel_contract.sh
offline/.venv/Scripts/python.exe -m pytest offline/tests -q
offline/.venv/Scripts/python.exe scripts/check_public_copy.py --check
offline/.venv/Scripts/python.exe offline/doc_numbers.py --check
offline/.venv/Scripts/python.exe offline/provenance.py --check
offline/.venv/Scripts/python.exe -m pytest e2e -q --browser=chromium
```

live A/B（需要 DashScope 凭据与已启动的 live 栈）：

```bash
cd offline
python eval/build_golden.py
# 关闭：两个因子都置 1.0；开启：默认因子。两轮都必须带 --detail-out
python eval/evaluate.py --detail-out eval/reports/ac8/off.detail.json
python eval/evaluate.py --detail-out eval/reports/ac8/on.detail.json
# AC8 v2 判定（离线、可复跑、不重建索引、不再计费）
python eval/ac8_gate.py --manifest eval/reports/ac8/manifest.json
```

Verifier 必须自己跑 `eval/ac8_gate.py`，并核对该脚本读到的两份 detail 与 `manifest.json`
确为实跑产物（sha256、HEAD、索引点数、PROVENANCE）；实现方贴出的 verdict 不构成证据。

## Forbidden

- 禁止硬过滤 / 丢弃 `stale` 或 `unknown`；它们必须仍可被引用。
- 禁止改动 K1 的归档硬排除，或在 K2 另写一套 `doc_status` 判据。
- 禁止在候选召回前降权、禁止同一结果乘两次因子。
- 禁止把缺失 `reviewed_at` 默认成 fresh；unknown 必须走 unknown 因子。
- 禁止改 `staleAfterDays` 默认值或 `CitationFreshness.classify` 语义。
- 禁止改 golden、删样本、弱化评测阈值换绿。
- 禁止手改 `eval/reports/ac8/` 下的 detail / manifest，或让 `ac8_gate.py` 读非本次运行的产物。
- 禁止把排序层的日期来源写成不可注入的 `LocalDate.now()`，导致单测只能靠真实时钟。

## 回滚

- 运行期 kill switch：把 `CITATION_STALE_RANK_FACTOR` 与
  `CITATION_UNKNOWN_RANK_FACTOR` 都设为 `1.0`，排序立即回到 K1 行为；
- 代码回滚不涉及数据迁移，`chunks.jsonl`、`Ref` 载荷与缓存格式均不变。

## 人审签收（已签收）

用户已书面回复「签收」，以下四项按推荐口径确认：

1. **默认因子**：stale `0.90`、unknown `0.97`（推荐）。备选：更强 `0.85/0.95`，
   更弱 `0.95/0.98`。
2. **只降权不硬过滤**：旧文档仍可回答，排序只在因子带内翻转。
3. **快路径也降权**：精确错误码命中不强制第一，领先足够大仍可第一。
4. **live A/B 是合并门**（2026-12-05 修订为 v2 / v2.1 口径，见 AC8）：fresh 期望样本的
   hit@3 不降、mrr 降幅 <= 0.01；被降权的 stale 必须有 fresh 替代进前三；
   至少一条期望 stale 文档被真正降权（(g) 正向判据）；exact hit@1 仍 1.0、jailbreak 仍 0。

实现者与 Verifier 不得为同一会话。本次签收只授权实现，不含合并授权。
