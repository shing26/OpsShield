package com.opspilot.retrieval;

import java.util.List;

/** 检索结果：chunk 全文 + 元数据 + 四路分数（Scores 值对象，Data Clumps 收敛）。 */
public record ScoredChunk(
        String chunkId,
        String docId,
        String type,
        String text,
        String breadcrumb,
        String service,
        List<String> errorCodes,
        int authLevel,
        String docDigest,
        String reviewedAt,
        Integer docVersion,
        String docStatus,
        Scores scores
) {
    /** 旧 9 参兼容构造：S3 之前的位置参数调用点（测试夹具）无需逐个补 null。 */
    public ScoredChunk(String chunkId, String docId, String type, String text, String breadcrumb,
                       String service, List<String> errorCodes, int authLevel, Scores scores) {
        this(chunkId, docId, type, text, breadcrumb, service, errorCodes, authLevel,
                null, null, null, null, scores);
    }

    /** S3 的 11 参兼容构造：生命周期字段缺席时保留 null（旧夹具）。 */
    public ScoredChunk(String chunkId, String docId, String type, String text, String breadcrumb,
                       String service, List<String> errorCodes, int authLevel,
                       String docDigest, String reviewedAt, Scores scores) {
        this(chunkId, docId, type, text, breadcrumb, service, errorCodes, authLevel,
                docDigest, reviewedAt, null, null, scores);
    }

    /**
     * ES BM25 / 向量余弦 / RRF 融合 / Rerank 原始分 / 融合重排分。
     * 0 表示该路未打分；fusion 仅在 OS-RERANK-1 开启时写入，关闭路径恒为 0。
     */
    public record Scores(double es, double vector, double rrf, double rerank, double fusion) {
        public Scores(double es, double vector, double rrf, double rerank) {
            this(es, vector, rrf, rerank, 0.0);
        }
    }

    public ScoredChunk withRrf(double s) {
        return new ScoredChunk(chunkId, docId, type, text, breadcrumb, service, errorCodes,
                authLevel, docDigest, reviewedAt, docVersion, docStatus,
                new Scores(scores.es(), scores.vector(), s, scores.rerank(), scores.fusion()));
    }

    public ScoredChunk withRerank(double s) {
        return new ScoredChunk(chunkId, docId, type, text, breadcrumb, service, errorCodes,
                authLevel, docDigest, reviewedAt, docVersion, docStatus,
                new Scores(scores.es(), scores.vector(), scores.rrf(), s, scores.fusion()));
    }

    public ScoredChunk withFusion(double s) {
        return new ScoredChunk(chunkId, docId, type, text, breadcrumb, service, errorCodes,
                authLevel, docDigest, reviewedAt, docVersion, docStatus,
                new Scores(scores.es(), scores.vector(), scores.rrf(), scores.rerank(), s));
    }

    // 便捷读取（消费侧口径稳定：调用方无需关心 Scores 的包装结构）
    public double esScore() { return scores.es(); }
    public double vectorScore() { return scores.vector(); }
    public double rrfScore() { return scores.rrf(); }
    public double rerankScore() { return scores.rerank(); }
    public double fusionScore() { return scores.fusion(); }
}
