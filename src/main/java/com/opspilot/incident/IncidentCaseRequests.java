package com.opspilot.incident;

import java.util.List;

/** 案例归档请求体。正文永远由服务端重新渲染，客户端提交的任何正文都不采信。 */
public final class IncidentCaseRequests {

    private IncidentCaseRequests() {
    }

    public record Archive(String title, List<String> tags, Boolean confirm) {
    }
}
