package com.opspilot.slo;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.Set;

/**
 * SLO 汇总的计算层（ADR-0055）。
 *
 * <p>一次 {@link #summary()} 只取一个 {@code evaluated_at}，并把它作为 {@code time} 参数传给
 * 每一条 PromQL——同一屏上的数字必须同一求值时刻。所有缺失一律 {@code null}：不填 0、不夹值、
 * 不把上一次成功读数当当前值。
 *
 * <p>可用性口径：{@code 1 - failed / total}（30d，与 {@code offline/slo_report.py} 同族）。
 * 延迟口径：「≥95% 的 TTFT ≤ 3.0s」，数据源是独立直方图 {@code aiops.ttft.slo.seconds} 的
 * 精确 {@code le="3.0"} 桶。覆盖门禁用 7d 的 {@code up} 比率，与 SLO 的 30d 窗口不同源。
 */
public class SloService {

    static final String JOB = "opspilot";
    static final List<String> WINDOWS = List.of("5m", "1h", "6h", "30d");
    static final String WINDOW = "30d";
    static final String COVERAGE_WINDOW = "7d";
    static final double TTFT_THRESHOLD_SECONDS = 3.0;

    static final String AVAIL_NUMERATOR =
            "sum(increase(aiops_requests_failed_total[30d]))";
    static final String AVAIL_DENOMINATOR =
            "sum(increase(aiops_requests_total[30d]))";
    static final String LATENCY_NUMERATOR =
            "sum(increase(aiops_ttft_slo_seconds_bucket{le=\"3.0\"}[30d]))";
    static final String LATENCY_DENOMINATOR =
            "sum(increase(aiops_ttft_slo_seconds_count[30d]))";
    static final String COVERAGE_UP_QUERY =
            "sum(sum_over_time(up{job=\"" + JOB + "\"}[" + COVERAGE_WINDOW + "]))";
    static final String COVERAGE_TOTAL_QUERY =
            "sum(count_over_time(up{job=\"" + JOB + "\"}[" + COVERAGE_WINDOW + "]))";
    static final String COVERAGE_LAST_QUERY =
            "max(timestamp(up{job=\"" + JOB + "\"}))";
    static final String HTTP_5XX_QUERY =
            "sum(increase(http_server_requests_seconds_count{job=\"" + JOB
                    + "\",status=~\"5..\",uri!~\"/actuator.*\"}[30d]))"
                    + " / sum(increase(http_server_requests_seconds_count{job=\"" + JOB
                    + "\",uri!~\"/actuator.*\"}[30d]))";

    static final List<String> ALERT_NAMES =
            List.of("OpsPilotSloFastBurn", "OpsPilotSloSlowBurn", "OpsPilotDown");
    private static final Map<String, String> ALERT_SEVERITY = Map.of(
            "OpsPilotSloFastBurn", "critical",
            "OpsPilotSloSlowBurn", "warning",
            "OpsPilotDown", "critical");

    private final PrometheusClient client;
    private final SloProperties props;
    /** 测试注入时间机器；生产恒 systemUTC。 */
    Clock clock = Clock.systemUTC();

    public SloService(PrometheusClient client, SloProperties props) {
        this.client = client;
        this.props = props;
    }

    public Map<String, Object> summary() {
        Instant evaluatedAt = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        long startNanos = System.nanoTime();
        Stats stats = new Stats(evaluatedAt, startNanos + props.totalTimeout().toNanos());
        try {
            Snapshot snap = compute(evaluatedAt, stats, startNanos);
            return SloView.render(snap, props);
        } catch (PrometheusClient.PrometheusException e) {
            long ms = (System.nanoTime() - startNanos) / 1_000_000L;
            return SloView.unavailable(evaluatedAt, client.baseUrl(), stats.count, ms,
                    e.reason(), props);
        }
    }

