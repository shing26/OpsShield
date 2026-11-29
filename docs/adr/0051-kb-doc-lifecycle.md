# 知识库文档生命周期：版本标签 + 归档硬排除

## 上下文

ADR-0039 给引用带出了内容摘要（`doc_digest`）与审查时效（`reviewed_at`），但知识库仍缺两件事：

1. **没有人类可读的发布标签**。摘要能回答"正文变没变"，回答不了"这是第几版"；
   引用面板与工单只能说"摘要 a1b2c3"，不能说 `v2`。
2. **没有下线语义**。旧 runbook 退役时只能删文件——删了就丢失旧答案/审计的复核依据；
   不删则它继续参与检索、覆盖范围与 SOP 兜底，把已废弃的操作步骤当成现行知识。

## 决策

1. **front matter 增加两个可选字段**（与 `reviewed_at` 同等级严格）：
   - `doc_version`：整数 `1..9999`，缺省 `1`；
   - `doc_status`：`active | archived`，缺省 `active`。
   非法值（0、负数、越界、非整数、未知状态、列表）在构建期 `ValueError` 点名文件与字段，不静默回退。
2. **版本标签是发布语义，不是内容摘要**。摘要继续由正文现算；`doc_version` 只做人读标签。
   `build_chunks.py` 覆盖产物前读取当前 `chunks.jsonl`，按 `doc_id` 比对摘要：
   摘要变了而版本未增 → 构建失败，点名 `doc_id` 与新旧版本；摘要未变而版本增加允许；
   新文档可为 v1；删除文档不报错。旧产物缺 `doc_version` 视为 1。
3. **归档 = 不参与检索，但不删除**。archived chunk 仍进 `chunks.jsonl` 与索引（旧引用可复核），
   但在 memory / ES / Qdrant 三条检索腿、覆盖范围与 SOP 兜底中硬排除。
   判据只有一份：`DocumentLifecycle.isRetrievable(String)` + `metadata.doc_status` 常量；
   `null`（旧索引）视为 `active`，避免升级瞬间整份历史语料消失。
4. **引用面只做加法**：`AnswerPayload.Ref` 新增 `docVersion / docStatus`；
   OpenAI 兼容面、事故复盘报告显示 `vN` 与 `archived`；旧载荷缺字段显示"未知"，不默认 active。
5. **golden 门闩**：`expected_docs` 指向 archived 文档即失败并点名 `doc_id`；
   评测检索只覆盖 active，归档不是"漏召回"。

## 否决项

- **归档即删除**：会让旧答案与审计引用失去可复核的正文，违反引用溯源的基本承诺。
- **各检索腿各写一套状态判断**：只要一条腿漏了 archived，泄漏就发生在演示看不出来的路径上。
- **运行期原地改状态**：归档只通过重建 + reingest 生效，保持 ADR-0001 的离线产物接缝，
  不新增运行期写路径。
- **本切片做多版本并存 / 批量导入 / 过期降权**：它们需要独立存储与事实来源，放 K2/K3。
- **缺省状态当 archived**：旧语料没有字段，若按归档处理会让整份知识库升级即消失；
  缺省必须是显式的 `active`。

## 后果

- 现有 69 篇文档重建后只新增 `metadata.doc_version: 1` 与 `metadata.doc_status: "active"`，
  正文、`chunk_id`、面包屑、摘要、审查日期逐字不变。
- 归档文档重新参与检索只会在回滚代码后发生，属于预期回滚行为。
- `chunk_id` 形状与 golden 的 `expected_docs` 语义不变；只增加"指向归档即失败"的门闩。
- 面板消费的 SSE refs 自动带出新字段；旧缓存缺字段时各渲染面显示"未知"。
