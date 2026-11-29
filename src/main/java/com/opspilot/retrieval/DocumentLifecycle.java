package com.opspilot.retrieval;

/**
 * 文档生命周期的**单一事实源**（ADR-0051）。
 *
 * <p>归档 = 不参与检索，但不删除：chunk 仍留在 {@code chunks.jsonl} 与索引里，旧答案/审计
 * 仍可复核。内存腿、ES、Qdrant、SOP 兜底必须共用这里的字段名与判据，禁止各写一套——
 * 只要有一处漏了 archived，归档文档就会从一条演示看不出来的路径重新进入答案。
 *
 * <p><b>null 视为 active</b>：旧语料/旧索引没有 {@code doc_status}，把它们当成归档会让
 * 整份历史知识库在升级瞬间消失。缺省是显式的 {@code active}（ADR-0051），不是静默回退。
 */
public final class DocumentLifecycle {

    public static final String STATUS_FIELD = "metadata.doc_status";
    public static final String ACTIVE = "active";
    public static final String ARCHIVED = "archived";

    private DocumentLifecycle() {
    }

    /** 该状态是否参与检索/覆盖/SOP。null（旧数据）与 active 可检索，archived 硬排除。 */
    public static boolean isRetrievable(String docStatus) {
        return !ARCHIVED.equals(docStatus);
    }
}
