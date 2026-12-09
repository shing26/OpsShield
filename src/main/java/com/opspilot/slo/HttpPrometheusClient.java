package com.opspilot.slo;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalDouble;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * JDK {@link HttpClient} 实现的 Prometheus 只读客户端（ADR-0055）。
 *
 * <p><b>出口纪律</b>：只允许 {@code http} + 环回主机（解析后**所有** IP 仍环回）、无 userinfo、
 * 不跟随重定向、不发送凭证、响应体上限 1 MiB。这些不是"最佳实践"，而是把看板限制成
 * "本机 Prometheus 的只读视图"的边界——一旦放开，这个端点就会变成任意 URL 的 PromQL 代理。
 *
 * <p><b>失败语义</b>：连不上 / 超时 / 非 2xx / JSON 形状不对 → {@link PrometheusException}；
 * 由 {@link SloService} 统一收敛成 HTTP 200 + {@code status=unavailable}，不重试、不返回旧数。
 */
public final class HttpPrometheusClient implements PrometheusClient {

    private static final Logger log = LoggerFactory.getLogger(HttpPrometheusClient.class);
    private static final int MAX_BODY_BYTES = 1024 * 1024;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final String baseUrl;
    private final Duration readTimeout;
    private final HttpClient http;

    public HttpPrometheusClient(SloProperties props) {
        this.baseUrl = validateLoopbackUrl(props.prometheusUrl());
        this.readTimeout = props.readTimeout();
        this.http = HttpClient.newBuilder()
                .connectTimeout(props.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .version(HttpClient.Version.HTTP_1_1)
                .build();
        log.info("SLO 看板数据源：{}（环回、只读、不跟随重定向）", baseUrl);
    }

    @Override
    public OptionalDouble queryScalar(String promql, Instant at) throws PrometheusException {
        String time = Double.toString(at.toEpochMilli() / 1000.0);
        URI uri = URI.create(baseUrl + "/api/v1/query?query="
                + URLEncoder.encode(promql, StandardCharsets.UTF_8) + "&time=" + time);
        JsonNode root = getJson(uri);
        if (!"success".equals(root.path("status").asText())) {
            throw new PrometheusException("prometheus_bad_response",
                    "Prometheus 查询未成功: " + root.path("status").asText("unknown"));
        }
        JsonNode result = root.path("data").path("result");
        if (!result.isArray()) {
            throw new PrometheusException("prometheus_bad_response", "查询响应缺少 data.result 数组");
        }
        if (result.isEmpty()) {
            return OptionalDouble.empty();
        }
        JsonNode value = result.get(0).path("value");
        if (!value.isArray() || value.size() < 2) {
            throw new PrometheusException("prometheus_bad_response", "查询响应缺少 value 二元组");
        }
        try {
            return OptionalDouble.of(Double.parseDouble(value.get(1).asText()));
        } catch (NumberFormatException e) {
            throw new PrometheusException("prometheus_bad_response", "样本值不是数字", e);
        }
    }

    @Override
    public List<AlertSnapshot> alerts() throws PrometheusException {
        JsonNode root = getJson(URI.create(baseUrl + "/api/v1/alerts"));
        if (!"success".equals(root.path("status").asText())) {
            throw new PrometheusException("prometheus_bad_response", "告警查询未成功");
        }
        JsonNode alerts = root.path("data").path("alerts");
        if (!alerts.isArray()) {
            throw new PrometheusException("prometheus_bad_response", "告警响应缺少 data.alerts 数组");
        }
        List<AlertSnapshot> out = new ArrayList<>();
        for (JsonNode a : alerts) {
            String name = a.path("labels").path("alertname").asText("");
            String state = a.path("state").asText("");
            String severity = a.path("labels").path("severity").asText("");
            String value = a.path("value").asText(null);
            Instant activeAt = parseInstant(a.path("activeAt").asText(""));
            out.add(new AlertSnapshot(name, state, activeAt, value, severity));
        }
        return out;
    }

    private JsonNode getJson(URI uri) throws PrometheusException {
        HttpRequest req = HttpRequest.newBuilder(uri)
                .timeout(readTimeout)
                .header("Accept", "application/json")
                .GET()
                .build();
        HttpResponse<InputStream> resp;
        try {
            resp = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
        } catch (java.net.http.HttpTimeoutException e) {
            throw new PrometheusException("prometheus_timeout", "Prometheus 读取超时", e);
        } catch (IOException e) {
            throw new PrometheusException("prometheus_unreachable", "Prometheus 不可达", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new PrometheusException("prometheus_unreachable", "Prometheus 读取被中断", e);
        }
        try (InputStream in = resp.body()) {
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new PrometheusException("prometheus_bad_response",
                        "Prometheus HTTP " + resp.statusCode());
            }
            String body = readCapped(in);
            try {
                return MAPPER.readTree(body);
            } catch (RuntimeException e) {
                throw new PrometheusException("prometheus_bad_response", "Prometheus 响应不是合法 JSON", e);
            }
        } catch (IOException e) {
            throw new PrometheusException("prometheus_bad_response", "Prometheus 响应读取失败", e);
        }
    }

    private static String readCapped(InputStream in) throws IOException, PrometheusException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            total += n;
            if (total > MAX_BODY_BYTES) {
                throw new PrometheusException("prometheus_bad_response",
                        "Prometheus 响应超过 1 MiB 上限");
            }
            out.write(buf, 0, n);
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    private static Instant parseInstant(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            Instant i = Instant.parse(raw);
            // Prometheus 对未触发的告警给 0001-01-01T00:00:00Z；这不是事实时间。
            return i.getEpochSecond() <= 0 ? null : i;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * 启动期 URL 校验（ADR-0055）：只允许 http + 环回，无 userinfo，无 query/fragment。
     *
     * <p>逐条解析 IP 而不是只比主机名字符串：hosts 文件被改或 DNS rebinding 都能让
     * {@code localhost} 指向远端，那样"环回白名单"就成了内网跳板。
     */
    static String validateLoopbackUrl(String raw) {
        String url = raw == null ? "" : raw.trim();
        if (url.isEmpty()) {
            throw new IllegalArgumentException("opspilot.slo.prometheus-url 不能为空");
        }
        URI u;
        try {
            u = URI.create(url);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("opspilot.slo.prometheus-url 非法: " + url, e);
        }
        String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase();
        if (!"http".equals(scheme)) {
            throw new IllegalArgumentException(
                    "opspilot.slo.prometheus-url 只允许 http（本期只接环回 Prometheus），实际: " + scheme);
        }
        if (u.getUserInfo() != null) {
            throw new IllegalArgumentException("opspilot.slo.prometheus-url 不得携带 userinfo");
        }
        if (u.getRawQuery() != null || u.getRawFragment() != null) {
            throw new IllegalArgumentException("opspilot.slo.prometheus-url 不得携带 query/fragment");
        }
        String host = u.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("opspilot.slo.prometheus-url 缺少主机名");
        }
        String bareHost = host.startsWith("[") && host.endsWith("]")
                ? host.substring(1, host.length() - 1) : host;
        try {
            for (InetAddress a : InetAddress.getAllByName(bareHost)) {
                if (!a.isLoopbackAddress()) {
                    throw new IllegalArgumentException(
                            "opspilot.slo.prometheus-url 解析到非环回地址: " + bareHost + " -> " + a.getHostAddress());
                }
            }
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException("opspilot.slo.prometheus-url 主机无法解析: " + bareHost, e);
        }
        String normalized = url;
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }

    /** 供 SloService 组装 {@code source.url} 与 {@code links}；已是规范化后的无尾斜杠形式。 */
    public String baseUrl() {
        return baseUrl;
    }
}