    private Snapshot compute(Instant at, Stats stats, long startNanos)
            throws PrometheusClient.PrometheusException {
        Instant windowStart = at.minus(Duration.ofDays(30));

        OptionalDouble availNum = stats.query(AVAIL_NUMERATOR);
        OptionalDouble availDen = stats.query(AVAIL_DENOMINATOR);
        OptionalDouble latNum = stats.query(LATENCY_NUMERATOR);
        OptionalDouble latDen = stats.query(LATENCY_DENOMINATOR);

        Double availSli = ratio1Minus(availNum, availDen);
        String availStatus = "ok";
        String availReason = null;
        if (denominatorMissing(availDen)) {
            availStatus = "no_data";
            availReason = reasonForDenominator(availDen);
        } else if (!finite(availDen.getAsDouble())) {
            availStatus = "no_data";
            availReason = "non_finite";
        } else if (!availNum.isPresent() || !finite(availNum.getAsDouble())) {
            availStatus = "no_data";
            availReason = availNum.isPresent() ? "non_finite" : "no_samples";
        } else {
            double failed = availNum.getAsDouble();
            double total = availDen.getAsDouble();
            if (failed > total + 1e-9) {
                availStatus = "no_data";
                availReason = "ratio_out_of_range";
            } else if (availSli == null || availSli < -1e-9 || availSli > 1.0 + 1e-9) {
                availStatus = "no_data";
                availReason = "ratio_out_of_range";
            }
        }
        if (!"ok".equals(availStatus)) {
            availSli = null;
        }

        Double latSli = null;
        String latStatus = "ok";
        String latReason = null;
        if (denominatorMissing(latDen)) {
            latStatus = "no_data";
            latReason = reasonForDenominator(latDen);
        } else if (!finite(latDen.getAsDouble())) {
            latStatus = "no_data";
            latReason = "non_finite";
        } else if (!latNum.isPresent()) {
            // 分母 > 0 而 le="3.0" 桶缺失：口径不可用。绝不回退到旧直方图的 2.863s 桶。
            latStatus = "unsupported";
            latReason = "latency_bucket_missing";
        } else if (!finite(latNum.getAsDouble())) {
            latStatus = "no_data";
            latReason = "non_finite";
        } else {
            double good = latNum.getAsDouble();
            double count = latDen.getAsDouble();
            double v = good / count;
            if (v < -1e-9 || v > 1.0 + 1e-9) {
                latStatus = "no_data";
                latReason = "ratio_out_of_range";
            } else {
                latSli = v;
            }
        }

        Map<String, Double> availBurn = burnWindows(stats, "availability", availSli);
        Map<String, Double> latBurn = burnWindows(stats, "latency", latSli);

        Coverage coverage = coverage(stats);

        OptionalDouble diag = stats.query(HTTP_5XX_QUERY);
        Double http5xx = diag.isPresent() && finite(diag.getAsDouble()) ? diag.getAsDouble() : null;

        Alerts alerts = alerts();

        String top = topStatus(coverage, availStatus, latStatus);
        boolean coverageFailed = coverage.passed() != null && !coverage.passed();
        Boolean availMet = "ok".equals(availStatus) && availSli != null
                ? availSli >= props.availabilityTarget() : null;
        Boolean latMet = "ok".equals(latStatus) && latSli != null
                ? latSli >= props.latencyTarget() : null;
        if (coverageFailed) {
            // 覆盖不通过是唯一会让两条同时不可判定的情形：数字可展示，但结论不下。
            availStatus = "partial";
            latStatus = "partial";
            availMet = null;
            latMet = null;
        } else if ("no_data".equals(top) || "unavailable".equals(top)) {
            availMet = null;
            latMet = null;
        }

        LinkedHashSet<String> reasons = new LinkedHashSet<>();
        if (availReason != null) reasons.add(availReason);
        if (latReason != null) reasons.add(latReason);
        if (coverage.scrapeRatio() == null) {
            reasons.add("coverage_unknown");
        } else if (!coverage.passed()) {
            reasons.add("coverage_below_gate");
        }
        if ("unavailable".equals(alerts.status())) {
            reasons.add("alerts_unavailable");
        }

        SloResult availability = new SloResult("availability", "可用性",
                props.availabilityTarget(), null, availSli,
                "failed_requests", valueOrNull(availNum), AVAIL_NUMERATOR,
                "total_requests", valueOrNull(availDen), AVAIL_DENOMINATOR,
                availBurn, sampleOrNull(availDen), confidence(sampleOrNull(availDen)),
                availMet, availStatus, availReason, ratioQueries("availability"));
        SloResult latency = new SloResult("latency_ttft", "首 token 延迟",
                props.latencyTarget(), TTFT_THRESHOLD_SECONDS, latSli,
                "ttft_within_3s", valueOrNull(latNum), LATENCY_NUMERATOR,
                "ttft_count", valueOrNull(latDen), LATENCY_DENOMINATOR,
                latBurn, sampleOrNull(latDen), confidence(sampleOrNull(latDen)),
                latMet, latStatus, latReason, ratioQueries("latency"));

        long latencyMs = (System.nanoTime() - startNanos) / 1_000_000L;
        return new Snapshot(at, windowStart, at, top, new ArrayList<>(reasons), coverage,
                availability, latency, http5xx, alerts.status(), alerts.rows(),
                client.baseUrl(), stats.count, latencyMs);
    }

