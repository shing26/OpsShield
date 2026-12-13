package com.opspilot.incident;

import com.opspilot.agent.AgentRun;
import com.opspilot.agent.AgentRunStore;
import com.opspilot.auth.UserContext;
import com.opspilot.metrics.AuditService;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 复盘报告 → 案例库（契约 plans/incident-report-case-accept.md）。
 *
 * <p>三条边界写在这一层而不是 UI 上：
 * <ul>
 *   <li>只归档「已结单 + 非拒答 + 有结论 + 有引用 + 有结单结论」的事故；</li>
 *   <li>案例是独立表，不写 corpus / ES / Qdrant；</li>
 *   <li>append-only + 一个结单周期一个案例，重复归档返回既有 caseId。</li>
 * </ul>
 */
@Service
public class IncidentCaseService {

    private static final int MAX_TITLE = 200;
    private static final int MAX_TAGS = 10;
    private static final int MAX_TAG_LENGTH = 32;
    private static final int MAX_QUERY = 200;
    private static final int DEFAULT_LIST_LIMIT = 20;
    private static final int MAX_LIST_LIMIT = 50;
    private static final int DEFAULT_SIMILAR_LIMIT = 5;
    private static final int MAX_SIMILAR_REQUEST = 20;
    /** AC-7 写「最多 5 条」，§5.4 写「上限 20」：按可同时满足两者的严格口径取 5。 */
    private static final int SIMILAR_CAP = 5;
    private static final int ROOT_CAUSE_LIMIT = 2000;

    private final IncidentStore incidents;
    private final IncidentCaseStore cases;
    private final AgentRunStore agentRuns;
    private final IncidentReportRenderer renderer;
    private final AuditService audit;
    private final ObjectMapper json;

    public IncidentCaseService(IncidentStore incidents, IncidentCaseStore cases,
                               AgentRunStore agentRuns,
                               IncidentReportRenderer renderer, AuditService audit, ObjectMapper json) {
        this.incidents = incidents;
        this.cases = cases;
        this.agentRuns = agentRuns;
        this.renderer = renderer;
        this.audit = audit;
        this.json = json;
    }

    public record Preview(String incidentId, String title, String markdown, Instant generatedAt,
                          Instant sourceClosedAt, String archivedCaseId, String reportSha256) {
    }

    public record Archived(String caseId, String incidentId, String title, String reportSha256,
                           Instant createdAt, boolean created) {
    }

    public Preview preview(UserContext user, String incidentId) {
        requireReader(user);
        Incident inc = load(user, incidentId);
        JsonNode diagnosis = eligibleDiagnosis(user, inc, false);
        Instant now = Instant.now();
        String markdown = renderer.render(inc, now, diagnosis);
        requireSize(markdown);
        String caseId = cases.findByPeriod(user.tenantId(), inc.id(), inc.closedAt())
                .map(IncidentCase::caseId).orElse(null);
        return new Preview(inc.id(), inc.title(), markdown, now, inc.closedAt(), caseId,
                renderer.sha256(markdown));
    }

    public Archived archive(UserContext user, String incidentId, String title, List<String> tags, Boolean confirm) {
        requireReader(user);
        Incident inc = load(user, incidentId);
        requireManager(user, inc);
        JsonNode diagnosis;
        String finalTitle;
        String tagsJson;
        try {
            if (!Boolean.TRUE.equals(confirm)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "归档必须带 confirm=true");
            }
            diagnosis = eligibleDiagnosis(user, inc, true);
            finalTitle = normalizeTitle(title, inc);
            tagsJson = normalizeTags(tags);
        } catch (ResponseStatusException denied) {
            audit.logIncident(user, inc.id(), "case", "invalid", String.valueOf(denied.getReason()));
            throw denied;
        }

        Optional<IncidentCase> existing = cases.findByPeriod(user.tenantId(), inc.id(), inc.closedAt());
        if (existing.isPresent()) {
            IncidentCase c = existing.get();
            agentRuns.linkCase(user.tenantId(), inc.id(), c.caseId());
            audit.logIncident(user, inc.id(), "case", "ok", "caseId=" + c.caseId() + " (existing)");
            return new Archived(c.caseId(), c.incidentId(), c.title(), c.reportSha256(),
                    c.createdAt(), false);
        }

