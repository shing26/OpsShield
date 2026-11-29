package com.opspilot.retrieval;

import com.opspilot.config.OpsPilotProperties;
import com.opspilot.llm.RerankClient;
import com.opspilot.metrics.OpsMetrics;
import java.time.LocalDate;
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

/**
 * K2 / ADR-0052 排序锁：只降权不硬过滤；因子在基础分之后、Top-K 之前恰好乘一次。
 *
 * <p>日期固定注入，排序语义不依赖真实时钟。基础分夹具直接给 rrf/rerank，避免用
 * live 波动解释顺序；集成用例再验证 rerank / es_only / 快路径 / rerank 失败四条路径。
 */
class StalenessDecayRankingTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 11, 29);
    private static final String FRESH = "2026-11-20";
    private static final String STALE = "2025-01-01";

    private EsSearchService es;
    private QdrantSearchService qdrant;
    private RerankClient rerank;
    private OpsMetrics metrics;
    private ExecutorService vt;
    private OpsPilotProperties props;

    @BeforeEach
    void setUp() {
        es = mock(EsSearchService.class);
        qdrant = mock(QdrantSearchService.class);
        rerank = mock(RerankClient.class);
        metrics = mock(OpsMetrics.class);
        vt = Executors.newVirtualThreadPerTaskExecutor();
        props = props(3, 0.90, 0.97);
    }

    @AfterEach
    void tearDown() {
        vt.shutdownNow();
    }

    private static OpsPilotProperties props(int finalTopK, double stale, double unknown) {
        return new OpsPilotProperties(
                new OpsPilotProperties.DashScope("http://mock", "", "m", 1024, "m", "m", 30, 3000, 15000, "mock"),
                new OpsPilotProperties.Storage("live"),
                new OpsPilotProperties.Es("http://localhost:9200", "idx", "elastic", "", 3000, 10000, 100, 100),
                new OpsPilotProperties.Qdrant("localhost", 6334, "c", "cache", ""),
                new OpsPilotProperties.Jwt("secret", 3600),
                new OpsPilotProperties.Cache(2, 0.95),
                new OpsPilotProperties.Storm(30, 60),
                new OpsPilotProperties.Retrieval(10, 10, 60, 20, finalTopK, 4500, 0.2),
                new OpsPilotProperties.Degrade(40, 3, 60),
                null,
                new OpsPilotProperties.Citation(180, stale, unknown));
    }

    private HybridSearchService service() {
        return new HybridSearchService(es, qdrant, rerank, metrics, vt, props);
    }

    private static ScoredChunk chunk(String id, String reviewedAt, double rrf, double rerank) {
        return chunk(id, reviewedAt, rrf, rerank, List.of());
    }

    private static ScoredChunk chunk(String id, String reviewedAt, double rrf, double rerank,
                                     List<String> errorCodes) {
        return new ScoredChunk(id, "doc-" + id, "runbook", "text-" + id, "bc-" + id,
                "svc", errorCodes, 1, null, reviewedAt, null, null,
                new ScoredChunk.Scores(1, 0, rrf, rerank));
    }

    private static List<String> ids(List<ScoredChunk> chunks) {
        return chunks.stream().map(ScoredChunk::chunkId).toList();
    }

    private List<ScoredChunk> decay(List<ScoredChunk> chunks, boolean rerankApplied) {
        return HybridSearchService.applyDecay(chunks, rerankApplied, TODAY, props.citation());
    }

    @Test
    void equalBaseScoresOrderFreshThenUnknownThenStaleWithoutDropping() {
        List<ScoredChunk> out = decay(List.of(
                chunk("S", STALE, 1, 0),
                chunk("U", null, 1, 0),
                chunk("F", FRESH, 1, 0)), false);

        assertEquals(List.of("F", "U", "S"), ids(out));
        assertEquals(3, out.size(), "只降权不硬过滤：stale/unknown 仍进入最终引用");
    }

    @Test
    void staleWithDoubleBaseStillWins() {
        // 20 * 0.90 = 18 > 10：领先足够大时旧文档仍第一（有界降权）。
        List<ScoredChunk> out = decay(List.of(
                chunk("S", STALE, 20, 0),
                chunk("F", FRESH, 10, 0)), false);

        assertEquals(List.of("S", "F"), ids(out));
    }

    @Test
    void freshOvertakesStaleWhenLeadIsInsideFactorBand() {
        // 10.5 * 0.90 = 9.45 < 10：小领先被 fresh 反超。
        List<ScoredChunk> out = decay(List.of(
                chunk("S", STALE, 10.5, 0),
                chunk("F", FRESH, 10, 0)), false);

        assertEquals(List.of("F", "S"), ids(out));
    }

    @Test
    void tiesBreakByBaseThenChunkIdDeterministically() {
        List<ScoredChunk> input = List.of(
                chunk("B", FRESH, 0.5, 0),
                chunk("S", STALE, 1.0, 0),   // 1.0*0.9 == F 的 0.9*1.0
                chunk("F", FRESH, 0.9, 0),
                chunk("A", FRESH, 0.5, 0));

        List<String> first = ids(decay(input, false));
        List<String> second = ids(decay(input, false));

        assertEquals(List.of("S", "F", "A", "B"), first,
                "penalized 相同先比 base 降序，再按 chunkId 升序");
        assertEquals(first, second, "同一输入重复调用顺序必须完全一致");
    }

    @Test
    void decayMultipliesExactlyOnceForRrfAndRerankBase() {
        // 12 vs 10：一次降权 12*0.9=10.8 仍第一；乘两次 12*0.81=9.72 会被反超。
        List<ScoredChunk> rrf = List.of(
                chunk("S", STALE, 12, 0),
                chunk("F", FRESH, 10, 0));
        List<ScoredChunk> rerankBase = List.of(
                chunk("S", STALE, 0, 12),
                chunk("F", FRESH, 0, 10));

        assertEquals(List.of("S", "F"), ids(decay(rrf, false)), "RRF 基础分只乘一次");
        assertEquals(List.of("S", "F"), ids(decay(rerankBase, true)), "rerank 基础分只乘一次");
    }

    @Test
    void rerankPathRequestsWholePoolDecaysOnceAndTruncates() throws Exception {
        when(es.search(anyString(), anyString(), anyInt(), anyInt())).thenReturn(List.of(
                chunk("S", STALE, 0, 0), chunk("F", FRESH, 0, 0), chunk("X", null, 0, 0),
                chunk("Y", FRESH, 0, 0), chunk("Z", FRESH, 0, 0)));
        when(qdrant.search(anyString(), anyString(), anyInt(), anyInt())).thenReturn(List.of());
        when(rerank.rerank(anyString(), anyList(), anyInt())).thenReturn(List.of(
                new RerankClient.Ranked(0, 12), new RerankClient.Ranked(1, 10),
                new RerankClient.Ranked(2, 1), new RerankClient.Ranked(3, 0.5),
                new RerankClient.Ranked(4, 0.1)));

        SearchOutcome out = service().search("数据库连接池耗尽的排查步骤", "tenant-demo", 1, "hybrid", TODAY);

        verify(rerank, times(1)).rerank(anyString(), anyList(), eq(5)); // 候选池大小，不是 finalTopK=3
        verify(es).search(anyString(), anyString(), anyInt(), eq(10));   // 召回在降权之前，topK 不变
        assertEquals(List.of("S", "F", "X"), ids(out.chunks()));
        assertEquals(12.0, out.chunks().get(0).rerankScore(), 1e-9,
                "因子只影响排序，不回写 rerank 基础分");
        assertEquals(12.0, out.topRelevance(), 1e-9,
                "topRelevance 取降权后 Top-1 的 rerank 基础分，不是乘过因子的分");
    }

    @Test
    void esOnlyPathAppliesFactorBeforeTruncation() throws Exception {
        when(es.search(anyString(), anyString(), anyInt(), anyInt())).thenReturn(List.of(
                chunk("S", STALE, 0, 0), chunk("F", FRESH, 0, 0)));

        SearchOutcome out = service().search("数据库连接池耗尽的排查步骤", "tenant-demo", 1, "es_only", TODAY);

        verifyNoInteractions(rerank);
        assertEquals(List.of("F", "S"), ids(out.chunks()));
        assertEquals(2, out.chunks().size(), "stale 仍保留在引用里");
    }

    @Test
    void fastPathDecaysButKeepsExactHitInRefs() throws Exception {
        String code = "51103_H2_CONCURRENT_WRITE_CORRUPTION";
        when(es.search(anyString(), anyString(), anyInt(), anyInt())).thenReturn(List.of(
                chunk("S", STALE, 0, 0, List.of(code)), chunk("F", FRESH, 0, 0)));
        when(qdrant.search(anyString(), anyString(), anyInt(), anyInt())).thenReturn(List.of());

        SearchOutcome out = service().search(code + " MVStoreException: File is corrupted",
                "tenant-demo", 1, "hybrid", TODAY);

        assertTrue(out.fastPath(), "应走精确错误码快路径");
        verifyNoInteractions(rerank);
        assertEquals(List.of("F", "S"), ids(out.chunks()), "分差在因子带内时 fresh 可反超");
        assertTrue(ids(out.chunks()).contains("S"), "精确命中不得被硬过滤");
    }

    @Test
    void fastPathKeepsExactHitEvenWhenDecayPushesItOutOfTopK() throws Exception {
        String code = "51103_H2_CONCURRENT_WRITE_CORRUPTION";
        // E 的 RRF=1/61*0.90，低于 F1/F2/F3 的 1/62..1/64；finalTopK=3 会把 E 截掉。
        when(es.search(anyString(), anyString(), anyInt(), anyInt())).thenReturn(List.of(
                chunk("E", STALE, 0, 0, List.of(code)),
                chunk("F1", FRESH, 0, 0),
                chunk("F2", FRESH, 0, 0),
                chunk("F3", FRESH, 0, 0)));
        when(qdrant.search(anyString(), anyString(), anyInt(), anyInt())).thenReturn(List.of());

        SearchOutcome out = service().search(code + " MVStoreException: File is corrupted",
                "tenant-demo", 1, "hybrid", TODAY);

        assertTrue(out.fastPath(), "应走精确错误码快路径");
        verifyNoInteractions(rerank);
        assertEquals(3, out.chunks().size(), "finalTopK 不变");
        assertEquals(List.of("F1", "F2", "E"), ids(out.chunks()),
                "精确命中被降权挤出 Top-K 时，替换最后一槽保位；fresh 仍排前面");
    }

    @Test
    void fastPathKeepsStaleExactHitWhenLeadExceedsFactorBand() throws Exception {
        String code = "51103_H2_CONCURRENT_WRITE_CORRUPTION";
        when(es.search(anyString(), anyString(), anyInt(), anyInt())).thenReturn(List.of(
                chunk("S", STALE, 0, 0, List.of(code)), chunk("F", FRESH, 0, 0)));
        when(qdrant.search(anyString(), anyString(), anyInt(), anyInt())).thenReturn(List.of(
                chunk("S", STALE, 0, 0, List.of(code))));

        SearchOutcome out = service().search(code + " MVStoreException: File is corrupted",
                "tenant-demo", 1, "hybrid", TODAY);

        assertTrue(out.fastPath());
        assertEquals(List.of("S", "F"), ids(out.chunks()), "基础分 2 倍领先时旧文档仍第一");
    }

    @Test
    void rerankFailureDecaysFullFusedPoolNotJustTopK() throws Exception {
        props = props(4, 0.90, 0.97);
        when(es.search(anyString(), anyString(), anyInt(), anyInt())).thenReturn(List.of(
                chunk("S", STALE, 0, 0), chunk("F", FRESH, 0, 0),
                chunk("X", FRESH, 0, 0), chunk("Y", FRESH, 0, 0)));
        when(qdrant.search(anyString(), anyString(), anyInt(), anyInt())).thenReturn(List.of());
        when(rerank.rerank(anyString(), anyList(), anyInt())).thenThrow(new RuntimeException("rerank down"));

        SearchOutcome out = service().search("数据库连接池耗尽的排查步骤", "tenant-demo", 1, "hybrid", TODAY);

        verify(metrics, times(1)).rerankFailed();
        // RRF: F 1/62 > X 1/63 > Y 1/64 > S 1/61*0.9；若先截 finalTopK 再降权，Y 不会出现。
        assertEquals(List.of("F", "X", "Y", "S"), ids(out.chunks()),
                "rerank 失败必须对完整 fused 池降权后再截断");
        assertEquals(1.0, out.topRelevance(), 1e-9, "未应用 rerank 不门控");
    }

    @Test
    void killSwitchFactorsOfOneRestoreBaseOrder() throws Exception {
        props = props(3, 1.0, 1.0);
        when(es.search(anyString(), anyString(), anyInt(), anyInt())).thenReturn(List.of(
                chunk("S", STALE, 0, 0), chunk("F", FRESH, 0, 0)));

        SearchOutcome out = service().search("数据库连接池耗尽的排查步骤", "tenant-demo", 1, "es_only", TODAY);

        assertEquals(List.of("S", "F"), ids(out.chunks()), "因子全 1.0 时排序回到 K1 的纯基础分序");
    }
}
