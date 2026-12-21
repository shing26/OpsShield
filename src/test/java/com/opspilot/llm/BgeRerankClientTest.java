package com.opspilot.llm;

import com.opspilot.config.OpsPilotProperties;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** BGE sidecar 协议：正常分数、非 2xx、畸形响应、超时必须失败给检索层回退。 */
class BgeRerankClientTest {

    private HttpServer server;
    private ExecutorService executor;

    @AfterEach
    void tearDown() {
        if (server != null) server.stop(0);
        if (executor != null) executor.shutdownNow();
    }

    private BgeRerankClient clientFor(String response, int status, long delayMs, int timeoutMs)
            throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        executor = Executors.newCachedThreadPool();
        server.setExecutor(executor);
        server.createContext("/rerank", exchange -> {
            try {
                if (delayMs > 0) Thread.sleep(delayMs);
                byte[] body = response.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, body.length);
                exchange.getResponseBody().write(body);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        server.start();
        String url = "http://127.0.0.1:" + server.getAddress().getPort();
        OpsPilotProperties props = new OpsPilotProperties(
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
                        true, 0.7, 50, url, timeoutMs),
                new OpsPilotProperties.Degrade(5, 3, 30));
        return new BgeRerankClient(props);
    }

    @Test
    void scoresAreMappedBackToInputIndexesAndSorted() throws Exception {
        BgeRerankClient client = clientFor("{\"scores\":[0.2,0.9]}", 200, 0, 500);

        List<RerankClient.Ranked> ranked = client.rerank("q", List.of("a", "b"), 2);

        assertEquals(List.of(new RerankClient.Ranked(1, 0.9),
                new RerankClient.Ranked(0, 0.2)), ranked);
    }

    @Test
    void non2xxFailsClosed() throws Exception {
        BgeRerankClient client = clientFor("{\"error\":\"model_unavailable\"}", 503, 0, 500);
        assertThrows(IllegalStateException.class,
                () -> client.rerank("q", List.of("a", "b"), 2));
    }

    @Test
    void malformedOrIncompleteScoresFailClosed() throws Exception {
        BgeRerankClient client = clientFor("{\"scores\":[0.2]}", 200, 0, 500);
        assertThrows(IllegalStateException.class,
                () -> client.rerank("q", List.of("a", "b"), 2));
    }

    @Test
    void timeoutFailsClosed() throws Exception {
        BgeRerankClient client = clientFor("{\"scores\":[0.2,0.8]}", 200, 250, 50);
        assertThrows(IllegalStateException.class,
                () -> client.rerank("q", List.of("a", "b"), 2));
    }
}
