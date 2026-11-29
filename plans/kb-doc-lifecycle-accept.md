# 验收契约：知识库文档生命周期（K1）

> 来源：2026-11-29 用户确定路线「知识库治理 → 多模态运维上下文 → 对抗测试套件产品化 →
> L2 高危写 + 人工审批链」。知识库治理拆为 K1/K2/K3，本契约只做 **K1 文档生命周期**。
> **状态：已冻结（R1，2026-11-29）。** 基线 `main` @ `8172bd7`；
> 本分支只承载契约；实现分支为 `codex/kb-doc-lifecycle-impl`（契约合并后从 main 切出）。

## Task ID

`kb-doc-lifecycle`

## 现状与缺口（2026-11-29 实测，基线 `8904c4d`）

已有能力（ADR-0039 / S3 已交付）：

- front matter 解析 `service / env / auth_level / error_codes / reviewed_at`，
  其中 `reviewed_at` 严格校验（缺失→null、非法→构建期 `ValueError`）；
- 每个 chunk 带 `metadata.doc_digest`（正文 sha256 前 12 位）与 `metadata.reviewed_at`；
- `AnswerPayload.Ref` 已带 `docId / docDigest / reviewedAt / staleness`；
- `CitationFreshness` 把审查时效判为 `fresh / stale / unknown`。

缺口：

1. **没有生命周期状态**：退役文档仍会正常参与检索、覆盖范围与 SOP 兜底，
   运维无法"下线一篇旧 runbook"而不删文件。
2. **没有人类可读的版本标签**：`docDigest` 只能回答"内容变没变"，
   回答不了"这是第几版"；引用面板无法显示 `v2`。
3. **版本无强制语义**：改正文忘改版本、同 doc_id 两份文件并存时，
   只有重复 doc_id 的构建期报错，没有版本一致性与归档约束。
4. **覆盖范围会虚高**：`CoverageService` 与 `preset_probe` 把已退役文档
   仍计入服务/错误码清单。

## 判定口径

- **K1 边界**：只做「文档生命周期 + 版本标签 + 归档不参与检索」。
  语料内**同一 `doc_id` 仍只允许一个文件/一个版本**（`build_chunks.py` 现有重复 doc_id
  硬失败保留）；多版本并存、运行期回灌、批量导入均不在本切片。
  版本历史留在 git；`docDigest` 继续承担"这条引用到底基于哪份正文"的复核职责。
- 新 front matter 字段（均可选）：
  - `doc_version`：整数 `1..9999`，缺省 **1**；
  - `doc_status`：`active | archived`，缺省 **active**。
  非法值（负数、0、非整数、未知状态、列表）→ 构建期 `ValueError` 点名文件与字段，
  与 `reviewed_at` 同等级严格；不静默回退。
- `doc_version` 是**人类可读的发布标签**，不是内容摘要；正文变了但版本没变，
  构建期必须报错（见 AC3），防止"改了内容却仍显示 v1"。
  判据不靠人工纪律：`build_chunks.py` 在覆盖产物前读取**当前已提交的** `chunks.jsonl`，
  按 `doc_id` 比对 `doc_digest`；摘要变了而 `doc_version` 没增 → `ValueError`。
- **归档 = 不参与检索，但不删除**：archived 文档的 chunk 仍进 `chunks.jsonl` 与索引
  （旧答案/审计仍可复核），但在三条检索腿、覆盖范围、SOP 兜底中硬排除。
  排除判据只能有一份（`DocumentLifecycle.isRetrievable`），内存/ES/Qdrant/SOP 共用；
  禁止各写一套。
- 缺省行为不变：没有新字段的 69 篇文档等价于 `v1 + active`；全量回归必须绿。
- 引用与 OpenAI 兼容面必须能显示 `docVersion` 与 `docStatus`；
  旧 payload 缺字段时显示"未知"，不得 NPE、不得默认成 active。
