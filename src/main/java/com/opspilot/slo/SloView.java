package com.opspilot.slo;

import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * SLO 响应装配（ADR-0055 §3.5）：唯一把 {@link SloService.Snapshot} 变成 JSON 形状的地方。
 *
 * <p>所有键用 {@code put("...")} 字面量写出：{@code scripts/check_panel_contract.sh} 第 11 层
 * 逐字比对后端键与前端消费点，改名/删键即红。数字一律 JSON number 或 {@code null}——这里
 * 不产生 {@code NaN}/{@code Infinity}（缺失在 {@link SloService} 已收敛为 null）。
 */
final class SloView {

    static final int SCHEMA = 1;
    private static final String RUNBOOK = "docs/ops/slo-dashboard.md";

    private SloView() {}

    static Map<String, Object> render(SloService.Snapshot s, SloProperties props) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("schema", SCHEMA);
        out.put("scope", "deployment");
        out.put("tenant", null);
        out.put("window", window(s.windowStart(), s.windowEnd()));
        out.put("evaluated_at", rfc3339(s.evaluatedAt()));
        out.put("source", source(s.sourceUrl(), s.queryCount(), s.queryLatencyMs()));
        out.put("status", s.status());
        out.put("reasons", s.reasons());
        out.put("coverage", coverage(s.coverage()));
        out.put("slos", List.of(slo(s.availability()), slo(s.latency())));
        out.put("diagnostics", diagnostics(s.http5xxRatio()));
        out.put("alerts_status", s.alertsStatus());
        out.put("alerts", s.alerts());
        out.put("links", links(s.sourceUrl()));
        return out;
    }

    /** 数据源不可达：HTTP 200 + status=unavailable，全部数值 null，不返回旧读数。 */
    static Map<String, Object> unavailable(java.time.Instant evaluatedAt, String sourceUrl,
                                           int queryCount, long latencyMs, String reason,
                                           SloProperties props) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("schema", SCHEMA);
        out.put("scope", "deployment");
        out.put("tenant", null);
        out.put("window", window(evaluatedAt.minus(java.time.Duration.ofDays(30)), evaluatedAt));
        out.put("evaluated_at", rfc3339(evaluatedAt));
        out.put("source", source(sourceUrl, queryCount, latencyMs));
        out.put("status", "unavailable");
        out.put("reasons", List.of(reason));
        out.put("coverage", coverage(new SloService.Coverage(
                SloService.COVERAGE_WINDOW, null, null, null, null, props.coverageGate(), null)));
        out.put("slos", List.of(
                emptySlo("availability", "可用性", props.availabilityTarget(), null),
                emptySlo("latency_ttft", "首 token 延迟", props.latencyTarget(),
                        SloService.TTFT_THRESHOLD_SECONDS)));
        out.put("diagnostics", diagnostics(null));
        out.put("alerts_status", "unavailable");
        out.put("alerts", emptyAlerts());
        out.put("links", links(sourceUrl));
        return out;
    }

    private static Map<String, Object> window(java.time.Instant start, java.time.Instant end) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("start", rfc3339(start));
        m.put("end", rfc3339(end));
        m.put("duration", SloService.WINDOW);
        m.put("timezone", "UTC");
        return m;
    }

    private static Map<String, Object> source(String url, int queryCount, long latencyMs) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kind", "prometheus");
        m.put("url", url);
        m.put("job", SloService.JOB);
        m.put("query_count", queryCount);
        m.put("query_latency_ms", latencyMs);
        return m;
    }

    private static Map<String, Object> coverage(SloService.Coverage c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("window", c.window());
        m.put("scrape_ratio", c.scrapeRatio());
        m.put("up_samples", c.upSamples());
        m.put("total_samples", c.totalSamples());
        m.put("last_scrape_at", c.lastScrapeAt() == null ? null : rfc3339(c.lastScrapeAt()));
        m.put("gate", c.gate());
        m.put("passed", c.passed());
        Map<String, Object> queries = new LinkedHashMap<>();
        queries.put("up", SloService.COVERAGE_UP_QUERY);
        queries.put("total", SloService.COVERAGE_TOTAL_QUERY);
        queries.put("last_scrape", SloService.COVERAGE_LAST_QUERY);
        m.put("queries", queries);
        return m;
    }

    private static Map<String, Object> slo(SloService.SloResult r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.id());
        m.put("title", r.title());
        m.put("target", r.target());
        if (r.thresholdSeconds() != null) {
            m.put("threshold_seconds", r.thresholdSeconds());
        }
        m.put("window", SloService.WINDOW);
        m.put("sli", r.sli());
        m.put("sli_unit", "ratio");
        m.put("formula", "availability".equals(r.id())
                ? "1 - failed / total" : "share of TTFT observations <= 3.0s");
        m.put("numerator", component(r.numeratorName(), r.numeratorValue(), r.numeratorQuery()));
        m.put("denominator", component(r.denominatorName(), r.denominatorValue(), r.denominatorQuery()));
        m.put("error_budget", errorBudget(r));
        m.put("burn", r.burn());
        Map<String, Object> samples = new LinkedHashMap<>();
        samples.put("total", r.samples());
        m.put("samples", samples);
        m.put("confidence", r.confidence());
        m.put("slo_met", r.sloMet());
        m.put("status", r.status());
        m.put("reason", r.reason());
        m.put("queries", r.queries());
        return m;
    }

    private static Map<String, Object> component(String name, Double value, String query) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("value", value);
        m.put("query", query);
        return m;
    }

    private static Map<String, Object> errorBudget(SloService.SloResult r) {
        double total = 1.0 - r.target();
        Double consumed = r.sli() == null ? null : 1.0 - r.sli();
        Double remaining = consumed == null ? null : total - consumed;
        Double remainingRatio = remaining == null || total <= 0 ? null : remaining / total;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("total", total);
        m.put("consumed", consumed);
        m.put("remaining", remaining);
        m.put("remaining_ratio", remainingRatio);
        return m;
    }

    private static Map<String, Object> diagnostics(Double http5xxRatio) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("http_5xx_ratio", http5xxRatio);
        m.put("query", SloService.HTTP_5XX_QUERY);
        return m;
    }

    private static Map<String, Object> links(String url) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("prometheus_alerts", url + "/alerts");
        m.put("runbook", RUNBOOK);
        return m;
    }

    private static Map<String, Object> emptySlo(String id, String title, double target,
                                                Double thresholdSeconds) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("title", title);
        m.put("target", target);
        if (thresholdSeconds != null) {
            m.put("threshold_seconds", thresholdSeconds);
        }
        m.put("window", SloService.WINDOW);
        m.put("sli", null);
        m.put("sli_unit", "ratio");
        m.put("formula", "availability".equals(id)
                ? "1 - failed / total" : "share of TTFT observations <= 3.0s");
        m.put("numerator", component("availability".equals(id) ? "failed_requests" : "ttft_within_3s",
                null, "availability".equals(id) ? SloService.AVAIL_NUMERATOR : SloService.LATENCY_NUMERATOR));
        m.put("denominator", component("availability".equals(id) ? "total_requests" : "ttft_count",
                null, "availability".equals(id) ? SloService.AVAIL_DENOMINATOR : SloService.LATENCY_DENOMINATOR));
        Map<String, Object> budget = new LinkedHashMap<>();
        budget.put("total", 1.0 - target);
        budget.put("consumed", null);
        budget.put("remaining", null);
        budget.put("remaining_ratio", null);
        m.put("error_budget", budget);
        Map<String, Object> burn = new LinkedHashMap<>();
        for (String w : SloService.WINDOWS) {
            burn.put(w, null);
        }
        m.put("burn", burn);
        Map<String, Object> samples = new LinkedHashMap<>();
        samples.put("total", null);
        m.put("samples", samples);
        m.put("confidence", "low");
        m.put("slo_met", null);
        m.put("status", "no_data");
        m.put("reason", "prometheus_unreachable");
        m.put("queries", SloService.ratioQueries("availability".equals(id) ? "availability" : "latency"));
        return m;
    }

    private static List<Map<String, Object>> emptyAlerts() {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (String name : SloService.ALERT_NAMES) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", name);
            row.put("state", "inactive");
            row.put("active_at", null);
            row.put("value", null);
            row.put("severity", "OpsPilotSloSlowBurn".equals(name) ? "warning" : "critical");
            rows.add(row);
        }
        return rows;
    }

    private static String rfc3339(java.time.Instant instant) {
        return DateTimeFormatter.ISO_INSTANT.format(instant);
    }
}
