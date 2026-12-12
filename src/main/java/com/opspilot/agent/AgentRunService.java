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
import java.util.Objects;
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
    /** B14-OS / ADR-0056：result_json 与 steps_json 同为 64KB（UTF-8），超限 413 不截断。 */
    static final int MAX_RESULT_BYTES = 64 * 1024;
    static final int MAX_ANSWER_BYTES = 32 * 1024;
    static final int MAX_REFS = 50;
    static final int MAX_REFS_BYTES = 32 * 1024;
    static final int MAX_ACTIONS = 20;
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
    private final int resultMaxBytes;
    private final TransactionTemplate transaction;

    public AgentRunService(AgentRunStore runs, IncidentStore incidents, AuditService audit,
                           AgentRunLauncher launcher, ObjectMapper json,
                           @Value("${opspilot.agent.stale-after-minutes:10}") long staleAfterMinutes,
                           @Value("${opspilot.agent.retention-days:90}") long retentionDays,
                           @Value("${opspilot.agent.result-max-bytes:65536}") int resultMaxBytes,
                           PlatformTransactionManager transactionManager) {
        this.runs = runs;
        this.incidents = incidents;
        this.audit = audit;
        this.launcher = launcher;
        this.json = json;
        this.staleAfterMinutes = staleAfterMinutes;
        this.retentionDays = retentionDays;
        this.resultMaxBytes = resultMaxBytes > 0 ? resultMaxBytes : MAX_RESULT_BYTES;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    public record RunSummary(String runId, String incidentId, String status, int budget, int used,
                             String outcome, String caseId, String traceId, String createdBy,
                             Instant createdAt, Instant finishedAt) {
    }

    public record RunView(String runId, String incidentId, String status, int budget, int used,
                          String outcome, String caseId, String traceId, String createdBy,
                          Instant createdAt, Instant finishedAt, List<JsonNode> steps,
                          JsonNode result) {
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
                null,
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
        AgentRun run = loadRun(user, runId);
        // B14-OS / AC4：租户内已认证读者可读运行元数据，result 按 owner 遮蔽。
        boolean visible = user.sub().equals(run.createdBy())
                || "platform".equals(user.role())
                || manages(user, loadIncident(user, run.incidentId()));
        return view(run, !visible);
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
                    AgentRun.OUTCOME_ESCALATED, next, null, now);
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
        // B14-OS / ADR-0056：结构化结论与 status 同一 UPDATE 落账；finished_at 与外层一致。
        String resultJson = buildResultJson(req, run, status, now);
        steps.add(step(now, "finish", "none", terminalStepOutcome(status), 0,
                "运行完成：" + status));
        String next = writeSteps(steps);
        int updated = runs.finish(run.tenant(), run.runId(), status, outcome, next, resultJson, now);
        if (updated == 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "运行已被并发终结");
        }
        audit.logIncident(user, run.incidentId(), "agent", status,
                "runId=" + run.runId() + " traceId=" + run.traceId() + " outcome=" + outcome
                        + " result=" + (resultJson == null ? "none" : "present"));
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
                AgentRun.OUTCOME_ERROR, next, null, now) == 0) {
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
                        AgentRun.OUTCOME_ERROR, next, null, now) > 0) {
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
        return view(r, false);
    }

    /**
     * B14-OS / ADR-0056：结果字段按 owner 遮蔽。
     * `maskResult=true` 用于 get 路径——租户内已认证读者可读运行元数据，但只有触发人 /
     * createdBy / owner / platform 能看到 result；其他推进路径走 loadManagedRun，天然可见。
     */
    private RunView view(AgentRun r, boolean maskResult) {
        List<JsonNode> steps = new ArrayList<>();
        parseSteps(r.stepsJson()).forEach(steps::add);
        JsonNode result = null;
        if (r.resultJson() != null) {
            try {
                result = json.readTree(r.resultJson());
            } catch (RuntimeException e) {
                throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "运行结果损坏");
            }
        }
        if (maskResult) {
            result = null;
        }
        return new RunView(r.runId(), r.incidentId(), r.status(), r.budget(), r.used(),
                r.outcome(), r.caseId(), r.traceId(), r.createdBy(), r.createdAt(),
                r.finishedAt(), steps, result);
    }

    // ---- B14-OS / ADR-0056：结构化结果落账、校验与脱敏 ----

    /**
     * 从 Finish 请求构造 result_json。无结果字段时返回 null（与空 answer 严格区分）。
     * done 必须 answer 非空且 refs 非空，否则 400；字段级/总量上限越界一律拒绝，不截断。
     * 落账前对 answer/refs/actions 做服务端脱敏，禁止 JWT/口令 入库。
     */
    private String buildResultJson(AgentRunRequests.Finish req, AgentRun run,
                                   String status, Instant finishedAt) {
        if (req == null) {
            requireDoneResult(status, null, null);
            return null;
        }
        String rawAnswer = req.answer();
        List<AgentRunRequests.Ref> rawRefs = req.refs();
        List<AgentRunRequests.Action> rawActions = req.actions();
        boolean anyResult = rawAnswer != null || rawRefs != null || rawActions != null
                || req.trace() != null;
        requireDoneResult(status, rawAnswer, rawRefs);

        ObjectNode out = json.createObjectNode();
        // 键固定：缺省字段用 null/[]，不省略键以区分「无结果」与「字段缺失」。
        out.putNull("answer");
        out.putArray("refs");
        out.putArray("actions");
        out.putNull("trace");
        out.put("finished_at", finishedAt.toString());
        if (!anyResult) {
            return null;
        }

        String trace = req.trace() == null || req.trace().isBlank() ? run.traceId() : req.trace().trim();
        if (!TRACE.matcher(trace).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "result.trace 必须是 8..64 位 [A-Za-z0-9_-]");
        }
        out.put("trace", redact(trace));

        if (rawAnswer != null) {
            String answer = redact(rawAnswer);
            if (utf8(answer) > MAX_ANSWER_BYTES) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "result.answer 超过 32KB");
            }
            out.put("answer", answer);
        }

        if (rawRefs != null) {
            if (rawRefs.size() > MAX_REFS) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "result.refs 超过 50 项");
            }
            ArrayNode refs = (ArrayNode) out.get("refs");
            int bytes = 0;
            for (AgentRunRequests.Ref r : rawRefs) {
                // null 元素是畸形请求：显式 400，绝不跳过——否则空 refs 能绕过 done 门槛。
                if (r == null) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                            "result.refs 不能包含 null 项");
                }
                if (isBlank(r.breadcrumb()) || isBlank(r.service())) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                            "result.refs 每项必须含 breadcrumb 与 service");
                }
                ObjectNode n = refs.addObject();
                n.put("breadcrumb", redact(r.breadcrumb()));
                n.put("service", redact(r.service()));
                putIfPresent(n, "chunkId", r.chunkId());
                putIfPresent(n, "docId", r.docId());
                if (r.docVersion() != null) n.put("docVersion", r.docVersion());
                putIfPresent(n, "docStatus", r.docStatus());
                putIfPresent(n, "docDigest", r.docDigest());
                putIfPresent(n, "staleness", r.staleness());
                putIfPresent(n, "reviewedAt", r.reviewedAt());
            }
            bytes = utf8(json.writeValueAsString(refs));
            if (bytes > MAX_REFS_BYTES) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "result.refs 超过 32KB");
            }
        }

        if (rawActions != null) {
            if (rawActions.size() > MAX_ACTIONS) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "result.actions 超过 20 项");
            }
            ArrayNode actions = (ArrayNode) out.get("actions");
            for (AgentRunRequests.Action a : rawActions) {
                if (a == null) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                            "result.actions 不能包含 null 项");
                }
                ObjectNode n = actions.addObject();
                n.put("step", redact(a.step()));
                n.put("command", redact(a.command()));
            }
        }

        String raw = json.writeValueAsString(out);
        if (utf8(raw) > resultMaxBytes) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,
                    "运行结果超过 64KB，拒绝写入");
        }
        return raw;
    }

    private static void requireDoneResult(String status, String answer,
                                          List<AgentRunRequests.Ref> refs) {
        if (!AgentRun.STATUS_DONE.equals(status)) return;
        if (isBlank(answer)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "done 运行必须带非空 answer");
        }
        // 按非 null 项计数：`refs:[null]` 不能算“非空 refs”而绕过 done 门槛。
        boolean hasRef = refs != null && refs.stream().anyMatch(Objects::nonNull);
        if (!hasRef) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "done 运行必须带非空 refs");
        }
    }

    private void putIfPresent(ObjectNode node, String key, String value) {
        if (value != null && !value.isBlank()) node.put(key, redact(value));
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private static int utf8(String s) {
        return s == null ? 0 : s.getBytes(StandardCharsets.UTF_8).length;
    }

    /**
     * 服务端最小脱敏：JWT / Bearer 头 / 口令赋值 / .env 赋值 / 常见 PII 标记。
     * 只做保守替换，不改写正文语义；定向测试断言这些标记不出现在 result_json。
     */
    private static String redact(String raw) {
        if (raw == null || raw.isEmpty()) return raw;
        String s = raw;
        // Authorization 头与其值
        s = s.replaceAll("(?i)Authorization\\s*[:=]\\s*Bearer\\s+[A-Za-z0-9._~+/=-]+",
                "Authorization: Bearer ***");
        s = s.replaceAll("(?i)Bearer\\s+[A-Za-z0-9._~+/=-]{16,}", "Bearer ***");
        // JWT 三段式
        s = s.replaceAll("(?<![A-Za-z0-9])eyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+",
                "***");
        // 口令 / 密钥赋值（含 .env 风格 KEY=VALUE），保留键名，替换值
        s = s.replaceAll("(?i)\\b(password|passwd|pwd|secret|token|api[_-]?key|JWT_SECRET)\\b"
                        + "\\s*[:=]\\s*[^\\s,;\"']+", "$1=***");
        // 常见 PII：完整手机号 / 身份证 / 信用卡号
        s = s.replaceAll("(?<!\\d)1[3-9]\\d{9}(?!\\d)", "***");
        s = s.replaceAll("(?<!\\d)\\d{17}[0-9Xx](?!\\d)", "***");
        s = s.replaceAll("(?<!\\d)(?:\\d[ -]?){13,18}\\d(?!\\d)", "***");
        return s;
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
