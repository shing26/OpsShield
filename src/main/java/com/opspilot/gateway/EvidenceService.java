package com.opspilot.gateway;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.search.Hit;
import com.opspilot.config.OpsPilotProperties;
import com.opspilot.retrieval.EsSearchService;
import com.opspilot.retrieval.IdentityFilter;
import com.opspilot.retrieval.InMemoryIndex;
import com.opspilot.retrieval.ScoredChunk;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * 证据正文下钻的读取面（单条、只读）。
 *
 * <p><b>为什么单开一个 service</b>：memory 与 live 的取数形态不同（内存遍历 / ES {@code _search}+ids），
 * 但对外只暴露一个语义——「该身份可见的 chunk 正文」。把它放在检索链路之外，是为了不触碰
 * {@code InMemoryIndex.visible/byId} 与 {@code HybridSearchService} 的既有语义：
 * 下钻允许读 archived（ADR-0051「归档保留用于旧答案复核」），而检索入口必须继续硬排除。
 *
 * <p><b>live 为什么用 ids 查询而不是 {@code _doc/<id>}</b>：chunkId 含 {@code ::}、{@code /}、空格与中文，
 * {@code /} 在路径参数里会被编码成 {@code %2F}，Tomcat 默认拒绝；ids 查询把 id 放在请求体里，
 * 完全绕开这层。代价是走一次 search，仍只取 1 条，可忽略。
 *
 * <p><b>二次校验</b>：ES {@code _search} 的 filter 是查询条件，不是取出后的授权判据。取回文档后
 * 必须再次校验 tenant 相等且 {@code auth_level <= 用户等级}——否则「查询条件写错」会直接变成越权。
 * 任一不满足都返回 {@code null}，由控制器统一映射为 404（三种原因响应体一致，防枚举）。
 */
@Component
public class EvidenceService {

    private final ObjectProvider<InMemoryIndex> memoryIndex;
    private final ObjectProvider<ElasticsearchClient> es;
    private final OpsPilotProperties props;

    public EvidenceService(ObjectProvider<InMemoryIndex> memoryIndex,
                           ObjectProvider<ElasticsearchClient> es,
                           OpsPilotProperties props) {
        this.memoryIndex = memoryIndex;
        this.es = es;
        this.props = props;
    }

    /**
     * 按 chunkId + 身份取一条切片；不存在 / 跨租户 / 越级一律返回 {@code null}。
     *
     * <p>live 模式下 ES 不可用时抛 {@link Exception}，由控制器映射成 503——绝不回退成空结果，
     * 否则「存储挂了」与「引用失效」在客户端会长得一模一样。
     */
    public ScoredChunk byChunkIdForEvidence(String chunkId, String tenant, int authLevel) throws Exception {
        if (props.storage().inMemory()) {
            InMemoryIndex index = memoryIndex.getIfAvailable();
            if (index == null) throw new IllegalStateException("storage.mode=memory 但 InMemoryIndex 未装配");
            InMemoryIndex.Doc doc = index.byIdForEvidence(chunkId, tenant, authLevel);
            if (doc == null) return null;
            // 二次校验：索引方法本身已经过滤，这里仍按契约显式复核一遍（不信任单一防线）。
            if (!IdentityFilter.matches(tenant, authLevel, doc.tenant(), doc.chunk().authLevel())) {
                return null;
            }
            return doc.chunk();
        }

        ElasticsearchClient client = es.getIfAvailable();
        if (client == null) throw new IllegalStateException("storage.mode=live 但 ES 客户端未装配");
        SearchResponse<Map> resp = client.search(s -> s
                .index(props.es().index())
                .size(1)
                .query(q -> q.bool(b -> b.filter(evidenceFilters(chunkId, tenant, authLevel)))),
                Map.class);
        if (resp.hits() == null || resp.hits().hits().isEmpty()) return null;
        Hit<Map> hit = resp.hits().hits().get(0);
        if (hit.source() == null) return null;

        Map<String, Object> src = hit.source();
        Map<String, Object> meta = metadata(src);
        ScoredChunk chunk = fromSource(src, meta);
        String docTenant = meta.get("tenant") instanceof String t ? t : null;
        // 二次校验（见类注释）：查询条件不是授权判据。
        if (!tenant.equals(docTenant) || chunk.authLevel() > authLevel) return null;
        return chunk;
    }

    /**
     * 单条读取的过滤条件：ids + tenant 等值 + auth_level lte。
     *
     * <p>**刻意不加** {@code doc_status=active}：归档文档仍可被历史引用复核（ADR-0051）。
     * 身份两维复用 {@link EsSearchService#identityFilters}，与检索面同一份判据。
     */
    static List<Query> evidenceFilters(String chunkId, String tenant, int authLevel) {
        List<Query> filters = new ArrayList<>();
        filters.add(Query.of(q -> q.ids(i -> i.values(List.of(chunkId)))));
        filters.addAll(EsSearchService.identityFilters(tenant, authLevel));
        return List.copyOf(filters);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> metadata(Map<String, Object> src) {
        Object value = src.get("metadata");
        return value instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    @SuppressWarnings("unchecked")
    private static ScoredChunk fromSource(Map<String, Object> src, Map<String, Object> meta) {
        return new ScoredChunk(
                (String) src.get("chunk_id"),
                (String) src.get("doc_id"),
                (String) src.get("type"),
                (String) src.get("text"),
                (String) src.get("breadcrumb"),
                meta.get("service") instanceof String s ? s : "",
                meta.get("error_codes") instanceof List<?> l ? (List<String>) l : List.of(),
                meta.get("auth_level") instanceof Number n ? n.intValue() : 1,
                blankToNull((String) meta.get("doc_digest")),
                blankToNull((String) meta.get("reviewed_at")),
                meta.get("doc_version") instanceof Number n ? n.intValue() : null,
                blankToNull((String) meta.get("doc_status")),
                new ScoredChunk.Scores(0, 0, 0, 0));
    }

    /** 与 {@code EsSearchService} 同口径：ES 缺失值是空串，统一归一回 null。 */
    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }
}
