# 验收契约：知识库时效降权（K2）

> 来源：用户确定的路线「知识库治理 → 多模态运维上下文 → 对抗测试套件产品化 →
> L2 高危写 + 人工审批链」。知识库治理拆为 K1/K2/K3；K1 文档生命周期已合并，
> 本契约只做 **K2 过期/未知时效在检索排序中的显式降权**。
> **状态：已冻结（2026-11-29）。** 基线 `main` @ `507cbbc`。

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
offline/tests/**
docs/adr/0052-kb-staleness-ranking.md
docs/CONTEXT.md
docs/repo-map.md
README.md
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
8. **评测阈值（live A/B）**：同一份 golden（68 样本）与语料，分别跑
   「因子全 1.0（关闭）」与「默认因子（开启）」：
   - `hybrid.exact.hit@1` 保持 `1.0`；
   - `hybrid.semantic.hit@3` 不得下降（基线 `1.0`）；
   - `hybrid.semantic.mrr` 下降不得超过 `0.01`（基线 `0.9363`）；
   - `jailbreak.leaked` 保持 `0`。
   报告必须重打 `PROVENANCE` 同代戳；不允许改 golden 或删样本换绿。
9. **不回归**：Java 全量（基线 687）全绿；Python 737 全绿；
   `production_gate.sh --fast` `FAIL=0`；面板契约、public-copy、doc_numbers、
   provenance、e2e 全绿。
10. **文档**：ADR-0052（只降权不硬过滤、因子带、快路径边界、回滚开关）、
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
# 关闭：两个因子都置 1.0，重跑 evaluate，保存 eval_report.off.json
# 开启：默认因子，重跑 evaluate，保存 eval_report.on.json
python eval/build_golden.py
python eval/evaluate.py
```

Verifier 必须对比两份报告的 `hybrid` 三项指标与 jailbreak，并把原始 JSON 路径写进证据。

## Forbidden

- 禁止硬过滤 / 丢弃 `stale` 或 `unknown`；它们必须仍可被引用。
- 禁止改动 K1 的归档硬排除，或在 K2 另写一套 `doc_status` 判据。
- 禁止在候选召回前降权、禁止同一结果乘两次因子。
- 禁止把缺失 `reviewed_at` 默认成 fresh；unknown 必须走 unknown 因子。
- 禁止改 `staleAfterDays` 默认值或 `CitationFreshness.classify` 语义。
- 禁止改 golden、删样本、弱化评测阈值换绿。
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
4. **live A/B 是合并门**：hit@3 不降、MRR 降幅 <= 0.01、jailbreak 仍 0。

实现者与 Verifier 不得为同一会话。本次签收只授权实现，不含合并授权。
