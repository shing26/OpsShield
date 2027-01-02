package com.opspilot.alert;

import java.time.Instant;

/**
 * 一条告警台账行（ADR-0035）。
 *
 * <p>身份是 {@code (tenant, alertId)}：{@code alertId} 由桥按
 * {@code alertname|job|error_code|status} 派生、**不含租户**，故同一 alertId 在两个租户
 * 是两行，不是同一行（契约 R1）。
 *
 * @param incidentId 已建立的事故单 ID；null 表示尚未建单
 */
public record AlertIntake(
        String tenant,
        String alertId,
        String traceId,
        String service,
        String env,
        String errorCode,
        String summary,
        String alertStatus,
        Instant firstSeen,
        Instant lastSeen,
        int seenCount,
        String incidentId,
        String diagnosisStatus) {

    /** 告警是否已有可信诊断结论的闭集（ADR-0058）。缺省必须是不假装已诊断。 */
    public static final String DIAGNOSIS_UNDIAGNOSED = "undiagnosed";
    public static final String DIAGNOSIS_DIAGNOSED = "diagnosed";

    public AlertIntake {
        if (!DIAGNOSIS_DIAGNOSED.equals(diagnosisStatus)) {
            diagnosisStatus = DIAGNOSIS_UNDIAGNOSED;
        }
    }

    /** 旧 12 参兼容构造：V17 之前的调用点/测试夹具一律从「未诊断」起步。 */
    public AlertIntake(String tenant, String alertId, String traceId, String service, String env,
                       String errorCode, String summary, String alertStatus, Instant firstSeen,
                       Instant lastSeen, int seenCount, String incidentId) {
        this(tenant, alertId, traceId, service, env, errorCode, summary, alertStatus,
                firstSeen, lastSeen, seenCount, incidentId, DIAGNOSIS_UNDIAGNOSED);
    }
}
