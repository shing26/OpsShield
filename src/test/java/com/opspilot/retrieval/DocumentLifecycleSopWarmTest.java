package com.opspilot.retrieval;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import com.opspilot.cache.L2SemanticCacheService;
import com.opspilot.config.OpsPilotProperties;
import com.opspilot.ingest.IngestionRunner;
import com.opspilot.llm.EmbeddingClient;
import com.opspilot.store.KvStore;
import io.qdrant.client.QdrantClient;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * K1 AC7 的跨切面测试：归档文档不得进入 SOP 补灌。
 *
 * <p>放在 retrieval 包而不是 ingest 包，是因为这条不变式属于 {@link DocumentLifecycle}
 * 在 SOP 腿上的消费契约，不是 {@code IngestionRunner} 自身的 TTL/补灌行为——
 * 后者已由 ingest 包的既有测试覆盖。检索/SOP 共用同一判据是本切片的硬要求。
 */
class DocumentLifecycleSopWarmTest {

    @TempDir
    Path tmp;

    private static OpsPilotProperties liveProps() {
        // 与既有 ingest 测试同形：全 null 由属性对象自身补默认值，storage 非 memory。
        return new OpsPilotProperties(null, null, null, null, null, null, null, null);
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> emptyProvider() {
        ObjectProvider<T> p = mock(ObjectProvider.class);
        when(p.getIfAvailable()).thenReturn(null);
        return p;
    }

    private static String sopLine(String chunkId, String docId, String text, String status) {
        return "{"
                + "\"chunk_id\":\"" + chunkId + "\",\"doc_id\":\"" + docId + "\",\"type\":\"sop\","
                + "\"text\":\"" + text + "\",\"breadcrumb\":\"止损操作\","
                + "\"metadata\":{\"service\":\"orders\",\"endpoint\":null,\"method\":null,"
                + "\"error_codes\":[\"50012_DB_TIMEOUT\"],\"auth_level\":2,\"env\":\"prod\",\"tenant\":\"t1\","
                + "\"doc_version\":2,\"doc_status\":\"" + status + "\"}}";
    }

    private String chunksFile(String... lines) throws Exception {
        Path p = tmp.resolve("chunks-" + System.nanoTime() + ".jsonl");
        Files.writeString(p, String.join("\n", lines) + "\n");
        return p.toString();
    }

    private IngestionRunner runner(KvStore store, String chunksPath) {
        return new IngestionRunner(emptyProvider(), emptyProvider(), store, emptyProvider(),
                mock(EmbeddingClient.class), liveProps(), mock(L2SemanticCacheService.class), chunksPath);
    }

    @Test
    void archivedOnlyTenantIsNotTreatedAsMissingForSopWarm() throws Exception {
        KvStore store = mock(KvStore.class);
        // 若过滤掉归档这一步失效，t1 会被判为「清单缺失」而触发补灌。
        when(store.mapIsEmpty("sop:t1:steps")).thenReturn(true);

        assertDoesNotThrow(() -> runner(store,
                chunksFile(sopLine("c-old", "doc-old", "已下线步骤", "archived"))).ensureSopWarm());

        verify(store, never()).deleteByPrefix(anyString());
        verify(store, never()).mapPut(anyString(), anyString(), anyString());
        verify(store, never()).setAdd(anyString(), anyString());
        verify(store, never()).expire(anyString(), any());
    }

    @Test
    void archivedChunkIsSkippedWhenSharedTenantIsWarmed() throws Exception {
        KvStore store = mock(KvStore.class);
        when(store.mapIsEmpty("sop:t1:steps")).thenReturn(true);

        runner(store, chunksFile(
                sopLine("c-live", "doc-live", "在线步骤", "active"),
                sopLine("c-old", "doc-old", "已下线步骤", "archived"))).ensureSopWarm();

        verify(store).mapPut("sop:t1:steps", "doc-live", "在线步骤");
        verify(store, never()).mapPut(anyString(), eq("doc-old"), anyString());
        verify(store, never()).setAdd(anyString(), eq("doc-old"));
    }
}
