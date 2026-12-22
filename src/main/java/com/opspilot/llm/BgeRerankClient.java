package com.opspilot.llm;

import com.opspilot.config.OpsPilotProperties;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * OS-RERANK-1 可选 BGE sidecar 客户端。
 *
 * <p>协议刻意保持很小：{@code POST /rerank} 请求体 {@code {query, documents}}，响应体
 * {@code {scores:[...]}}，scores 与 documents 一一对应。权重由 sidecar 从仓库外缓存加载，
 * 本客户端不携带模型，也不在模型不可用时假装成功——异常交给检索层回退既有精排。
 */
public class BgeRerankClient {

    private final OpsPilotProperties props;
    private final HttpClient http;
    private final ObjectMapper json;

    public BgeRerankClient(OpsPilotProperties props) {
        this(props, HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(props.retrieval().bgeRerankTimeoutMs()))
                .build(), new ObjectMapper());
    }

    BgeRerankClient(OpsPilotProperties props, HttpClient http, ObjectMapper json) {
        this.props = props;
        this.http = http;
        this.json = json;
    }

    public List<RerankClient.Ranked> rerank(String query, List<String> documents, int topN) {
        if (documents.isEmpty()) {
            return List.of();
        }
        var cfg = props.retrieval();
        if (!cfg.bgeRerankActive()) {
            throw new IllegalStateException("BGE rerank 未开启");
        }
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("query", query);
            body.put("documents", documents);
            String base = cfg.bgeRerankUrl().replaceAll("/+$", "");
            HttpRequest request = HttpRequest.newBuilder(URI.create(base + "/rerank"))
                    .timeout(Duration.ofMillis(cfg.bgeRerankTimeoutMs()))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IllegalStateException("BGE rerank HTTP " + response.statusCode());
            }
            JsonNode scores = json.readTree(response.body()).path("scores");
            if (!scores.isArray() || scores.size() != documents.size()) {
                throw new IllegalStateException(
                        "BGE rerank 响应 scores 数量与候选数不一致：期望 " + documents.size());
            }
            List<RerankClient.Ranked> out = new ArrayList<>(scores.size());
            for (int i = 0; i < scores.size(); i++) {
                JsonNode node = scores.get(i);
                if (!node.isNumber()) {
                    throw new IllegalStateException("BGE rerank score 非数值：index=" + i);
                }
                double score = node.asDouble();
                if (!Double.isFinite(score)) {
                    throw new IllegalStateException("BGE rerank score 非有限值：index=" + i);
                }
                out.add(new RerankClient.Ranked(i, score));
            }
            out.sort(Comparator.comparingDouble(RerankClient.Ranked::score).reversed()
                    .thenComparingInt(RerankClient.Ranked::index));
            return List.copyOf(out.subList(0, Math.min(topN, out.size())));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("BGE rerank 被中断", e);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("BGE rerank 调用失败", e);
        }
    }
}
