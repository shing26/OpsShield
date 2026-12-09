package com.opspilot.slo;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * SLO 看板配置（ADR-0055）：默认值即承诺，全部可被环境变量覆盖。
 *
 * <p>{@code window=30d} 与 {@code threshold_seconds=3.0} 刻意**不做配置**：改它们等于改产品承诺
 * （OPS §11），必须另立契约。这里只暴露部署相关的地址、超时、门禁与目标线数值。
 *
 * <p>非法值在启动期拒绝（与 {@code opspilot.*} 其余段同范式）：门禁/目标落在 (0,1) 之外会让
 * 看板永远绿或永远红，而"永远绿"正是本期最要防的假象。
 */
@ConfigurationProperties(prefix = "opspilot.slo")
public record SloProperties(
        String prometheusUrl,
        Integer connectTimeoutMs,
        Integer readTimeoutMs,
        Integer totalTimeoutMs,
        Double coverageGate,
        Double availabilityTarget,
        Double latencyTarget,
        Integer minSamplesForConfidence) {

    public SloProperties {
        if (prometheusUrl == null || prometheusUrl.isBlank()) {
            prometheusUrl = "http://127.0.0.1:9090";
        }
        prometheusUrl = prometheusUrl.trim();
        if (connectTimeoutMs == null) connectTimeoutMs = 1000;
        if (readTimeoutMs == null) readTimeoutMs = 2500;
        if (totalTimeoutMs == null) totalTimeoutMs = 5000;
        if (coverageGate == null) coverageGate = 0.995;
        if (availabilityTarget == null) availabilityTarget = 0.995;
        if (latencyTarget == null) latencyTarget = 0.95;
        if (minSamplesForConfidence == null) minSamplesForConfidence = 1000;

        if (connectTimeoutMs < 1 || readTimeoutMs < 1 || totalTimeoutMs < 1) {
            throw new IllegalArgumentException("opspilot.slo.*-timeout-ms 必须为正数");
        }
        if (readTimeoutMs > totalTimeoutMs) {
            throw new IllegalArgumentException(
                    "opspilot.slo.read-timeout-ms 不得大于 total-timeout-ms（单条查询不能吃掉总预算）");
        }
        requireOpenUnit(coverageGate, "coverage-gate");
        requireOpenUnit(availabilityTarget, "availability-target");
        requireOpenUnit(latencyTarget, "latency-target");
        if (minSamplesForConfidence < 1) {
            throw new IllegalArgumentException("opspilot.slo.min-samples-for-confidence 必须 ≥ 1");
        }
    }

    private static void requireOpenUnit(double value, String name) {
        if (!Double.isFinite(value) || value <= 0.0 || value >= 1.0) {
            throw new IllegalArgumentException("opspilot.slo." + name + " 必须在 (0,1) 区间，实际=" + value);
        }
    }

    public java.time.Duration connectTimeout() {
        return java.time.Duration.ofMillis(connectTimeoutMs);
    }

    public java.time.Duration readTimeout() {
        return java.time.Duration.ofMillis(readTimeoutMs);
    }

    public java.time.Duration totalTimeout() {
        return java.time.Duration.ofMillis(totalTimeoutMs);
    }
}