        Instant now = Instant.now();
        String markdown;
        try {
            markdown = renderer.render(inc, now, diagnosis);
            requireSize(markdown);
        } catch (ResponseStatusException denied) {
            audit.logIncident(user, inc.id(), "case", "invalid", String.valueOf(denied.getReason()));
            throw denied;
        }
        String sha = renderer.sha256(markdown);
        IncidentCase draft = new IncidentCase(
                "case_" + UUID.randomUUID(),
                inc.tenant(),
                inc.id(),
                inc.closedAt(),
                finalTitle,
                nz(inc.service()),
                nz(inc.errorCode()),
                nz(inc.env()),
                inc.query(),
                rootCause(diagnosis.path("answer").asText("")),
                nz(inc.closeNote()),
                markdown,
                sha,
                tagsJson,
                user.sub(),
                now);
        try {
            cases.insert(draft);
        } catch (DuplicateKeyException race) {
            // 并发归档：唯一键是最终判据，回查后返回既有案例，不产生第二行。
            IncidentCase c = cases.findByPeriod(user.tenantId(), inc.id(), inc.closedAt())
                    .orElseThrow(() -> race);
            agentRuns.linkCase(user.tenantId(), inc.id(), c.caseId());
            audit.logIncident(user, inc.id(), "case", "ok", "caseId=" + c.caseId() + " (race)");
            return new Archived(c.caseId(), c.incidentId(), c.title(), c.reportSha256(),
                    c.createdAt(), false);
        }
        agentRuns.linkCase(user.tenantId(), inc.id(), draft.caseId());
        audit.logIncident(user, inc.id(), "case", "ok", "caseId=" + draft.caseId());
        return new Archived(draft.caseId(), draft.incidentId(), draft.title(), draft.reportSha256(),
                draft.createdAt(), true);
    }

    public List<IncidentCase.Summary> list(UserContext user, String q, String service,
                                           String errorCode, String limit) {
        requireReader(user);
        int n = parseLimit(limit, DEFAULT_LIST_LIMIT, MAX_LIST_LIMIT);
        String query = q == null ? null : q.trim();
        if (query != null && query.length() > MAX_QUERY) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "q 超长（上限 200）");
        }
        return cases.search(user.tenantId(), query, service, errorCode, n);
    }

    public IncidentCase getCase(UserContext user, String caseId) {
        requireReader(user);
        return cases.find(user.tenantId(), caseId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "案例不存在"));
    }

    public List<IncidentCase.Summary> similar(UserContext user, String incidentId, String limit) {
        requireReader(user);
        Incident inc = load(user, incidentId);
        if (isBlank(inc.service()) && isBlank(inc.errorCode())) {
            return List.of();
        }
        int n = parseLimit(limit, DEFAULT_SIMILAR_LIMIT, MAX_SIMILAR_REQUEST);
        return cases.similar(user.tenantId(), inc.service(), inc.errorCode(), inc.id(),
                Math.min(n, SIMILAR_CAP));
    }

    // ---- 内部 ----

    private Incident load(UserContext user, String incidentId) {
        return incidents.find(user.tenantId(), incidentId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "事故单不存在"));
    }

    /**
     * 预览与归档共用同一段诊断门槛；{@code requireCloseNote} 只对归档生效——
     * §5.1 的预览门槛不包含结单结论，AC-3 的归档门槛才包含。
     */
    private JsonNode eligibleDiagnosis(UserContext user, Incident inc, boolean requireCloseNote) {
        if (!inc.closed()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "事故未结单，不能生成复盘报告");
        }
        if (inc.closedAt() == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "事故缺少结单时刻，不能生成复盘报告");
        }
        if (requireCloseNote && isBlank(inc.closeNote())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "结单结论为空，不能归档为案例");
        }
        JsonNode diagnosis;
        if (!isBlank(inc.diagnosisJson())) {
            // Q2 正式口径：聊天 diagnosis_json 非空且合法时保持现状字节一致（用户当场所见优先）。
            try {
                diagnosis = json.readTree(inc.diagnosisJson());
            } catch (RuntimeException e) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "诊断快照损坏，不能生成复盘报告");
            }
        } else {
            // 回退：缺失/为空时用 done+diagnosed 且满足门槛的运行结果构造等价诊断快照。
            diagnosis = diagnosisFromRun(user, inc);
            if (diagnosis == null) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "事故没有诊断快照，不能生成复盘报告");
            }
        }
        JsonNode meta = diagnosis.path("meta");
        String gate = meta.path("gate").asText("none");
        if ("refuse".equals(gate) || "clarify".equals(gate) || meta.path("refused").asBoolean(false)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "拒答/澄清的诊断不能归档为案例");
        }
        if (isBlank(diagnosis.path("answer").asText(""))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "诊断结论为空，不能归档为案例");
        }
        JsonNode refs = diagnosis.path("refs");
        if (!refs.isArray() || refs.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "诊断缺少引用，不能归档为案例");
        }
        return diagnosis;
    }

    /**
     * B14-OS / ADR-0056 Q2：聊天诊断缺失时，从最近的 done+diagnosed 运行结果构造等价 diagnosis 快照。
     * 门槛不在本方法内放松——构造后仍由 {@link #eligibleDiagnosis} 的共用门槛判定。
     * 回退来源以正文首行标注（渲染器 §8 边界声明不改，报告 §3 即可核对来源）。
     */
    private JsonNode diagnosisFromRun(UserContext user, Incident inc) {
        for (AgentRun run : agentRuns.listWithResult(user.tenantId(), inc.id(), 20)) {
            JsonNode result;
            try {
                result = json.readTree(run.resultJson());
            } catch (RuntimeException e) {
                continue; // 损坏的运行结果不参与回退，继续找下一条。
            }
            String answer = result.path("answer").asText("");
            JsonNode refs = result.path("refs");
            if (isBlank(answer) || !refs.isArray() || refs.isEmpty()) continue;
            ObjectNode snapshot = json.createObjectNode();
            snapshot.put("answer", "【来源：有界运行结果（非聊天诊断）】\n" + answer);
            snapshot.set("refs", refs.deepCopy());
            ArrayNode actions = json.createArrayNode();
            JsonNode srcActions = result.path("actions");
            if (srcActions.isArray()) {
                for (JsonNode a : srcActions) {
                    ObjectNode act = actions.addObject();
                    act.set("step", a.path("step").deepCopy());
                    act.set("command", a.path("command").deepCopy());
                    if (a.has("n")) act.set("n", a.path("n").deepCopy());
                }
            }
            snapshot.set("actions", actions);
            ObjectNode meta = snapshot.putObject("meta");
            meta.put("gate", "none");
            meta.put("source", "agent_run");
            if (result.hasNonNull("trace")) meta.put("trace", result.path("trace").asText());
            return snapshot;
        }
        return null;
    }

    private void requireSize(String markdown) {
        if (IncidentReportRenderer.utf8Length(markdown) > IncidentReportRenderer.MAX_REPORT_BYTES) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "复盘报告超过 128KB，拒绝归档");
        }
    }

    private String normalizeTitle(String raw, Incident inc) {
        String title = raw == null ? "" : raw.trim();
        if (title.isEmpty()) title = inc.title();
        if (title.length() > MAX_TITLE) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "title 超长（上限 200）");
        }
        return title;
    }

    private String normalizeTags(List<String> raw) {
        if (raw == null || raw.isEmpty()) return null;
        LinkedHashSet<String> tags = new LinkedHashSet<>();
        for (String t : raw) {
            if (t == null) continue;
            String tag = t.trim();
            if (tag.isEmpty()) continue;
            if (tag.length() > MAX_TAG_LENGTH) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "单个标签超长（上限 32）");
            }
            tags.add(tag);
        }
        if (tags.size() > MAX_TAGS) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "标签最多 10 个");
        }
        return tags.isEmpty() ? null : json.writeValueAsString(new ArrayList<>(tags));
    }

    /** 结论摘要只取第一段可读正文，不复制完整答案：案例列表要短，完整内容在 report_md。 */
    private static String rootCause(String answer) {
        for (String line : answer.split("\\R")) {
            String t = line.trim();
            if (t.isEmpty()) continue;
            if (t.startsWith("#") || t.startsWith("|") || t.startsWith("```")) continue;
            t = t.replaceFirst("^[-*>\\s]+", "")
                    .replaceFirst("^\\d+[.)]\\s*", "")
                    .replace("**", "")
                    .replace("`", "")
                    .trim();
            if (t.isEmpty()) continue;
            return t.length() > ROOT_CAUSE_LIMIT ? t.substring(0, ROOT_CAUSE_LIMIT) : t;
        }
        return "";
    }

    private void requireManager(UserContext user, Incident inc) {
        boolean manages = user.sub().equals(inc.createdBy())
                || user.sub().equals(inc.owner())
                || "platform".equals(user.role());
        if (!manages) {
            audit.logIncident(user, inc.id(), "case", "forbidden", "需 created_by / owner / platform");
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "只有创建人、负责人或平台管理员可以归档案例");
        }
    }

    private static void requireReader(UserContext user) {
        if (user == null || user.authLevel() < 1) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "缺少读取案例的权限");
        }
    }

    private static int parseLimit(String raw, int fallback, int max) {
        if (raw == null || raw.isBlank()) return fallback;
        int n;
        try {
            n = Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "limit 必须是整数");
        }
        if (n < 1 || n > max) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "limit 必须在 1.." + max);
        }
        return n;
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}
