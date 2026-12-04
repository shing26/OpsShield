package com.opspilot.gateway;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.json.JsonpDeserializer;
import co.elastic.clients.json.JsonpMapper;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.util.ObjectBuilder;
import com.opspilot.chunk.Chunk;
import com.opspilot.config.OpsPilotProperties;
import com.opspilot.retrieval.InMemoryIndex;
import com.opspilot.retrieval.ScoredChunk;
import java.io.StringReader;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 证据下钻的读取面（契约 §3 / §9 AC3–AC5）。
 *
 * <p>memory：正文逐字取回（含 archived），跨租户/越级返回空。
 * live：用 mock ES 断言「ids 查询 + 身份二维过滤 + size=1」的请求形状，以及 {@code _source}
 * 到响应字段的映射——不依赖真实 ES。
 */
class EvidenceServiceTest {

    private static final JsonpMapper MAPPER = new JacksonJsonpMapper();
    private static final AtomicReference<SearchRequest> CAPTURED = new AtomicReference<>();

    private ElasticsearchClient es;

    @BeforeEach
    void setUp() {
        es = mock(ElasticsearchClient.class);
        CAPTURED.set(null);
    }

    // ---------------- memory ----------------

    @Test
    void memoryReturnsFullTextIncludingPunctuation() throws Exception {
        String chunkId = "svc-a::GET /orders/{id} 中文 步骤";
        InMemoryIndex index = index(
                chunk(chunkId, "tenant-internal", 2, "active", "正文 :: / 中文 与空格"),
                chunk("c-other", "tenant-acme", 1, "active", "外部租户"));
        EvidenceService service = memoryService(index);

        ScoredChunk c = service.byChunkIdForEvidence(chunkId, "tenant-internal", 2);

        assertNotNull(c);
        assertEquals("正文 :: / 中文 与空格", c.text(), "正文必须逐字相等");
        assertEquals(chunkId, c.chunkId());
        assertEquals("active", c.docStatus());
    }

    @Test
    void memoryServesArchivedButStillRejectsCrossTenantAndOverLevel() throws Exception {
        String chunkId = "c-old::归档";
        InMemoryIndex index = index(
                chunk(chunkId, "tenant-internal", 2, "archived", "旧止损步骤"));
        EvidenceService service = memoryService(index);

        ScoredChunk archived = service.byChunkIdForEvidence(chunkId, "tenant-internal", 2);
        assertNotNull(archived, "归档文档必须可复核（ADR-0051）");
        assertEquals("archived", archived.docStatus());
        assertEquals("旧止损步骤", archived.text());

        assertNull(service.byChunkIdForEvidence(chunkId, "tenant-acme", 3), "跨租户不得读到");
        assertNull(service.byChunkIdForEvidence(chunkId, "tenant-internal", 1), "越级不得读到");
        assertNull(service.byChunkIdForEvidence("c-missing", "tenant-internal", 3));
    }

    // ---------------- live ----------------

    @Test
    void liveUsesIdsSearchWithIdentityFiltersAndMapsSource() throws Exception {
        String chunkId = "pay-service::GET /orders/{id} 中文";
        stubSearch(response(hit(chunkId, "tenant-internal", 2, "archived")));

        ScoredChunk c = liveService().byChunkIdForEvidence(chunkId, "tenant-internal", 3);

        SearchRequest req = CAPTURED.get();
        assertNotNull(req, "必须真的发出一次 ES 查询");
        assertEquals("opspilot-chunks-read", req.index().get(0), "查询侧只认别名");
        assertEquals(1, req.size(), "单条读取只取 1 条");

        List<Query> filters = req.query().bool().filter();
        assertEquals(3, filters.size(), "ids / tenant / auth_level 各一条 filter");
        assertTrue(filters.get(0).isIds(), "第一条必须是 ids 查询（避开 %2F 路径参数问题）");
        assertEquals(List.of(chunkId), filters.get(0).ids().values());
        assertEquals("metadata.tenant", filters.get(1).term().field());
        assertEquals("tenant-internal", filters.get(1).term().value().stringValue());
        assertEquals("metadata.auth_level", filters.get(2).range().field());
        assertEquals(3, filters.get(2).range().lte().to(Integer.class));
        assertTrue(filters.stream().noneMatch(q -> q.isTerm()
                        && "metadata.doc_status".equals(q.term().field())),
                "下钻不得过滤 doc_status：归档仍可读");

        assertNotNull(c);
        assertEquals(chunkId, c.chunkId());
        assertEquals("doc-1", c.docId());
        assertEquals("openapi", c.type());
        assertEquals("正文 :: / 中文", c.text());
        assertEquals("Ops > svc > 排查", c.breadcrumb());
        assertEquals("pay-service", c.service());
        assertEquals(2, c.authLevel());
        assertEquals("a1b2c3d4e5f6", c.docDigest());
        assertEquals("2026-09-16", c.reviewedAt());
        assertEquals(3, c.docVersion());
        assertEquals("archived", c.docStatus());
    }