- 归档只影响**重建 + reingest 之后**的检索；运行期没有写路径（ADR-0001 边界不变）。
- 本切片不改变 `chunk_id` 形状（`<doc_id>::<breadcrumb>`），不改 golden 的
  `expected_docs` 语义；只增加"golden 指向归档文档即失败"的门闩。

## 后续切片（不在本契约）

- **K2 过期降权**：`stale/unknown` 在排序中的显式惩罚与评测阈值。
- **K3 批量导入**：Confluence / Git / 工单的连接器、去重与增量同步。

## Allowed paths

```
plans/kb-doc-lifecycle-accept.md
offline/chunkers/**
offline/corpus/chunks.jsonl
offline/domains/dba/corpus/chunks.jsonl
offline/eval/**
offline/tests/**
offline/preset_probe.py
offline/doc_numbers.json
src/main/java/com/opspilot/chunk/**
src/main/java/com/opspilot/ingest/**
src/main/java/com/opspilot/retrieval/**
src/main/java/com/opspilot/gateway/dto/AnswerPayload.java
src/main/java/com/opspilot/gateway/ChatOrchestrator.java
src/main/java/com/opspilot/gateway/OpenAiChatSink.java
src/main/java/com/opspilot/incident/IncidentReportRenderer.java
src/main/resources/static/index.html
src/test/java/com/opspilot/chunk/**
src/test/java/com/opspilot/retrieval/**
src/test/java/com/opspilot/gateway/**
src/test/java/com/opspilot/incident/**
offline/tests/test_console_contract.py
docs/adr/0051-kb-doc-lifecycle.md
docs/CONTEXT.md
docs/repo-map.md
README.md
```

## Acceptance criteria

1. **解析与默认值**：`doc_version` / `doc_status` 支持缺省（1 / active）；
   非法值构建期 `ValueError`，消息含文件与字段；未知 front matter 键的现有行为不变。
2. **产物**：`chunks.jsonl` 每个 chunk 的 `metadata` 都有 `doc_version`（整数）与
   `doc_status`（字符串）；缺省文档重建后除新增字段外**零 diff**（正文、chunk_id、
   breadcrumb、digest、reviewed_at 不变）。
3. **版本一致性**：同一 `doc_id` 只允许一个文件（既有硬失败保留）；
   `build_chunks.py` 覆盖前读取当前 `chunks.jsonl`，按 `doc_id` 比对：
   - 摘要变了、`doc_version` 未增 → `ValueError`，消息点名 doc_id 与新旧版本；
   - 摘要未变、版本增加 → 允许（视为重新发布/签字）；
   - 新文档 → 版本可为 1；删除文档 → 不报错。
   首次引入本字段时，旧产物无 `doc_version` 视为 1，不得因此误报。
4. **检索硬排除**：
   - memory：`InMemoryIndex.visible()` 不再返回 archived；
   - ES：query filter 含 `metadata.doc_status = active`（`IdentityFilterContrastTest`
     或等价对比测试断言字段与算子）；
   - Qdrant：`authFilter` 增加 must term `metadata.doc_status = active`；
   - 三处共用同一判据/字段常量，不得各写裸字符串。
5. **覆盖范围**：`CoverageService` 的计数/清单只含 active；
   `preset_probe.py` 的 P-3 现算也按 active 过滤；两者对同一份语料必须逐项相等。
   响应可新增 `archived_docs` 计数（附加字段），但既有字段语义不变。
6. **引用可读**：`AnswerPayload.Ref` 新增 `docVersion`、`docStatus`；
   **面板两处引用渲染**（引用列表与引用详情）都显示 `vN` 与 `archived` 标记，
   并在 `offline/tests/test_console_contract.py` 里用静态断言钉住；
   事故复盘同样显示；`OpenAiChatSink` 的引用行包含版本与状态；
   旧 payload 缺字段时显示未知，不崩溃。
7. **SOP 兜底**：`IngestionRunner.warm`/`ensureSopWarm` 不把 archived 文档写入
   `sop:<tenant>:steps`；归档文档不再出现在 L2 止损清单。
