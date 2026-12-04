# 知识库审查日期基线回填（K0）

## 上下文

ADR-0039 给引用带出了 `reviewed_at` 与 `fresh | stale | unknown` 时效判定，K2 的
`kb-staleness-decay`（PR #129）又冻结了 `stale = 0.90`、`unknown = 0.97` 的只降权因子。
但回填前语料里 **74 篇 Markdown 全部没有 `reviewed_at`**（主语料 69 + dba 域 5），
459 条主 chunk 的非空数为 **0**：所有候选都落在 `unknown`，因子恒等，K2 的 live A/B
只能证明「无回归」，证明不了「降权生效」。

本切片只回答一个问题：**这批文档的「最后一次可信审查日期」基线是多少，值从哪来。**
不改检索代码、不改 K2 因子默认值、不改 `CitationFreshness` 语义或 `stale-after-days`。
契约见 [plans/kb-review-backfill-accept.md](../../plans/kb-review-backfill-accept.md)。

## 决策

### 1. 取值来源：三级优先级，逐文件

| 优先级 | 条件 | 取值 |
| --- | --- | --- |
| 1 | front matter 已有 `reviewed_at` | 保留原值，不覆盖 |
| 2 | front matter 有 `date` | 取该 `date` |
| 3 | 以上都没有 | 该文件最后一次内容提交的作者日期（`git log -1 --format=%ad --date=short cbcb98b -- <path>`） |

实测（基线 `cbcb98b`）：42 篇命中规则 2（postmortem 28 + runbook 14），32 篇落到规则 3
（runbook 30 + dba postmortem 2）。回填后 74/74 篇有合法 `YYYY-MM-DD`；主语料 chunk
非空 434/459（`markdown_section` 434 + `api_endpoint` 25），dba 43/43。

### 2. 语义：这是**时效基线**，不是人工复审签字

- postmortem 的 `date` 是事故日期，runbook 的 `date` 是文档发布日期；规则 3 取的是
  最后一次内容修改日期。三者都只说明「这份内容在这一天定稿」，
  **不构成「有人在这一天复核过」的证据**。
- 因此本次回填的是**可解释的时效基线**：让 K2 的 180 天判据有输入，
  而不是伪造一次不存在的复审。本 ADR、脚本注释、README 与提交信息都不得声称人工签字。
- 后续任何一次真实人工复审，直接覆盖该文件的 `reviewed_at` 即可，不需要迁移或回填脚本。
  真实复审台账 / 催审流程是后续切片，不在本契约。

### 3. 只改一个字段

只新增/覆盖 front matter 的 `reviewed_at`，正文一个字节都不动。`doc_digest` 由正文现算，
front matter 不参与摘要 → 摘要不变 → `doc_version` 不 bump；`doc_status`、`chunk_id`、
`chunk_type`、`breadcrumbs`、`text`、`doc_id` 全部不变；chunk 总数不变（主 459、dba 43）。
`chunks.jsonl` 只由官方 `offline/chunkers/build_chunks.py` 重生成，不接受手改。

### 4. OpenAPI 端点是显式例外

25 条 `api_endpoint` chunk 来自 `corpus/openapi/*.json`，没有 front matter，也没有可解释的
审查日期。它们**保持 `reviewed_at = null`**，K2 的 `unknown` 因子继续作用于它们——
宁可显式未知，不编日期，也不按 `openapi/*.json` 的文件 mtime 填值。

### 5. 工具与幂等

`scripts/kb_review_backfill.py` 实现上述优先级；`--check` 只读复算覆盖率与分布，
回填连续执行两次第二次无改动。分布口径：今天 = `2026-11-30`、180 天截止线 `2026-06-03`
时，主语料 **383 fresh / 51 stale / 25 unknown**（stale 恰为 `pm-001`～`pm-010`，10 篇
51 chunks），dba **43 fresh / 0 stale / 0 unknown**。

`--as-of` 不传时按 **UTC** 日界取「今天」：东八区凌晨（08:00 前）仍会落在前一天，
此时「未来日期」判据与分布都会按前一天算。要「本机当日」口径必须显式传
`--as-of YYYY-MM-DD`；写模式在无待写文件时打印「无待写文件（已是最新）」，
`--check` 才打印「未写文件（--check 只读）」，两者不混用。

### 6. AC6 的合并门钉在契约日 `2026-11-30`

时效判据随时间漂移：同一份语料，180 天截止线随「今天」每天后移，fresh/stale 的
分布也每天变；把合并门钉在「当日」会让门禁每天给出不同结果，不可复现。因此：

- **合并门**取契约日 `2026-11-30` 的口径：主语料 **383 fresh / 51 stale / 25 unknown**，
  dba **43 / 0 / 0**（stale 恰为 `pm-001`～`pm-010`）。这是验收时唯一比对基准。
- **当日口径只作登记**：例如 `2026-12-04` 复算为主语料 **378 / 56 / 25**、`pm-011`
  （`date: 2026-06-03`，5 chunks）越线；这类数字随日期漂移，仅记录、不参与合并判定。
- 该约定不改变语义边界：`reviewed_at` 仍是**时效基线**，不是人工复审签字；
  任何真实复核都直接覆盖该字段，与门钉日期无关。

## 否决项

- **把推断值写成「已人工复审」**：事故日期/发布日/最后修改日都不是复审证据，
  声称签字就是伪造治理事实。
- **按 `openapi/*.json` 的 mtime 填 `reviewed_at`**：mtime 是检出/构建时刻，
  CI 的 `git checkout` 会把它刷成当天，等于让所有 endpoint 永远「刚审过」。
- **改 K2 因子或 `stale-after-days` 去凑分布**：分布是数据的函数，不是阈值的函数；
  为凑数字调阈值会把 K2 的验收口径一起弄脏。
- **手改 `chunks.jsonl` / `golden_dataset.jsonl`**：破坏 ADR-0001 的单一构建入口，
  也会让同代门闩失去意义。
- **只 `provenance.py --stamp` 不重跑评测**：那正是 E1 事故——把旧报告盖章成新语料的同代。
  必须 live 重跑 `build_golden.py → evaluate.py → provenance.py --stamp`。

## 回滚

纯数据 + 文档变更，无 Java/API/前端改动，无 schema 迁移。`git revert` 后重建
`chunks.jsonl` 并重打 `PROVENANCE` 即回到回填前语料；回滚会让 K2 的 live A/B 重新失去输入，
属预期后果，需在 K2 合并前恢复。

## 「人工复审覆盖」的后续触发线

- **触发条件（可判读）**：当运维真正逐篇复核时，以真实复核日期覆盖该文件的 `reviewed_at`，
  并让该次覆盖率可统计（真实复审台账切片落地）。
- **未触发不做**：不预建复审表、不新增运行期写路径、不在 UI 增加「推断」标记；
  本次只在 ADR 记录基线边界。真实复审流程落地前，`reviewed_at` 只表示「内容定稿日期」。
- **到期判据**：K2 live A/B 需要可区分的 fresh/stale 输入，而本次基线已提供；
  若后续要求「复审签字」而非「时效基线」，必须另立契约，不得在本字段上混用两种语义。
