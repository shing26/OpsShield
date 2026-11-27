package com.opspilot.incident;

import java.time.Instant;

/**
 * 事故复盘案例行（V14）。append-only，不设编辑/删除。
 *
 * <p>{@code reportMd} 是事故快照的确定性渲染结果，{@code reportSha256} 是它的字节摘要；
 * 列表与相似案例只返回 {@link Summary}，不把整份报告带进列表响应。
 */
public record IncidentCase(
        String caseId,
        String tenant,
        String incidentId,
        Instant sourceClosedAt,
        String title,
        String service,
        String errorCode,
        String env,
        String symptom,
        String rootCause,
        String resolution,
        String reportMd,
        String reportSha256,
        String tagsJson,
        String createdBy,
        Instant createdAt) {

    public Summary summary() {
        return new Summary(caseId, incidentId, sourceClosedAt, title, service, errorCode, env,
                rootCause, resolution, reportSha256, tagsJson, createdBy, createdAt);
    }

    /** 案例库列表/相似案例的摘要视图：不含 report_md。 */
    public record Summary(
            String caseId,
            String incidentId,
            Instant sourceClosedAt,
            String title,
            String service,
            String errorCode,
            String env,
            String rootCause,
            String resolution,
            String reportSha256,
            String tagsJson,
            String createdBy,
            Instant createdAt) {
    }
}