8. **golden 门闩**：`offline/eval` 构建/校验时，若任一 `expected_docs` 指向 archived
   文档，直接失败并点名 doc_id；评测检索只覆盖 active。
9. **不回归**：无新字段的文档行为等价；680 Java 全绿；Python 710 全绿；
   `production_gate.sh --fast` FAIL=0；面板契约、public-copy、doc_numbers 通过。
10. **文档**：ADR-0051（生命周期/版本标签/归档硬排除/单版本边界）、CONTEXT 新词条
    （文档生命周期、归档）、repo-map、README 计数；ADR 编号被占用时按 R1 顺延。

## Verification commands（Verifier 亲自重跑）

```bash
cd "D:/OpsPilot — AIOps"
git rev-parse HEAD && git status --short
cd offline && python chunkers/build_chunks.py && cd ..
git diff --exit-code -- offline/corpus/chunks.jsonl offline/domains/dba/corpus/chunks.jsonl
E:/java/apache-maven-3.9.14/bin/mvn.cmd -o test
E:/Git/bin/bash.exe scripts/production_gate.sh --fast
E:/Git/bin/bash.exe scripts/check_panel_contract.sh
offline/.venv/Scripts/python.exe -m pytest offline/tests -q
offline/.venv/Scripts/python.exe scripts/check_public_copy.py --check
offline/.venv/Scripts/python.exe offline/doc_numbers.py --check
```

活体验收（Verifier 亲自操作）：

1. 在 lab worktree 把一篇真实 runbook 标为 `archived`、版本 bump 到 2，重建 + 启动；
2. 用该文档独有错误码/短语检索：memory 与 live（若可用）都不得返回它；
   引用/覆盖范围不再出现该文档；SOP 清单不含它；
3. 把状态改回 `active` 重建：恢复可检索；引用显示 `v2`；
4. 把 `doc_version=0` / `doc_status=retired` 写入 front matter：构建失败并点名文件；
5. 构造 golden 指向 archived 文档：评测门闩失败并点名 doc_id。

## Forbidden

- 禁止在 K1 引入多版本并存、运行期回灌或批量导入。
- 禁止改 `chunk_id` 形状或 golden 的 `expected_docs` 语义。
- 禁止在内存/ES/Qdrant/SOP 各写一套状态判据；必须共用一份。
- 禁止归档即删除：archived chunk 必须仍可从 `chunks.jsonl` 复核。
- 禁止把缺失状态默认成 active 之外的静默回退；默认值可以存在，但必须显式。
- 禁止改/删/弱化断言换通过；禁止跳测试；禁止 `git add -A`。

## 回滚

本切片是语料字段与检索过滤的增量：回滚代码后，带新字段的 `chunks.jsonl` 仍可被旧版本
读取（Jackson `ignoreUnknown`）；归档文档会重新参与检索，属于预期回滚行为。

## 人审签收

**状态：已签收（2026-11-29）。** 用户书面回复「签收」，三项口径按原样确认：

1. K1 只做生命周期 + 版本标签 + 归档不检索；多版本并存/批量导入放 K2/K3。
2. 归档不删数据，旧引用仍可复核；检索/覆盖/SOP 共用一份判据。
3. 缺省 `v1 + active`，现有 69 篇文档行为不变。

实现者与 Verifier 不得为同一会话。本次签收只授权实现，不含合并授权；
ADR 编号若被占用按 R1 顺延。

## R1 修订（2026-11-29，补面板路径）

实现方在 `a5cbb45` 完成主体后发现：AC6 要求面板显示 `vN/archived`，但
`src/main/resources/static/index.html` 漏在 Allowed paths，实现方按纪律没有越界。
本 R1 只做两件事：把 `index.html` 与 `test_console_contract.py` 加入 Allowed paths；
把 AC6 的「面板渲染」明确为引用列表与引用详情两处、并加静态断言。
其余口径、范围与验收项**零变更**；实现方需 rebase 后补这一小块再交验。
