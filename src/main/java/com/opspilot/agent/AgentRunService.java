package com.opspilot.agent;

import com.opspilot.auth.UserContext;
import com.opspilot.incident.Incident;
import com.opspilot.incident.IncidentStore;
import com.opspilot.metrics.AuditService;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 有界排障运行账本（A3 契约 plans/agent-bounded-productization-a3.md）。
 *
 * <p>本类只做运行记录与预算判定，不执行状态机、不调用网关、不写案例：
 * 决策表在网关外的 Python 编排器里；唯一写案例入口仍是人工确认的归档端点。
 *
 * <p>预算固定 2。第 3 次调用尝试不增加 used，只把运行置 escalated 并留下
 * {@code budget_exhausted} 步骤——这是 AC-A3-1 的硬边界。
 */
@Service
public class AgentRunService {

    private static final Logger log = LoggerFactory.getLogger(AgentRunService.class);

    static final int BUDGET = 2;
    static final int MAX_STEPS_BYTES = 64 * 1024;
    private static final int MAX_DETAIL = 500;
    private static final int DEFAULT_LIST_LIMIT = 20;
    private static final int MAX_LIST_LIMIT = 50;

    private static final Set<String> PHASES =
            Set.of("triage", "followup", "report", "handoff", "timeout", "finish");
    private static final Set<String> TOOLS =
            Set.of("ask_ops", "search_ops_docs", "preview_report", "none");
    private static final Set<String> OUTCOMES =
            Set.of("answered", "refused", "clarify", "error", "budget_exhausted",
                    "escalated", "done");
    private static final Set<String> FINAL_STATUSES =
            Set.of(AgentRun.STATUS_DONE, AgentRun.STATUS_ESCALATED, AgentRun.STATUS_FAILED);
    private static final Set<String> FINAL_OUTCOMES =
            Set.of(AgentRun.OUTCOME_DIAGNOSED, AgentRun.OUTCOME_REFUSED,
                    AgentRun.OUTCOME_CLARIFY, AgentRun.OUTCOME_ERROR, AgentRun.OUTCOME_ESCALATED);
    private static final Pattern TRACE = Pattern.compile("^[A-Za-z0-9_-]{8,64}$");

    private final AgentRunStore runs;
    private final IncidentStore incidents;
    private final AuditService audit;
    private final AgentRunLauncher launcher;
    private final ObjectMapper json;
    private final long staleAfterMinutes;
    private final long retentionDays;
    private final TransactionTemplate transaction;

    public AgentRunService(AgentRunStore runs, IncidentStore incidents, AuditService audit,
                           AgentRunLauncher launcher, ObjectMapper json,
                           @Value("${opspilot.agent.stale-after-minutes:10}") long staleAfterMinutes,
                           @Value("${opspilot.agent.retention-days:90}") long retentionDays,
                           PlatformTransactionManager transactionManager) {
        this.runs = runs;
        this.incidents = incidents;
        this.audit = audit;
        this.launcher = launcher;
        this.json = json;
        this.staleAfterMinutes = staleAfterMinutes;
        this.retentionDays = retentionDays;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    public record RunSummary(String runId, String incidentId, String status, int budget, int used,
                             String outcome, String caseId, String traceId, String createdBy,
                             Instant createdAt, Instant finishedAt) {
    }

    public record RunView(String runId, String incidentId, String status, int budget, int used,
                          String outcome, String caseId, String traceId, String createdBy,
                          Instant createdAt, Instant finishedAt, List<JsonNode> steps) {
    }

    public RunView create(UserContext user, String incidentId, AgentRunRequests.Create req,
                          String headerTrace) {
        requireReader(user);
        Incident inc = loadIncident(user, incidentId);
        requireManager(user, inc, "agent");
        String traceId = trace(req == null ? null : req.traceId(), headerTrace);
        Instant now = Instant.now();
        AgentRun run = new AgentRun(
                "run_" + UUID.randomUUID(),
                user.tenantId(),
                inc.id(),
                AgentRun.STATUS_RUNNING,
                BUDGET,
                0,
                "",
                null,
                "[]",
                traceId,
                runningKey(user.tenantId(), inc.id()),
                user.sub(),
                now,
                null);
        try {
            runs.insert(run);
        } catch (DuplicateKeyException race) {
            audit.logIncident(user, inc.id(), "agent", "invalid", "已有 running 运行");
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "该事故已有进行中的有界排障运行");
        }
        audit.logIncident(user, inc.id(), "agent", "ok",
                "runId=" + run.runId() + " traceId=" + run.traceId() + " start");
        startOrFail(run, user);
        return view(loadRun(user, run.runId()));
    }

