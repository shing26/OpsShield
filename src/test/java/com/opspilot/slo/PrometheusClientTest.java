package com.opspilot.slo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.OptionalDouble;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Prometheus 只读客户端的边界锁（ADR-0055）。
 *
 * <p>锁三类事：① 环回校验真的拦非环回/https/userinfo（否则端点就成了任意 URL 的 PromQL 代理）；
 * ② 成功/空向量/非 2xx/超限/坏 JSON 的映射极性；③ 告警字段映射与"未触发时间"归一。
 */
class PrometheusClientTest {

    private HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
    }

    private String start(java.util.function.Consumer<HttpExchange> handler) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            handler.accept(exchange);
            exchange.close();
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static void respond(HttpExchange ex, int code, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(code, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static SloProperties props(String url) {
        return new SloProperties(url, 500, 1500, 3000, 0.995, 0.995, 0.95, 1000);
    }

    @Test
    void acceptsLoopbackAndNormalizesTrailingSlash() {
        assertEquals("http://127.0.0.1:9090",
                HttpPrometheusClient.validateLoopbackUrl("http://127.0.0.1:9090/"));
        assertEquals("http://localhost:9090",
                HttpPrometheusClient.validateLoopbackUrl(" http://localhost:9090 "));
        assertEquals("http://[::1]:9090",
                HttpPrometheusClient.validateLoopbackUrl("http://[::1]:9090"));
    }

    @Test
    void rejectsNonLoopbackHttpsUserInfoAndQuery() {
        assertThrows(IllegalArgumentException.class,
                () -> HttpPrometheusClient.validateLoopbackUrl("http://example.com:9090"));
        assertThrows(IllegalArgumentException.class,
                () -> HttpPrometheusClient.validateLoopbackUrl("https://127.0.0.1:9090"));
        assertThrows(IllegalArgumentException.class,
                () -> HttpPrometheusClient.validateLoopbackUrl("http://user:pw@127.0.0.1:9090"));
        assertThrows(IllegalArgumentException.class,
                () -> HttpPrometheusClient.validateLoopbackUrl("http://127.0.0.1:9090/api?x=1"));
        assertThrows(IllegalArgumentException.class,
                () -> HttpPrometheusClient.validateLoopbackUrl(""));
    }

    @Test
    void parsesFirstVectorSample() throws Exception {
        String base = start(ex -> {
            try {
                respond(ex, 200, "{\"status\":\"success\",\"data\":{\"resultType\":\"vector\","
                        + "\"result\":[{\"metric\":{},\"value\":[1765252986.0,\"0.999\"]}]}}");
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
        var client = new HttpPrometheusClient(props(base));
        OptionalDouble v = client.queryScalar("up", Instant.ofEpochSecond(1765252986L));
        assertTrue(v.isPresent());
        assertEquals(0.999, v.getAsDouble(), 1e-12);
        assertEquals(base, client.baseUrl());
    }

    @Test
    void emptyVectorIsEmptyNotZero() throws Exception {
        String base = start(ex -> {
            try {
                respond(ex, 200, "{\"status\":\"success\",\"data\":{\"resultType\":\"vector\","
                        + "\"result\":[]}}");
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
        var client = new HttpPrometheusClient(props(base));
        assertTrue(client.queryScalar("missing", Instant.now()).isEmpty(),
                "空向量必须 empty：填 0 会把『没有样本』伪装成『读数为 0』");
    }

    @Test
    void non2xxAndBadShapeAreBadResponse() throws Exception {
        String base = start(ex -> {
            try {
                respond(ex, 500, "boom");
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
        var client = new HttpPrometheusClient(props(base));
        var e = assertThrows(PrometheusClient.PrometheusException.class,
                () -> client.queryScalar("up", Instant.now()));
        assertEquals("prometheus_bad_response", e.reason());

        server.stop(0);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            try {
                respond(ex, 200, "{\"status\":\"success\",\"data\":{}}");
            } catch (IOException err) {
                throw new RuntimeException(err);
            }
        });
        server.start();
        var client2 = new HttpPrometheusClient(props(
                "http://127.0.0.1:" + server.getAddress().getPort()));
        var e2 = assertThrows(PrometheusClient.PrometheusException.class,
                () -> client2.queryScalar("up", Instant.now()));
        assertEquals("prometheus_bad_response", e2.reason());
    }

    @Test
    void oversizedBodyIsRejected() throws Exception {
        String base = start(ex -> {
            try {
                respond(ex, 200, "{\"status\":\"success\",\"data\":{\"result\":[\""
                        + "x".repeat(1024 * 1024 + 10) + "\"]}}");
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
        var client = new HttpPrometheusClient(props(base));
        var e = assertThrows(PrometheusClient.PrometheusException.class,
                () -> client.queryScalar("up", Instant.now()));
        assertEquals("prometheus_bad_response", e.reason());
    }

    @Test
    void unreachablePortIsUnreachable() throws Exception {
        // 绑定后立刻关闭：得到一个确定没有监听者的环回端口。
        int port;
        try (java.net.ServerSocket s = new java.net.ServerSocket(0, 1,
                java.net.InetAddress.getLoopbackAddress())) {
            port = s.getLocalPort();
        }
        var client = new HttpPrometheusClient(props("http://127.0.0.1:" + port));
        var e = assertThrows(PrometheusClient.PrometheusException.class,
                () -> client.queryScalar("up", Instant.now()));
        assertEquals("prometheus_unreachable", e.reason());
    }

    @Test
    void alertsMapFixedFieldsAndNormalizeZeroTime() throws Exception {
        String base = start(ex -> {
            try {
                respond(ex, 200, "{\"status\":\"success\",\"data\":{\"alerts\":["
                        + "{\"labels\":{\"alertname\":\"OpsPilotDown\",\"severity\":\"critical\"},"
                        + "\"state\":\"firing\",\"activeAt\":\"2026-12-09T04:03:06Z\",\"value\":\"0\"},"
                        + "{\"labels\":{\"alertname\":\"OpsPilotSloFastBurn\",\"severity\":\"critical\"},"
                        + "\"state\":\"pending\",\"activeAt\":\"0001-01-01T00:00:00Z\",\"value\":\"1\"}]}}");
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
        var client = new HttpPrometheusClient(props(base));
        List<PrometheusClient.AlertSnapshot> alerts = client.alerts();
        assertEquals(2, alerts.size());
        assertEquals("OpsPilotDown", alerts.get(0).name());
        assertEquals(Instant.parse("2026-12-09T04:03:06Z"), alerts.get(0).activeAt());
        assertFalse(alerts.get(1).activeAt() != null,
                "0001-01-01 是『未触发』占位，不得当成事实时间");
        assertEquals("critical", alerts.get(0).severity());
    }
}
