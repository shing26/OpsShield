# 验收契约：知识库审查日期基线回填（K0）

> 来源：K2 `kb-staleness-decay`（PR #129）的 live A/B 被真实数据缺口阻断——语料
> 459 条 chunk 的 `reviewed_at` 全为 `null`，降权因子对所有结果相同，A/B 只能证明
> 「无回归」，证明不了「降权生效」。本契约只补齐这份**基线数据**，不改检索代码。
> **状态：草案·待签收（2026-11-30）。** 基线 `main` @ `cbcb98b`；
> 本分支只承载契约，实现分支在契约合并后从 `main` 切出。
>
> **2026-12-03 事实更正（判据未变，见 PR #137 证据）**：AC9 的 Java 测试数由
> 「707」更正为仓库实测 **687**（PR #137 java job `143759220627` 与 main 基线
> run `46948224001`/job `143702233220` 同为 `Tests run: 687, Failures: 0, Errors: 0`）；
> AC6 的「唯一日期 25 个」补全口径为**主语料 25 个、并入 dba 后 26 个**。
> **2026-12-04 事实跟进**：`main` 已推进到 `99953dc`（PR #144 合入新测试，Java 基线
> 升至 **720**），AC9 的 Java 数改为 **720（与当前 main 基线一致）**；判据未变。
> 阈值、判据、Allowed paths、Forbidden 均未改动。

## Task ID

`kb-review-backfill`

## 现状与缺口（2026-11-30 实测，基线 `cbcb98b`）

已有能力（ADR-0039 / K1 / K2 契约）：

- front matter 解析 `reviewed_at`（严格 `YYYY-MM-DD`，缺失→`null`，非法→构建期 `ValueError`）；
- 每个 chunk 带 `metadata.reviewed_at`，`CitationFreshness` 据此判 `fresh / stale / unknown`；
- K2 契约已冻结：`stale = 0.90`、`unknown = 0.97`，只降权不硬过滤。

实测缺口：

1. **74 篇 Markdown 全部没有 `reviewed_at`**（主语料 69 篇 + dba 域 5 篇），
   459 条主 chunk 中 `reviewed_at` 非空数为 **0**。
2. K2 的 live A/B 因此不可判定：同一批候选全部落在 `unknown`，因子恒等，指标必然逐位相同。
3. 现有 live 索引与语料不同代（ES/Qdrant 各 448 点 vs 语料 459 条，
   `doc_status=active` 计数为 0），这是运行侧重建问题，**不在本切片**。

本切片只回答一个问题：**这批文档的「最后一次可信审查日期」基线是多少，值从哪来。**

## 判定口径

### 1. 取值来源（优先级从高到低，逐文件）

| 优先级 | 条件 | 取值 |
| --- | --- | --- |
| 1 | front matter 已有 `reviewed_at` | 保留原值，不覆盖 |
| 2 | front matter 有 `date` | 取该 `date` |
| 3 | 以上都没有 | 该文件最后一次内容提交的作者日期（`git log -1 --format=%ad --date=short -- <path>`，以 `cbcb98b` 为基线） |

实测分布：42 篇命中规则 2（postmortem 28 + runbook 14），32 篇落到规则 3
（runbook 30 + dba postmortem 2）。

### 2. 语义：这是**基线**，不是人工复审签字

- postmortem 的 `date` 是事故日期，runbook 的 `date` 是文档发布日期；
  规则 3 取的是最后一次内容修改日期。三者都只说明「这份内容在这一天定稿」，
  **不构成「有人在这一天复核过」的证据**。
- 因此本切片回填的是**可解释的时效基线**：让 K2 的 180 天判据有输入，
  而不是伪造一次不存在的复审。ADR-0053 必须原样写下这条边界。
- 后续任何一次真实人工复审，直接覆盖该文件的 `reviewed_at` 即可，不需要迁移或回填脚本；
  真实复审台账/催审流程是后续切片，不在本契约。
- 回填值不得晚于 `2026-11-30`（今天）；出现未来日期即失败。

### 3. 只改一个字段

- 只新增/覆盖 front matter 的 `reviewed_at`，**不改正文一个字**。
- `doc_digest` 由正文现算，front matter 不参与摘要 → 摘要不变 → `doc_version` 不 bump；
  `doc_status` 不变；`chunk_id`、`chunk_type`、`breadcrumbs`、`text`、`doc_id` 全部不变。
- chunk 总数不变：主 459（`markdown_section` 434 + `api_endpoint` 25）、dba 43。

### 4. OpenAPI 端点是显式例外

