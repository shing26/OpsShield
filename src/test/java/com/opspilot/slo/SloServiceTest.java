package com.opspilot.slo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * SLO 计算的判据锁（ADR-0055）。
 *
 * <p>这些用例守的是"看板会不会骗人"：覆盖不足时不得给绿色、延迟桶缺失时不得回退旧直方图、
 * 缺失不得填 0、`failed > total` 不得夹值、Prometheus 断流必须 200 + unavailable。
 * 每条都用可注入 fake 客户端跑，不依赖本机 Prometheus。
 */
class SloServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-09T00:00:00Z");
    private static final Pattern WINDOW = Pattern.compile("\\[(5m|1h|6h|30d)\\]");

    private Fake client;
    private SloService service;

    @BeforeEach
    void setUp() {
        client = new Fake();
        service = new SloService(client, new SloProperties(
                "http://127.0.0.1:9090", 1000, 2500, 5000, 0.995, 0.995, 0.95, 1000));
        service.clock = Clock.fixed(NOW, ZoneOffset.UTC);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> slo(Map<String, Object> d, String id) {
        return ((List<Map<String, Object>>) d.get("slos")).stream()
                .filter(s -> id.equals(s.get("id"))).findFirst().orElseThrow();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> coverage(Map<String, Object> d) {
        return (Map<String, Object>) d.get("coverage");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> budget(Map<String, Object> slo) {
        return (Map<String, Object>) slo.get("error_budget");
    }

    @Test
    void okScenarioMeasuresBothSlosAndBudget() {
        Map<String, Object> d = service.summary();
        assertEquals("ok", d.get("status"));
        assertEquals(1, d.get("schema"));
        assertEquals("deployment", d.get("scope"));
        assertNull(d.get("tenant"));
        assertEquals("7d", coverage(d).get("window"));
        assertEquals(Boolean.TRUE, coverage(d).get("passed"));
        assertEquals(1.0, coverage(d).get("scrape_ratio"));

        Map<String, Object> avail = slo(d, "availability");
        assertEquals("30d", avail.get("window"));
        assertEquals(0.999, (Double) avail.get("sli"), 1e-12);
        assertEquals(Boolean.TRUE, avail.get("slo_met"));
        assertEquals(0.005, (Double) budget(avail).get("total"), 1e-12);
        assertEquals(0.001, (Double) budget(avail).get("consumed"), 1e-12);
        assertEquals(0.004, (Double) budget(avail).get("remaining"), 1e-12);
        assertEquals(0.8, (Double) budget(avail).get("remaining_ratio"), 1e-12);

        Map<String, Object> lat = slo(d, "latency_ttft");
        assertEquals(0.98, (Double) lat.get("sli"), 1e-12);
        assertEquals(Boolean.TRUE, lat.get("slo_met"));
        assertEquals(3.0, (Double) lat.get("threshold_seconds"), 1e-12);
        assertEquals(0.05, (Double) budget(lat).get("total"), 1e-12);
        assertEquals("ok", lat.get("status"));
        assertTrue(((String) ((Map<?, ?>) lat.get("queries")).get("30d")).contains("le=\"3.0\""));
    }

    @Test
    @SuppressWarnings("unchecked")
    void coverageBelowGateForcesPartialAndNullsBothSloMet() {
        client.up = 518.0;
        client.upTotal = 1000.0;
        Map<String, Object> d = service.summary();
        assertEquals("partial", d.get("status"));
        assertEquals(Boolean.FALSE, coverage(d).get("passed"));
        Map<String, Object> avail = slo(d, "availability");
        Map<String, Object> lat = slo(d, "latency_ttft");
        assertEquals(0.999, (Double) avail.get("sli"), 1e-12, "覆盖不足时数字可展示");
        assertNull(avail.get("slo_met"), "覆盖门禁失败：两条都不得给结论");
        assertNull(lat.get("slo_met"));
        assertEquals("partial", avail.get("status"));
        assertTrue(((List<String>) d.get("reasons")).contains("coverage_below_gate"));
    }

    @Test
    void emptyVectorsAreNoDataNeverZero() {
        client.allMissing = true;
        Map<String, Object> d = service.summary();
        assertEquals("no_data", d.get("status"));
        assertNull(coverage(d).get("scrape_ratio"));
        assertNull(coverage(d).get("passed"));
        Map<String, Object> avail = slo(d, "availability");
        assertNull(avail.get("sli"));
        assertNull(avail.get("slo_met"));
        assertEquals("no_data", avail.get("status"));
        assertNull(slo(d, "latency_ttft").get("sli"));
    }

    @Test
    void latencyBucketMissingIsUnsupportedAndNeverFallsBack() {
        client.bucketMissing = true;
        Map<String, Object> d = service.summary();
        Map<String, Object> lat = slo(d, "latency_ttft");
        assertEquals("unsupported", lat.get("status"));
        assertEquals("latency_bucket_missing", lat.get("reason"));
        assertNull(lat.get("sli"), "桶缺失时不得回退旧直方图的 2.863s 桶");
        assertNull(lat.get("slo_met"));
        assertEquals("partial", d.get("status"));
        // 单条缺失只影响该条：可用性仍可判定。
        assertEquals(Boolean.TRUE, slo(d, "availability").get("slo_met"));
    }

    @Test
    void failedGreaterThanTotalIsNullNotClamped() {
        client.failed = 5.0;
        client.total = 3.0;
        Map<String, Object> d = service.summary();
        Map<String, Object> avail = slo(d, "availability");
        assertNull(avail.get("sli"), "failed > total 是口径错误，不得夹成 0/1");
        assertEquals("no_data", avail.get("status"));
        assertEquals("ratio_out_of_range", avail.get("reason"));
        assertNull(avail.get("slo_met"));
    }

    @Test
    void zeroDenominatorIsNoData() {
        client.total = 0.0;
        Map<String, Object> d = service.summary();
        Map<String, Object> avail = slo(d, "availability");
        assertEquals("no_data", avail.get("status"));
        assertEquals("zero_denominator", avail.get("reason"));
        assertNull(avail.get("sli"));
    }

    @Test
    void nonFiniteValueBecomesNullAndNeverLeaksNaN() {
        client.total = Double.NaN;
        Map<String, Object> d = service.summary();
        Map<String, Object> avail = slo(d, "availability");
        assertEquals("no_data", avail.get("status"));
        assertEquals("non_finite", avail.get("reason"));
        assertNull(avail.get("sli"));
        assertNull(((Map<?, ?>) avail.get("denominator")).get("value"),
                "响应里绝不能出现 NaN/Infinity");
    }

    @Test
    void prometheusFailureIsHttp200StyleUnavailableWithAllNulls() {
        client.unreachable = true;
        Map<String, Object> d = service.summary();
        assertEquals("unavailable", d.get("status"));
        assertTrue(((List<?>) d.get("reasons")).contains("prometheus_unreachable"));
        for (String id : List.of("availability", "latency_ttft")) {
            Map<String, Object> s = slo(d, id);
            assertNull(s.get("sli"));
            assertNull(s.get("slo_met"));
        }
        assertEquals("unavailable", d.get("alerts_status"));
        assertEquals(3, ((List<?>) d.get("alerts")).size());
        assertEquals("no_data", coverage(d).get("passed") == null ? "no_data" : "unexpected");
    }

    @Test
    void alertsFailureDoesNotChangeSloVerdict() {
        client.alertsFail = true;
        Map<String, Object> d = service.summary();
        assertEquals("ok", d.get("status"), "告警面失败只降级告警条，不拖垮 SLO 主体");
        assertEquals("unavailable", d.get("alerts_status"));
        assertEquals(Boolean.TRUE, slo(d, "availability").get("slo_met"));
        List<?> alerts = (List<?>) d.get("alerts");
        assertEquals(3, alerts.size());
        for (Object row : alerts) {
            assertEquals("inactive", ((Map<?, ?>) row).get("state"));
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void burnUsesPerWindowRatioAndCanBeNegativeFree() {
        client.failedByWindow.put("5m", 5.0);
        client.totalByWindow.put("5m", 100.0);   // sli 0.95 → burn 10
        Map<String, Object> d = service.summary();
        Map<String, Object> avail = slo(d, "availability");
        Map<String, Object> burn = (Map<String, Object>) avail.get("burn");
        assertEquals(10.0, (Double) burn.get("5m"), 1e-9);
        assertEquals(0.2, (Double) burn.get("30d"), 1e-9);
        assertTrue(((Map<String, Object>) avail.get("queries")).keySet()
                .containsAll(List.of("5m", "1h", "6h", "30d")));
    }

    @Test
    void alertsMapThreeFixedNamesAndSeverity() {
        client.alertRows = List.of(
                new PrometheusClient.AlertSnapshot("OpsPilotDown", "firing",
                        Instant.parse("2026-12-09T04:03:06Z"), "0", "critical"));
        Map<String, Object> d = service.summary();
        List<?> alerts = (List<?>) d.get("alerts");
        assertEquals(3, alerts.size());
        Map<?, ?> down = (Map<?, ?>) alerts.get(2);
        assertEquals("OpsPilotDown", down.get("name"));
        assertEquals("firing", down.get("state"));
        assertEquals("2026-12-09T04:03:06Z", down.get("active_at"));
        assertEquals("inactive", ((Map<?, ?>) alerts.get(0)).get("state"));
        assertEquals("warning", ((Map<?, ?>) alerts.get(1)).get("severity"));
    }

    @Test
    void sourceReportsQueryCountAndEvaluatedAtIsShared() {
        Map<String, Object> d = service.summary();
        Map<?, ?> source = (Map<?, ?>) d.get("source");
        assertEquals("prometheus", source.get("kind"));
        assertEquals("http://127.0.0.1:9090", source.get("url"));
        assertTrue((Integer) source.get("query_count") > 0);
        assertEquals("2026-12-09T00:00:00Z", d.get("evaluated_at"));
        Map<?, ?> window = (Map<?, ?>) d.get("window");
        assertEquals("30d", window.get("duration"));
        assertEquals("UTC", window.get("timezone"));
        assertEquals("2026-11-09T00:00:00Z", window.get("start"));
        assertNotNull(d.get("diagnostics"));
    }

    // ---- fake client：按 PromQL 形状回答，窗口从 [5m|1h|6h|30d] 取 -------------------

    private static final class Fake implements PrometheusClient {
        Double failed = 1.0;
        Double total = 1000.0;
        Double good = 980.0;
        Double count = 1000.0;
        Double up = 6048.0;
        Double upTotal = 6048.0;
        Double last = 1765252986.0;
        Double http5xx = 0.01;
        boolean bucketMissing = false;
        boolean allMissing = false;
        boolean unreachable = false;
        boolean alertsFail = false;
        List<AlertSnapshot> alertRows = List.of();
        final Map<String, Double> failedByWindow = new HashMap<>();
        final Map<String, Double> totalByWindow = new HashMap<>();
        final List<String> queries = new ArrayList<>();

        private Double win(Map<String, Double> overrides, Double base, String q) {
            Matcher m = WINDOW.matcher(q);
            String w = m.find() ? m.group(1) : "30d";
            if (overrides != null && overrides.containsKey(w)) {
                return overrides.get(w);
            }
            return base;
        }

        @Override
        public OptionalDouble queryScalar(String promql, Instant at) throws PrometheusException {
            if (unreachable) {
                throw new PrometheusException("prometheus_unreachable", "fake down");
            }
            queries.add(promql);
            if (allMissing) {
                return OptionalDouble.empty();
            }
            if (promql.contains("sum_over_time(up")) {
                return of(up);
            }
            if (promql.contains("count_over_time(up")) {
                return of(upTotal);
            }
            if (promql.contains("timestamp(up")) {
                return of(last);
            }
            if (promql.contains("http_server_requests_seconds_count")) {
                return of(http5xx);
            }
            if (promql.contains("aiops_requests_failed_total")) {
                Double f = win(failedByWindow, failed, promql);
                Double t = win(totalByWindow, total, promql);
                if (promql.startsWith("1 -")) {
                    if (f == null || t == null || t <= 0) {
                        return OptionalDouble.empty();
                    }
                    return of(1.0 - f / t);
                }
                return of(f);
            }
            if (promql.contains("aiops_requests_total")) {
                return of(win(totalByWindow, total, promql));
            }
            if (promql.contains("aiops_ttft_slo_seconds_bucket")) {
                if (bucketMissing) {
                    return OptionalDouble.empty();
                }
                Double c = win(null, count, promql);
                if (promql.contains("aiops_ttft_slo_seconds_count")) {
                    if (c == null || c <= 0) {
                        return OptionalDouble.empty();
                    }
                    Double g = win(null, good, promql);
                    return g == null ? OptionalDouble.empty() : of(g / c);
                }
                return of(win(null, good, promql));
            }
            if (promql.contains("aiops_ttft_slo_seconds_count")) {
                return of(win(null, count, promql));
            }
            return OptionalDouble.empty();
        }

        private static OptionalDouble of(Double v) {
            return v == null ? OptionalDouble.empty() : OptionalDouble.of(v);
        }

        @Override
        public List<AlertSnapshot> alerts() throws PrometheusException {
            if (alertsFail) {
                throw new PrometheusException("prometheus_bad_response", "fake alerts 500");
            }
            return alertRows;
        }

        @Override
        public String baseUrl() {
            return "http://127.0.0.1:9090";
        }
    }
}