    public List<RunSummary> list(UserContext user, String incidentId, String limit) {
        requireReader(user);
        loadIncident(user, incidentId);
        return runs.list(user.tenantId(), incidentId, parseLimit(limit)).stream()
                .map(this::summary).toList();
    }

    public RunView get(UserContext user, String runId) {
        requireReader(user);
        return view(loadRun(user, runId));
    }

    @Transactional
    public RunView appendStep(UserContext user, String runId, AgentRunRequests.Step req) {
        AgentRun run = lockManagedRun(user, runId);
        if (!run.running()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "运行已结束，不能再追加步骤");
        }
        String phase = required(req == null ? null : req.phase(), "phase");
        if (!PHASES.contains(phase)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "未知 phase");
        }
        String tool = optional(req == null ? null : req.tool());
        if (tool.isEmpty()) tool = "none";
        if (!TOOLS.contains(tool)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "未知 tool");
        }
        String outcome = required(req == null ? null : req.outcome(), "outcome");
        if (!OUTCOMES.contains(outcome)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "未知 outcome");
        }
        int calls = req == null || req.calls() == null ? 0 : req.calls();
        if (calls < 0 || calls > 1) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "calls 只能是 0 或 1");
        }
        String detail = detail(req == null ? null : req.detail());

        ArrayNode steps = parseSteps(run.stepsJson());
        Instant now = Instant.now();
        if (run.used() + calls > run.budget()) {
            steps.add(step(now, "finish", "none", "budget_exhausted", 0,
                    "预算耗尽：拒绝第 " + (run.used() + 1) + " 次网关调用，升级人工"));
            String next = writeSteps(steps);
            int updated = runs.finish(run.tenant(), run.runId(), AgentRun.STATUS_ESCALATED,
                    AgentRun.OUTCOME_ESCALATED, next, now);
            if (updated == 0) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "运行已被并发终结");
            }
            audit.logIncident(user, run.incidentId(), "agent", "escalated",
                    "runId=" + run.runId() + " traceId=" + run.traceId() + " budget_exhausted");
            return view(loadRun(user, run.runId()));
        }

        steps.add(step(now, phase, tool, outcome, calls, detail));
        String next = writeSteps(steps);
        int updated = runs.updateProgress(run.tenant(), run.runId(), run.used() + calls, next);
        if (updated == 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "运行已被并发终结");
        }
        return view(loadRun(user, run.runId()));
    }

    @Transactional
    public RunView finish(UserContext user, String runId, AgentRunRequests.Finish req) {
        AgentRun run = lockManagedRun(user, runId);
        if (!run.running()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "运行已结束，不能重复完成");
        }
        String status = required(req == null ? null : req.status(), "status");
        if (!FINAL_STATUSES.contains(status)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "status 只能是 done/escalated/failed");
        }
        String outcome = required(req == null ? null : req.outcome(), "outcome");
        if (!FINAL_OUTCOMES.contains(outcome)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "未知 outcome");
        }
        ArrayNode steps = parseSteps(run.stepsJson());
        Instant now = Instant.now();
        steps.add(step(now, "finish", "none", terminalStepOutcome(status), 0,
                "运行完成：" + status));
        String next = writeSteps(steps);
        int updated = runs.finish(run.tenant(), run.runId(), status, outcome, next, now);
        if (updated == 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "运行已被并发终结");
        }
        audit.logIncident(user, run.incidentId(), "agent", status,
                "runId=" + run.runId() + " traceId=" + run.traceId() + " outcome=" + outcome);
        return view(loadRun(user, run.runId()));
    }

    @Transactional
    public RunView handoff(UserContext user, String runId, AgentRunRequests.Handoff req) {
        AgentRun run = lockManagedRun(user, runId);
        if (run.running()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "运行尚未结束，不能接管");
        }
        if (!AgentRun.STATUS_ESCALATED.equals(run.status())
                && !AgentRun.STATUS_FAILED.equals(run.status())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "只有 escalated/failed 运行需要人工接管");
        }
        ArrayNode steps = parseSteps(run.stepsJson());
        for (JsonNode s : steps) {
            if ("handoff".equals(s.path("phase").asText())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "该运行已被接管");
            }
        }
        String reason = detail(req == null ? null : req.reason());
        steps.add(step(Instant.now(), "handoff", "none", "escalated", 0,
                reason.isEmpty() ? "人工接管" : reason));
        String next = writeSteps(steps);
        int updated = runs.updateSteps(run.tenant(), run.runId(), next);
        if (updated == 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "运行状态已变化，接管失败");
        }
        audit.logIncident(user, run.incidentId(), "agent", "handoff",
                "runId=" + run.runId() + " traceId=" + run.traceId());
        return view(loadRun(user, run.runId()));
    }

    /** 测试直接调用；生产由 {@link #scheduledMaintenance()} 触发。 */
    int recoverStale(Instant now) {
        Instant cutoff = now.minus(Duration.ofMinutes(staleAfterMinutes));
        int recovered = 0;
        for (AgentRun candidate : runs.listRunningBefore(cutoff, 100)) {
            Boolean done = transaction.execute(status -> recoverOne(candidate, now));
            if (Boolean.TRUE.equals(done)) {
                recovered++;
            }
        }
        return recovered;
    }

    /**
     * 单个超时运行的收口事务：锁行后重读，追加 timeout 步骤；若追加会突破 64KB，
     * 保留原 {@code steps_json} 不动，只用运行列 {@code failed/error} 与
     * {@code finished_at} 表达超时——append-only 优先于再补一条说明。
     */
    private boolean recoverOne(AgentRun candidate, Instant now) {
        AgentRun run = runs.lock(candidate.tenant(), candidate.runId()).orElse(null);
        if (run == null || !run.running()) {
            return false;
        }
        String next = run.stepsJson();
        ArrayNode steps = parseSteps(run.stepsJson());
        String detail = "running 超过 " + staleAfterMinutes + " 分钟未完成，自动落 failed";
        steps.add(step(now, "timeout", "none", "error", 0, detail));
        try {
            next = writeSteps(steps);
        } catch (ResponseStatusException tooLarge) {
            // 原步骤已接近 64KB：不追加、不替换、不丢失。
        }
        if (runs.finish(run.tenant(), run.runId(), AgentRun.STATUS_FAILED,
                AgentRun.OUTCOME_ERROR, next, now) == 0) {
            return false;
        }
        UserContext system = new UserContext("system", "system", 3, run.tenant());
        audit.logIncident(system, run.incidentId(), "agent", "failed",
                "runId=" + run.runId() + " traceId=" + run.traceId() + " stale");
        return true;
    }

    /** 测试直接调用；只删终态行，running 由超时扫描先收口。 */
    int cleanup(Instant now) {
        return runs.purgeTerminalBefore(now.minus(Duration.ofDays(retentionDays)));
    }

    /** 编排器进程异常退出时的收口；已经终态的运行不受影响。 */
    void failRun(String tenant, String runId, String detail) {
        try {
            transaction.executeWithoutResult(status -> {
                AgentRun run = runs.lock(tenant, runId).orElse(null);
                if (run == null || !run.running()) return;
                Instant now = Instant.now();
                String next = run.stepsJson();
                ArrayNode steps = parseSteps(run.stepsJson());
                String text = detail == null ? "" : detail;
                if (text.length() > MAX_DETAIL) text = text.substring(0, MAX_DETAIL);
                steps.add(step(now, "finish", "none", "error", 0, text));
                try {
                    next = writeSteps(steps);
                } catch (ResponseStatusException tooLarge) {
                    // 步骤已满：保留历史，只用运行列表达进程失败。
                }
                if (runs.finish(run.tenant(), run.runId(), AgentRun.STATUS_FAILED,
                        AgentRun.OUTCOME_ERROR, next, now) > 0) {
                    UserContext system = new UserContext("system", "system", 3, run.tenant());
                    audit.logIncident(system, run.incidentId(), "agent", "failed",
                            "runId=" + run.runId() + " traceId=" + run.traceId() + " launcher");
                }
            });
        } catch (RuntimeException e) {
            log.warn("agent run {} failure mark failed: {}", runId, e.toString());
        }
    }

    @Scheduled(fixedDelayString = "${opspilot.agent.scan-interval-ms:60000}",
            initialDelayString = "${opspilot.agent.scan-initial-delay-ms:60000}")
    public void scheduledMaintenance() {
        try {
            int recovered = recoverStale(Instant.now());
            int purged = cleanup(Instant.now());
            if (recovered > 0 || purged > 0) {
                log.info("agent run maintenance: {} stale run(s), {} retained row(s) purged",
                        recovered, purged);
            }
        } catch (RuntimeException e) {
            log.warn("agent run maintenance failed: {}", e.toString());
        }
    }

    // ---- 内部 ----

    private void startOrFail(AgentRun run, UserContext user) {
        try {
            boolean started = launcher.launch(run, user,
                    detail -> failRun(run.tenant(), run.runId(), detail));
            if (!started) {
                log.info("agent run {} left running: orchestrator disabled, external caller required",
                        run.runId());
            }
        } catch (IOException | RuntimeException e) {
            log.warn("agent run {} launcher failed: {}", run.runId(), e.toString());
            failRun(run.tenant(), run.runId(), "编排器启动失败，运行落 failed");
        }
    }

    private Incident loadIncident(UserContext user, String incidentId) {
        return incidents.find(user.tenantId(), incidentId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "事故单不存在"));
    }

    private AgentRun loadRun(UserContext user, String runId) {
        return runs.find(user.tenantId(), runId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "运行不存在"));
    }

    private AgentRun loadManagedRun(UserContext user, String runId) {
        requireReader(user);
        AgentRun run = loadRun(user, runId);
        Incident inc = loadIncident(user, run.incidentId());
        boolean manages = user.sub().equals(run.createdBy()) || manages(user, inc);
        if (!manages) {
            audit.logIncident(user, run.incidentId(), "agent", "forbidden",
                    "runId=" + run.runId() + " 需触发人 / created_by / owner / platform");
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "只有触发人、创建人、负责人或平台管理员可以推进该运行");
        }
        return run;
    }

    /** 权限判定之后锁行重读；后续预算与步骤判定都基于锁内最新值。 */
    private AgentRun lockManagedRun(UserContext user, String runId) {
        AgentRun candidate = loadManagedRun(user, runId);
        return runs.lock(candidate.tenant(), runId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "运行不存在"));
    }

    /** 运行列允许 diagnosed，但步骤 outcome 只允许契约 §5.1 的枚举。 */
    private static String terminalStepOutcome(String status) {
        return switch (status) {
            case AgentRun.STATUS_DONE -> "done";
            case AgentRun.STATUS_ESCALATED -> "escalated";
            default -> "error";
        };
    }

    private void requireManager(UserContext user, Incident inc, String action) {
        if (!manages(user, inc)) {
            audit.logIncident(user, inc.id(), action, "forbidden", "需 created_by / owner / platform");
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "只有创建人、负责人或平台管理员可以启动有界排障");
        }
    }

    private static boolean manages(UserContext user, Incident inc) {
        return user.sub().equals(inc.createdBy())
                || user.sub().equals(inc.owner())
                || "platform".equals(user.role());
    }

    private static void requireReader(UserContext user) {
        if (user == null || user.authLevel() < 1) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "缺少读取运行的权限");
        }
    }

    private RunSummary summary(AgentRun r) {
        return new RunSummary(r.runId(), r.incidentId(), r.status(), r.budget(), r.used(),
                r.outcome(), r.caseId(), r.traceId(), r.createdBy(), r.createdAt(), r.finishedAt());
    }

    private RunView view(AgentRun r) {
        List<JsonNode> steps = new ArrayList<>();
        parseSteps(r.stepsJson()).forEach(steps::add);
        return new RunView(r.runId(), r.incidentId(), r.status(), r.budget(), r.used(),
                r.outcome(), r.caseId(), r.traceId(), r.createdBy(), r.createdAt(),
                r.finishedAt(), steps);
    }

    private ArrayNode parseSteps(String raw) {
        try {
            JsonNode node = json.readTree(raw == null ? "[]" : raw);
            if (node instanceof ArrayNode array) return array;
        } catch (RuntimeException ignored) {
            // 落 500 比伪造一份步骤更诚实：回放证据损坏不能被静默修复。
        }
        throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "运行步骤损坏");
    }

    private ObjectNode step(Instant at, String phase, String tool, String outcome, int calls,
                            String detail) {
        ObjectNode n = json.createObjectNode();
        n.put("at", at.toString());
        n.put("phase", phase);
        n.put("tool", tool);
        n.put("outcome", outcome);
        n.put("calls", calls);
        n.put("detail", detail);
        return n;
    }

    private String writeSteps(ArrayNode steps) {
        String raw = json.writeValueAsString(steps);
        if (raw.getBytes(StandardCharsets.UTF_8).length > MAX_STEPS_BYTES) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,
                    "运行步骤超过 64KB，拒绝写入");
        }
        return raw;
    }

    private static String trace(String body, String header) {
        String candidate = body == null || body.isBlank() ? header : body.trim();
        if (candidate == null || candidate.isBlank()) {
            return "agent-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        }
        String value = candidate.trim();
        if (!TRACE.matcher(value).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "traceId 必须是 8..64 位 [A-Za-z0-9_-]");
        }
        return value;
    }

    private static String required(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, field + " 不能为空");
        }
        return value.trim().toLowerCase(Locale.ROOT);
    }

    private static String optional(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }

    private static String detail(String value) {
        if (value == null) return "";
        String text = value.trim();
        if (text.length() > MAX_DETAIL) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "detail 超长（上限 500）");
        }
        return text;
    }

    private static int parseLimit(String raw) {
        if (raw == null || raw.isBlank()) return DEFAULT_LIST_LIMIT;
        int n;
        try {
            n = Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "limit 必须是 1..50 的整数");
        }
        if (n < 1 || n > MAX_LIST_LIMIT) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "limit 必须是 1..50 的整数");
        }
        return n;
    }

    private static String runningKey(String tenant, String incidentId) {
        return tenant + "#" + incidentId;
    }
}