    private String topStatus(Coverage coverage, String availStatus, String latStatus) {
        if (coverage.scrapeRatio() == null) {
            return "no_data";
        }
        if ("no_data".equals(availStatus) && "no_data".equals(latStatus)) {
            return "no_data";
        }
        if (coverage.scrapeRatio() < props.coverageGate()
                || !"ok".equals(availStatus) || !"ok".equals(latStatus)) {
            return "partial";
        }
        return "ok";
    }

    private Map<String, Double> burnWindows(Stats stats, String kind, Double sli30d)
            throws PrometheusClient.PrometheusException {
        Map<String, Double> out = new LinkedHashMap<>();
        for (String w : WINDOWS) {
            Double sli;
            if (WINDOW.equals(w)) {
                sli = sli30d;
            } else {
                OptionalDouble r = stats.query(ratioQuery(kind, w));
                sli = r.isPresent() && finite(r.getAsDouble()) ? r.getAsDouble() : null;
            }
            if (sli == null || sli < -1e-9 || sli > 1.0 + 1e-9) {
                out.put(w, null);
                continue;
            }
            double budget = 1.0 - ("availability".equals(kind)
                    ? props.availabilityTarget() : props.latencyTarget());
            double burn = (1.0 - sli) / budget;
            out.put(w, Double.isFinite(burn) ? burn : null);
        }
        return out;
    }

    private Coverage coverage(Stats stats) throws PrometheusClient.PrometheusException {
        OptionalDouble up = stats.query(COVERAGE_UP_QUERY);
        OptionalDouble total = stats.query(COVERAGE_TOTAL_QUERY);
        OptionalDouble last = stats.query(COVERAGE_LAST_QUERY);

        Double ratio = null;
        if (up.isPresent() && total.isPresent() && finite(up.getAsDouble())
                && finite(total.getAsDouble()) && total.getAsDouble() > 0) {
            double r = up.getAsDouble() / total.getAsDouble();
            if (r >= -1e-9 && r <= 1.0 + 1e-9) {
                ratio = Math.max(0.0, Math.min(1.0, r));
            }
        }
        Long upSamples = up.isPresent() && finite(up.getAsDouble())
                ? Math.round(up.getAsDouble()) : null;
        Long totalSamples = total.isPresent() && finite(total.getAsDouble())
                ? Math.round(total.getAsDouble()) : null;
        Instant lastScrapeAt = null;
        if (last.isPresent() && finite(last.getAsDouble()) && last.getAsDouble() > 0) {
            lastScrapeAt = Instant.ofEpochMilli(Math.round(last.getAsDouble() * 1000.0));
        }
        Boolean passed = ratio == null ? null : ratio >= props.coverageGate();
        return new Coverage(COVERAGE_WINDOW, ratio, upSamples, totalSamples, lastScrapeAt,
                props.coverageGate(), passed);
    }

