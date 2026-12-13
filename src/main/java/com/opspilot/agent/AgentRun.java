package com.opspilot.agent;

import java.time.Instant;

/**
 * 一次有界排障运行（V15）。状态机只向前：running → done | escalated | failed。
 *
 * <p>记录的是「用了什么工具、花了几次预算、为什么停在这里」，不是网关会话：
 * 网关仍是无状态单轮检索，编排器在网关外。
 */
public record AgentRun(
        String runId,
        String tenant,
        String incidentId,
        String status,
        int budget,
        int used,
        String outcome,
        String caseId,
        String stepsJson,
        String resultJson,
        String traceId,
        String runningKey,
        String createdBy,
        Instant createdAt,
        Instant finishedAt) {

    public static final String STATUS_RUNNING = "running";
    public static final String STATUS_DONE = "done";
    public static final String STATUS_ESCALATED = "escalated";
    public static final String STATUS_FAILED = "failed";

    public static final String OUTCOME_DIAGNOSED = "diagnosed";
    public static final String OUTCOME_REFUSED = "refused";
    public static final String OUTCOME_CLARIFY = "clarify";
    public static final String OUTCOME_ERROR = "error";
    public static final String OUTCOME_ESCALATED = "escalated";

    public boolean running() {
        return STATUS_RUNNING.equals(status);
    }

    public boolean terminal() {
        return !running();
    }

    public AgentRun withSteps(String nextStepsJson) {
        return new AgentRun(runId, tenant, incidentId, status, budget, used, outcome, caseId,
                nextStepsJson, resultJson, traceId, runningKey, createdBy, createdAt, finishedAt);
    }

    public AgentRun withProgress(int nextUsed, String nextStepsJson) {
        return new AgentRun(runId, tenant, incidentId, status, budget, nextUsed, outcome, caseId,
                nextStepsJson, resultJson, traceId, runningKey, createdBy, createdAt, finishedAt);
    }

    /** V16：结果落账只在 finish 时写入一次；旧构造保持 resultJson=null。 */
    public AgentRun withResult(String nextResultJson) {
        return new AgentRun(runId, tenant, incidentId, status, budget, used, outcome, caseId,
                stepsJson, nextResultJson, traceId, runningKey, createdBy, createdAt, finishedAt);
    }
}
