package com.opspilot.agent;

/** Agent 运行端点请求体；刻意只有薄 DTO，所有校验在服务层。 */
public final class AgentRunRequests {

    private AgentRunRequests() {
    }

    public record Create(String traceId) {
    }

    public record Step(String phase, String tool, String outcome, String detail, Integer calls) {
    }

    public record Finish(String status, String outcome) {
    }

    public record Handoff(String reason) {
    }
}
