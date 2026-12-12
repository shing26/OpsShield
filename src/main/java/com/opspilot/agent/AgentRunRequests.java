package com.opspilot.agent;

import java.util.List;

/** Agent 运行端点请求体；刻意只有薄 DTO，所有校验在服务层。 */
public final class AgentRunRequests {

    private AgentRunRequests() {
    }

    public record Create(String traceId) {
    }

    public record Step(String phase, String tool, String outcome, String detail, Integer calls) {
    }

    /**
     * 终态请求。answer/refs/actions/trace 可选：不传即无结构化结论；
     * status=done 时服务端强制 answer 非空且 refs 非空，否则 400（B14-OS / ADR-0056）。
     */
    public record Finish(String status, String outcome, String answer, List<Ref> refs,
                         List<Action> actions, String trace) {

        /** 无结论终态（escalated/failed 或超时进程收口）的便捷构造。 */
        public Finish(String status, String outcome) {
            this(status, outcome, null, null, null, null);
        }
    }

    /** 结构化引用：每项至少含 breadcrumb/service，其余 provenance 字段原样保留。 */
    public record Ref(String breadcrumb, String service, String chunkId, String docId,
                      Integer docVersion, String docStatus, String docDigest, String staleness,
                      String reviewedAt) {
    }

    /** 只读行动契约：只展示不执行，逐字来自网关。 */
    public record Action(String step, String command) {
    }

    public record Handoff(String reason) {
    }
}