25 条 `api_endpoint` chunk 来自 `corpus/openapi/*.json`，没有 front matter，
也没有可解释的审查日期。它们**保持 `reviewed_at = null`**，
K2 的 `unknown` 因子继续作用于它们——宁可显式未知，不编日期。

### 5. 产物必须由官方构建器生成

`chunks.jsonl` 只允许由 `offline/chunkers/build_chunks.py` 生成，不接受手改；
回填脚本只改 `.md`，然后重跑构建器。这样「语料 → 产物」的接缝仍是 ADR-0001 的单一入口。

## Allowed paths

```
plans/kb-review-backfill-accept.md
offline/corpus/**
offline/domains/dba/corpus/**
offline/eval/**
offline/doc_numbers.json
scripts/kb_review_backfill.py
docs/adr/0053-kb-review-backfill.md
docs/CONTEXT.md
docs/repo-map.md
README.md
```

## Acceptance criteria

1. **覆盖率**：74/74 篇 Markdown 都有合法 `reviewed_at`；主 chunk 非空 **434/459**、
   dba **43/43**；剩余 25 条只能是 `api_endpoint`。
2. **取值正确**：逐文件核对来源优先级；已有值零覆盖；`date` 命中 42 篇；
   git 回退 32 篇且值与 `cbcb98b` 上 `git log -1 --date=short` 一致；
   无未来日期、无非法格式。
3. **幂等**：回填脚本连续执行两次，第二次 `git status` 无新增改动；
   `--check` 模式只读、可复算覆盖率与分布，不写文件。
4. **零副作用**：回填前后 chunks 逐 chunk 去掉 `metadata.reviewed_at` 后**逐字段相等**，
   0 mismatch；`doc_digest`、`doc_version`、`doc_status`、`chunk_id`、`text` 全部不变；
   行数 459 / 43 不变。
5. **可复现**：用 `build_chunks.py` 重建后 `chunks.jsonl` 与入库产物 **SHA256 相同**；
   `build_golden.py` 重生成后仍为 68 样本（34 精确 + 34 语义）且 golden 字节不变
   （回填不触碰 `expected_docs`）。
6. **分布口径**（今天 = `2026-11-30`，180 天截止线 `2026-06-03`）：
   主语料 **383 fresh / 51 stale / 25 unknown**；dba **43 fresh / 0 stale / 0 unknown**；
   stale 集合恰为 `pm-001`～`pm-010`（10 篇、51 chunks）；唯一日期**主语料 25 个，
   并入 dba 后 26 个**，范围 `2025-11-14`～`2026-11-19`。
   （2026-12-03 事实更正（判据未变，见 PR #137 证据）：口径表述补全，数字本身未变。）
7. **OpenAPI 例外**：25 条 `api_endpoint` 的 `reviewed_at` 仍为 `null`；
   测试断言它们走 `unknown` 分支，而不是被回填脚本顺手填上。
8. **同代登记（合并硬门）**：回填后必须 live 重跑
   `build_golden.py` → `evaluate.py` → `provenance.py --stamp`，且：
   `eval_report.json` 的 `backend.embedding` 以 `dashscope:` 开头；
   `PROVENANCE.json` 的 `corpus_docs` / `chunks` 摘要与回填后一致；
   `provenance.py --check` 退出码 0。
   **禁止只 `--stamp` 不重跑**（那正是 E1 事故：把旧报告盖章成新语料的同代）。
9. **不回归**：Java **720 条 `@Test` 声明**全绿（`mvn test` 实际执行 **708** 条，差额为需真栈的
   `*IT` 用例；与当前 main 基线的文档口径一致）；Python **738 passed** 全绿（含 main 新增用例后的实跑数）；
   `production_gate.sh --fast` `FAIL=0`；面板契约、public-copy、doc_numbers、
   provenance、e2e（9 passed）全绿。
   （2026-12-03 事实更正（判据未变，见 PR #137 证据）：Java 测试数 707→687；
   2026-12-04 main 推进到 `99953dc`（PR #144）后声明基线为 720、surefire 执行 708，故以此为准。）
   （2026-12-04 事实跟进（判据未变）：Python 737→738，HEAD 与 CI 均为 `738 passed`。）
10. **文档**：新增 ADR-0053（取值来源、基线语义、OpenAPI 例外、回滚、
    「人工复审覆盖」的后续触发线）；`docs/CONTEXT.md` 增「审查日期基线」词条；
    `docs/repo-map.md` 登记 ADR；README 若评测数字变化必须同步 `offline/doc_numbers.json`。

## Verification commands（Verifier 亲自重跑）