    @Test
    void liveRechecksTenantAndLevelAfterFetch() throws Exception {
        String chunkId = "c-1";
        stubSearch(response(hit(chunkId, "tenant-internal", 2, "active")));

        assertNull(liveService().byChunkIdForEvidence(chunkId, "tenant-acme", 3),
                "查询条件之外必须二次校验 tenant");
        assertNull(liveService().byChunkIdForEvidence(chunkId, "tenant-internal", 1),
                "查询条件之外必须二次校验 auth_level");
    }

    @Test
    void liveEmptyHitsMeansMissing() throws Exception {
        stubSearch("""
                {"took":1,"timed_out":false,
                 "_shards":{"total":1,"successful":1,"skipped":0,"failed":0},
                 "hits":{"total":{"value":0,"relation":"eq"},"max_score":null,"hits":[]}}
                """);
        assertNull(liveService().byChunkIdForEvidence("c-missing", "tenant-internal", 3));
    }

    // ---------------- fixtures ----------------

    private static EvidenceService memoryService(InMemoryIndex index) {
        return new EvidenceService(provider(index), absent(), props("memory"));
    }

    private EvidenceService liveService() {
        return new EvidenceService(absent(), provider(es), props("live"));
    }

    private static InMemoryIndex index(Chunk... chunks) {
        InMemoryIndex index = new InMemoryIndex();
        index.load(List.of(chunks), null);
        return index;
    }

    private static Chunk chunk(String chunkId, String tenant, int level, String status, String text) {
        return new Chunk(chunkId, "doc-1", "markdown", text, "Ops > svc > 排查",
                new Chunk.Metadata("pay-service", null, null, List.of(), level, "prod", tenant, null,
                        "a1b2c3d4e5f6", "2026-09-16", 3, status));
    }

    private static String hit(String chunkId, String tenant, int level, String status) {
        return """
                {"_index":"opspilot-chunks-read","_id":"%s","_score":1.0,
                 "_source":{"chunk_id":"%s","doc_id":"doc-1","type":"openapi",
                   "text":"正文 :: / 中文","breadcrumb":"Ops > svc > 排查",
                   "metadata":{"service":"pay-service","auth_level":%d,"tenant":"%s",
                     "doc_digest":"a1b2c3d4e5f6","reviewed_at":"2026-09-16",
                     "doc_version":3,"doc_status":"%s"}}}
                """.formatted(chunkId, chunkId, level, tenant, status);
    }

    private static String response(String hits) {
        return """
                {"took":1,"timed_out":false,
                 "_shards":{"total":1,"successful":1,"skipped":0,"failed":0},
                 "hits":{"total":{"value":1,"relation":"eq"},"max_score":1.0,"hits":[%s]}}
                """.formatted(hits);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void stubSearch(String json) throws Exception {
        SearchResponse<Map> resp = parse(json);
        when(es.search(any(Function.class), eq(Map.class))).thenAnswer(inv -> {
            Function<SearchRequest.Builder, ObjectBuilder<SearchRequest>> fn = inv.getArgument(0);
            CAPTURED.set(fn.apply(new SearchRequest.Builder()).build());
            return resp;
        });
    }

    @SuppressWarnings("unchecked")
    private static SearchResponse<Map> parse(String json) {
        return SearchResponse.createSearchResponseDeserializer(JsonpDeserializer.<Map>of(Map.class))
                .deserialize(MAPPER.jsonProvider().createParser(new StringReader(json)), MAPPER);
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T bean) {
        ObjectProvider<T> p = mock(ObjectProvider.class);
        when(p.getIfAvailable()).thenReturn(bean);
        return p;
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> absent() {
        return mock(ObjectProvider.class);
    }

    private static OpsPilotProperties props(String mode) {
        return new OpsPilotProperties(
                new OpsPilotProperties.DashScope("http://mock", "", "m", 1024, "m", "m", 30, 3000, 15000, "mock"),
                new OpsPilotProperties.Storage(mode),
                new OpsPilotProperties.Es("http://localhost:9200", "opspilot-chunks-read", "elastic", "", 3000, 10000, 100, 100),
                new OpsPilotProperties.Qdrant("localhost", 6334, "c", "cache", ""),
                new OpsPilotProperties.Jwt("secret", 3600),
                new OpsPilotProperties.Cache(2, 0.95),
                new OpsPilotProperties.Storm(30, 60),
                new OpsPilotProperties.Retrieval(10, 10, 60, 20, 3, 800, 0.05),
                new OpsPilotProperties.Degrade(5, 3, 30));
    }
}