    private Alerts alerts() {
        Map<String, PrometheusClient.AlertSnapshot> byName = new LinkedHashMap<>();
        String status = "ok";
        try {
            for (PrometheusClient.AlertSnapshot a : client.alerts()) {
                if (a.name() != null && ALERT_NAMES.contains(a.name())) {
                    byName.put(a.name(), a);
                }
            }
        } catch (PrometheusClient.PrometheusException e) {
            // 告警面失败只降级告警条，不拖垮 SLO 主体（ADR-0055 决策 7）。
            status = "unavailable";
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        for (String name : ALERT_NAMES) {
            PrometheusClient.AlertSnapshot a = byName.get(name);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", name);
            row.put("state", a == null || a.state() == null || a.state().isBlank()
                    ? "inactive" : a.state());
            row.put("active_at", a == null || a.activeAt() == null ? null : a.activeAt().toString());
            row.put("value", a == null ? null : a.value());
            row.put("severity", a != null && a.severity() != null && !a.severity().isBlank()
                    ? a.severity() : ALERT_SEVERITY.get(name));
            rows.add(row);
        }
        return new Alerts(status, rows);
    }

    private Double sampleOrNull(OptionalDouble den) {
        return den.isPresent() && finite(den.getAsDouble()) ? den.getAsDouble() : null;
    }

    /** 缺失/非有限一律 null：JSON 里绝不出现 NaN / Infinity。 */
    private static Double valueOrNull(OptionalDouble v) {
        return v.isPresent() && finite(v.getAsDouble()) ? v.getAsDouble() : null;
    }

    private String confidence(Double samples) {
        return samples != null && samples >= props.minSamplesForConfidence() ? "ok" : "low";
    }

    static Map<String, String> ratioQueries(String kind) {
        Map<String, String> out = new LinkedHashMap<>();
        for (String w : WINDOWS) {
            out.put(w, ratioQuery(kind, w));
        }
        return out;
    }

    static String ratioQuery(String kind, String window) {
        return "availability".equals(kind) ? availabilityRatio(window) : latencyRatio(window);
    }

    static String availabilityRatio(String window) {
        return "1 - sum(increase(aiops_requests_failed_total[" + window + "]))"
                + " / sum(increase(aiops_requests_total[" + window + "]))";
    }

    static String latencyRatio(String window) {
        return "sum(increase(aiops_ttft_slo_seconds_bucket{le=\"3.0\"}[" + window + "]))"
                + " / sum(increase(aiops_ttft_slo_seconds_count[" + window + "]))";
    }

    private static Double ratio1Minus(OptionalDouble numerator, OptionalDouble denominator) {
        if (denominator.isEmpty() || !finite(denominator.getAsDouble())
                || denominator.getAsDouble() <= 0
                || numerator.isEmpty() || !finite(numerator.getAsDouble())) {
            return null;
        }
        return 1.0 - numerator.getAsDouble() / denominator.getAsDouble();
    }

    private static boolean denominatorMissing(OptionalDouble den) {
        return den.isEmpty() || den.getAsDouble() <= 0;
    }

    private static String reasonForDenominator(OptionalDouble den) {
        return den.isEmpty() ? "no_samples" : "zero_denominator";
    }

    private static boolean finite(double v) {
        return Double.isFinite(v);
    }

    /** 一次请求的查询计数与总预算（total-timeout-ms 是整屏预算，不是单条超时）。 */
    private final class Stats {
        private final Instant at;
        private final long deadlineNanos;
        private int count;

        Stats(Instant at, long deadlineNanos) {
            this.at = at;
            this.deadlineNanos = deadlineNanos;
        }

        OptionalDouble query(String promql) throws PrometheusClient.PrometheusException {
            if (System.nanoTime() > deadlineNanos) {
                throw new PrometheusClient.PrometheusException(
                        "prometheus_timeout", "SLO 端点总预算超时");
            }
            count++;
            return client.queryScalar(promql, at);
        }
    }

    // ---- 计算结果（渲染在 SloView；record 只承载事实，不做格式化） --------------------

    record Snapshot(Instant evaluatedAt, Instant windowStart, Instant windowEnd,
                    String status, List<String> reasons, Coverage coverage,
                    SloResult availability, SloResult latency,
                    Double http5xxRatio, String alertsStatus, List<Map<String, Object>> alerts,
                    String sourceUrl, int queryCount, long queryLatencyMs) {}

    record Coverage(String window, Double scrapeRatio, Long upSamples, Long totalSamples,
                    Instant lastScrapeAt, double gate, Boolean passed) {}

    record SloResult(String id, String title, double target, Double thresholdSeconds,
                     Double sli, String numeratorName, Double numeratorValue, String numeratorQuery,
                     String denominatorName, Double denominatorValue, String denominatorQuery,
                     Map<String, Double> burn, Double samples, String confidence, Boolean sloMet,
                     String status, String reason, Map<String, String> queries) {}

    private record Alerts(String status, List<Map<String, Object>> rows) {}
}
