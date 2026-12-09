package com.opspilot.slo;

import java.time.Instant;
import java.util.List;
import java.util.OptionalDouble;

/**
 * Prometheus 只读访问的接缝（ADR-0055）。
 *
 * <p>只暴露两个原语：一次 instant query 的首个标量，以及 {@code /api/v1/alerts} 的告警列表。
 * 计算（SLI / 预算 / 燃烧率 / 覆盖门禁）全部在 {@link SloService}，不在这里——接缝越窄，
 * 用 fake 客户端写单测时越能把"取数"与"判定"分开验证。
 *
 * <p>失败一律抛 {@link PrometheusException}，由 {@link SloService} 收敛成
 * {@code status=unavailable}（HTTP 200）；不重试、不返回上一次成功值。
 */
public interface PrometheusClient {

    /** 执行一次 instant query；空向量 → empty；非有限值原样放进 OptionalDouble 由调用方判定。 */
    OptionalDouble queryScalar(String promql, Instant at) throws PrometheusException;

    /** 读取 {@code /api/v1/alerts} 的原始告警（Prometheus 只返回 pending/firing）。 */
    List<AlertSnapshot> alerts() throws PrometheusException;

    /** 规范化后的数据源地址（无尾斜杠、不含 userinfo）；用于 {@code source.url} 与链接。 */
    String baseUrl();

    /** 一条 Prometheus 告警的只读快照；不在这里做业务映射。 */
    record AlertSnapshot(String name, String state, Instant activeAt, String value, String severity) {}

    /** 上游不可达或响应形状错误。{@code reason} 是稳定的 snake_case 码，直接进响应。 */
    final class PrometheusException extends Exception {
        private final String reason;

        public PrometheusException(String reason, String message) {
            super(message);
            this.reason = reason;
        }

        public PrometheusException(String reason, String message, Throwable cause) {
            super(message, cause);
            this.reason = reason;
        }

        public String reason() {
            return reason;
        }
    }
}
