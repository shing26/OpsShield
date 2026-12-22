package com.opspilot.retrieval;

import com.opspilot.config.OpsPilotProperties;
import com.opspilot.domain.DomainPack;
import com.opspilot.llm.BgeRerankClient;
import com.opspilot.llm.RerankClient;
import com.opspilot.metrics.OpsMetrics;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** OS-RERANK-1：融合排序、alpha 边界、开关关闭等价与故障回退。 */
class BgeRerankFusionTest {

    private RetrievalLeg lexical;
    private RetrievalLeg vector;
    private RerankClient legacy;
    private BgeRerankClient bge;
    private OpsMetrics metrics;
    private ExecutorService vt;

    @BeforeEach
    void setUp() {
        lexical = mock(RetrievalLeg.class);
        vector = mock(RetrievalLeg.class);
        legacy = mock(RerankClient.class);
        bge = mock(BgeRerankClient.class);
        metrics = mock(OpsMetrics.class);
        vt = Executors.newVirtualThreadPerTaskExecutor();
    }

    @AfterEach
    void tearDown() {
        vt.shutdownNow();
    }

    private static ScoredChunk chunk(String id) {
        return new ScoredChunk(id, "doc-" + id, "runbook", "text-" + id, "bc-" + id,
                "svc", List.of(), 1, new ScoredChunk.Scores(1, 0, 0, 0));
    }

    private static List<String> ids(SearchOutcome out) {
        return out.chunks().stream().map(ScoredChunk::chunkId).toList();
    }

    private static OpsPilotProperties props(boolean enabled, double alpha) {
        return new OpsPilotProperties(
                new OpsPilotProperties.DashScope("http://mock", "", "m", 1024, "m", "m",
                        30, 3000, 15000, "mock"),
                new OpsPilotProperties.Storage("live"),
                new OpsPilotProperties.Es("http://localhost:9200", "idx", "elastic", "",
                        3000, 10000, 100, 100),
                new OpsPilotProperties.Qdrant("localhost", 6334, "c", "cache", ""),
                new OpsPilotProperties.Jwt("secret", 3600),
                new OpsPilotProperties.Cache(2, 0.95),
                new OpsPilotProperties.Storm(30, 60),
                new OpsPilotProperties.Retrieval(10, 10, 60, 20, 3, 800, 0.05,
                        enabled, alpha, 50, "http://127.0.0.1:8077", 800),
                new OpsPilotProperties.Degrade(5, 3, 30));
    }

    private HybridSearchService service(boolean enabled, double alpha) {
        return new HybridSearchService(lexical, vector, legacy, bge, metrics, vt,
                props(enabled, alpha), DomainPack.sre());
    }

    private void threeCandidates() throws Exception {
        when(lexical.search(anyString(), anyString(), anyInt(), anyInt()))
                .thenReturn(List.of(chunk("A"), chunk("B"), chunk("C")));
        when(vector.search(anyString(), anyString(), anyInt(), anyInt())).thenReturn(List.of());
    }

    @Test
    void alphaOneIsPureBgeOrderAndAlphaZeroIsRrfOrder() throws Exception {
        threeCandidates();
        when(bge.rerank(anyString(), anyList(), eq(3))).thenReturn(List.of(
                new RerankClient.Ranked(1, 1.0),
                new RerankClient.Ranked(0, 0.9),
                new RerankClient.Ranked(2, 0.0)));

        assertEquals(List.of("B", "A", "C"),
                ids(service(true, 1.0).search("数据库超时怎么办", "t", 1, "hybrid")));
        assertEquals(List.of("A", "B", "C"),
                ids(service(true, 0.0).search("数据库超时怎么办", "t", 1, "hybrid")));
    }

    @Test
    void fusionAtPointSevenBeatsPureRerankByKeepingRrfSignal() throws Exception {
        threeCandidates();
        when(bge.rerank(anyString(), anyList(), eq(3))).thenReturn(List.of(
                new RerankClient.Ranked(1, 1.0),
                new RerankClient.Ranked(0, 0.9),
                new RerankClient.Ranked(2, 0.0)));

        SearchOutcome out = service(true, 0.7).search("数据库超时怎么办", "t", 1, "hybrid");

        assertEquals(List.of("A", "B", "C"), ids(out),
                "RRF 第一名与 BGE 第二名接近时，0.7 融合应保留 RRF 信号");
        assertEquals(0.93, out.chunks().get(0).fusionScore(), 1e-9);
        assertEquals(0.9, out.chunks().get(0).rerankScore(), 1e-9,
                "公开的 rerank_score 必须仍是原始 BGE 分，不写成融合分");
        verify(legacy, never()).rerank(anyString(), anyList(), anyInt());
    }