```bash
cd "D:/OpsPilot — AIOps"
git rev-parse HEAD && git status --short

# 1) 回填幂等 + 只读复算
offline/.venv/Scripts/python.exe scripts/kb_review_backfill.py --check
offline/.venv/Scripts/python.exe scripts/kb_review_backfill.py
git status --short          # 第二次执行后不得有新改动

# 2) 官方构建器重建，产物不得变化
cd offline
.venv/Scripts/python.exe chunkers/build_chunks.py --corpus corpus --out corpus/chunks.jsonl
.venv/Scripts/python.exe chunkers/build_chunks.py --corpus domains/dba/corpus --out domains/dba/corpus/chunks.jsonl
git -C .. status --short -- offline/corpus/chunks.jsonl offline/domains/dba/corpus/chunks.jsonl
cd ..

# 3) 同代登记（需活体栈 + DashScope 凭据）
cd offline
.venv/Scripts/python.exe eval/build_golden.py
.venv/Scripts/python.exe eval/evaluate.py
.venv/Scripts/python.exe provenance.py --stamp
.venv/Scripts/python.exe provenance.py --check
cd ..

# 4) 全量回归
E:/java/apache-maven-3.9.14/bin/mvn.cmd -o test
E:/Git/bin/bash.exe scripts/production_gate.sh --fast
E:/Git/bin/bash.exe scripts/check_panel_contract.sh
offline/.venv/Scripts/python.exe -m pytest offline/tests -q
offline/.venv/Scripts/python.exe scripts/check_public_copy.py --check
offline/.venv/Scripts/python.exe offline/doc_numbers.py --check
offline/.venv/Scripts/python.exe -m pytest e2e -q --browser=chromium
```

证据必须绑定 HEAD SHA + `git status --short`；两份评测报告（回填前/后）原始 JSON 路径写进证据。

## Forbidden

- 禁止把推断值写成「已人工复审」——ADR、注释、README、提交信息都不得声称人工签字。
- 禁止修改正文、chunk 边界、`doc_digest`、`doc_version`、`doc_status`。
- 禁止给 25 条 OpenAPI endpoint 编造 `reviewed_at`，或按 `openapi/*.json` 的文件 mtime 填值。
- 禁止手工编辑 `chunks.jsonl` / `golden_dataset.jsonl`，必须经官方构建器重生成。
- 禁止在未 live 重跑评测时执行 `provenance.py --stamp`，或用 mock 报告冒充 live。
- 禁止改 K2 因子默认值、`CitationFreshness` 语义、`stale-after-days` 默认值。
- 禁止为了 provenance 变绿而改 `CORPUS_DOC_DIRS`、删语料、弱化门闩。
- 禁止删/跳过失败测试；provenance 红必须是「活体重跑」解决，不是「调门闩」解决。

## 回滚

- 纯数据 + 文档变更，无 Java/API/前端改动，无 schema 迁移；
- `git revert` 后重建 `chunks.jsonl` 并重打 `PROVENANCE` 即回到回填前语料；
- 回滚会让 K2 的 live A/B 重新失去输入，属预期后果，需在 K2 合并前恢复。

## 外部阻断（必须写明）

DashScope 当前返回 `HTTP 400 / type=Arrearage`（欠费），live `/search` 降级 `es_only`。
在欠费解除且 live 栈可用之前，**本契约的第 8 条无法完成，PR 不得合并**。
把 CI provenance 红当作「预期」并绕过合并，视为验收失败。

## K2 解锁顺序（不在本切片实现）

1. 本契约合并 → 回填实现合并（含 live 重跑与 PROVENANCE 同代）；
2. 按回填后的 459 条语料重建同代 live ES/Qdrant，确认点数 459、`doc_status=active` 计数非 0；
3. K2 分支 rebase 到回填后的 `main`，分别跑「因子关闭 1.0/1.0」与「默认 0.90/0.97」两组 live A/B；
4. 满足 K2 契约 AC8 四项阈值后，才请求 K2 合并授权。

## 人审签收（待签收）

请逐条确认，任一条不同意请直接指出替代口径：

1. **取值优先级**：已有值 > front matter `date` > 最后一次内容提交日期；
   postmortem 用事故日期、runbook 用发布/最后修改日期。
2. **语义定位**：回填值是「时效基线」而非人工复审签字；本次不在 UI 增加「推断」标记，
   只在 ADR 记录边界，等真实复审流程落地后逐篇覆盖。
3. **OpenAPI 例外**：25 条 endpoint 保持 `unknown`，不编日期。
4. **合并门**：必须 live 重跑并重打 `PROVENANCE` 才能合并；欠费期间保持阻塞，不绕过。

签收只授权实现，不含合并授权；实现者与 Verifier 不得为同一会话。