    @Test
    void switchOffKeepsLegacyRerankAndNeverCallsBge() throws Exception {
        threeCandidates();
        when(legacy.rerank(anyString(), anyList(), anyInt())).thenReturn(List.of(
                new RerankClient.Ranked(2, 0.9),
                new RerankClient.Ranked(0, 0.4),
                new RerankClient.Ranked(1, 0.1)));

        SearchOutcome out = service(false, 0.7).search("数据库超时怎么办", "t", 1, "hybrid");

        assertEquals(List.of("C", "A", "B"), ids(out));
        assertEquals(0.9, out.topRelevance(), 1e-9);
        assertTrue(out.chunks().stream().allMatch(c -> c.fusionScore() == 0.0));
        verifyNoInteractions(bge);
    }

    @Test
    void bgeFailureFallsBackToLegacyRerank() throws Exception {
        threeCandidates();
        when(bge.rerank(anyString(), anyList(), anyInt()))
                .thenThrow(new IllegalStateException("sidecar timeout"));
        when(legacy.rerank(anyString(), anyList(), anyInt())).thenReturn(List.of(
                new RerankClient.Ranked(2, 0.9),
                new RerankClient.Ranked(0, 0.4),
                new RerankClient.Ranked(1, 0.1)));

        SearchOutcome out = service(true, 0.7).search("数据库超时怎么办", "t", 1, "hybrid");

        assertEquals(List.of("C", "A", "B"), ids(out));
        verify(metrics, times(1)).rerankFailed();
    }

    @Test
    void incompleteBgeScoresFallBackInsteadOfProducingPartialOrder() throws Exception {
        threeCandidates();
        when(bge.rerank(anyString(), anyList(), anyInt())).thenReturn(List.of(
                new RerankClient.Ranked(1, 1.0)));
        when(legacy.rerank(anyString(), anyList(), anyInt())).thenReturn(List.of(
                new RerankClient.Ranked(0, 0.8),
                new RerankClient.Ranked(1, 0.7),
                new RerankClient.Ranked(2, 0.6)));

        SearchOutcome out = service(true, 0.7).search("数据库超时怎么办", "t", 1, "hybrid");

        assertEquals(List.of("A", "B", "C"), ids(out));
        verify(metrics, times(1)).rerankFailed();
    }

    @Test
    void exactCodeFastPathStillSkipsBothRerankers() throws Exception {
        String code = "50012_DB_TIMEOUT";
        ScoredChunk exact = new ScoredChunk("EXACT", "rb-001", "runbook", "text",
                "bc", "svc", List.of(code), 1, new ScoredChunk.Scores(1, 0, 0, 0));
        when(lexical.search(anyString(), anyString(), anyInt(), anyInt()))
                .thenReturn(List.of(exact, chunk("B")));
        when(vector.search(anyString(), anyString(), anyInt(), anyInt())).thenReturn(List.of());

        SearchOutcome out = service(true, 0.7).search(code + " 怎么排查", "t", 1, "hybrid");

        assertTrue(out.fastPath());
        assertEquals("EXACT", out.chunks().get(0).chunkId());
        verifyNoInteractions(bge, legacy);
    }

    @Test
    void bgeAndLegacyFailureFallBackToRrfWithSingleFailureMetric() throws Exception {
        threeCandidates();
        when(bge.rerank(anyString(), anyList(), anyInt()))
                .thenThrow(new IllegalStateException("sidecar down"));
        when(legacy.rerank(anyString(), anyList(), anyInt()))
                .thenThrow(new IllegalStateException("dashscope down"));

        SearchOutcome out = service(true, 0.7).search("数据库超时怎么办", "t", 1, "hybrid");

        assertEquals(List.of("A", "B", "C"), ids(out));
        assertEquals(1.0, out.topRelevance(), 1e-9, "降级到 RRF 时不做置信度门控");
        verify(metrics, times(1)).rerankFailed();
    }
}
