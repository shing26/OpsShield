package com.opspilot.incident;

import com.opspilot.auth.UserContext;
import com.opspilot.auth.UserStore;
import com.opspilot.metrics.AuditService;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 契约 §9 AC-3..AC-8：归档门槛、幂等与追加、租户隔离、权限、检索、审计。
 */
@SpringBootTest(properties = {
        "opspilot.storage.mode=memory", "opspilot.dashscope.mode=mock",
        "opspilot.probes.enabled=false",
        "spring.datasource.url=jdbc:h2:mem:incidentcases;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.flyway.clean-disabled=true"})
class IncidentCaseServiceTest {

    @org.springframework.test.context.DynamicPropertySource
    static void jwtSecret(org.springframework.test.context.DynamicPropertyRegistry r) {
        r.add("JWT_SECRET", () -> "incidentcases".repeat(3));
    }

    @Autowired IncidentService incidents;
    @Autowired IncidentCaseService cases;
    @Autowired UserStore users;
    @Autowired AuditService audit;
    @Autowired JdbcTemplate jdbc;

    static final UserContext ALICE = new UserContext("t1-alice", "sre", 3, "tenant-1");
    static final UserContext BOB = new UserContext("t1-bob", "sre", 3, "tenant-1");
    static final UserContext ACME = new UserContext("t2-carol", "sre", 3, "tenant-2");

    @BeforeEach
    void seedUsers() {
        seed("t1-alice", "tenant-1", 3, "sre");
        seed("t1-bob", "tenant-1", 3, "sre");
        seed("t2-carol", "tenant-2", 3, "sre");
    }

    private void seed(String sub, String tenant, int level, String role) {
        if (users.find(sub) != null) return;
        users.insert(sub, "x", tenant, level, role);
    }

    private static String diagnosis(String gate, int refs, String answer) {
        StringBuilder sb = new StringBuilder("{\"answer\":\"").append(answer.replace("\"", "\\\""))
                .append("\",\"refs\":[");
        for (int i = 0; i < refs; i++) {
            if (i > 0) sb.append(',');
            sb.append("{\"chunkId\":\"chunk-").append(i).append("\",\"service\":\"payment-service\",")
                    .append("\"staleness\":\"fresh\"}");
        }
        return sb.append("],\"actions\":[],\"meta\":{\"gate\":\"").append(gate).append("\"}}").toString();
    }

    private Incident createIncident(String clientId, String title, String service, String errorCode) {
        return incidents.create(ALICE, new IncidentRequests.Create(clientId, title, "回调超时",
                service, errorCode, "prod", "", "manual", "P1")).incident();
    }

    private Incident closedIncident(String clientId, String title, String service, String errorCode) {
        return closedIncidentAs(ALICE, clientId, title, service, errorCode);
    }

    private Incident closedIncidentAs(UserContext user, String clientId, String title,
                                      String service, String errorCode) {
        Incident i = incidents.create(user, new IncidentRequests.Create(clientId, title, "回调超时",
                service, errorCode, "prod", "", "manual", "P1")).incident();
        incidents.patch(user, i.id(), new IncidentRequests.Patch(null, null, null, null, null, null,
                "closed", null, null, diagnosis("none", 2, "## 问题定位\\n连接池耗尽。"),
                "[{\"at\":\"2026-11-20T09:00:00Z\",\"kind\":\"diagnosis\",\"text\":\"诊断完成\",\"meta\":\"\"}]",
                "扩容后恢复"));
        return incidents.get(user, i.id());
    }

    private static HttpStatus status(Runnable r) {
        ResponseStatusException e = assertThrows(ResponseStatusException.class, r::run);
        return HttpStatus.valueOf(e.getStatusCode().value());
    }

    private int caseRows(String incidentId) {
        Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM incident_cases WHERE tenant = 'tenant-1' AND incident_id = ?",
                Integer.class, incidentId);
        return n == null ? 0 : n;
    }

    private boolean auditHas(String action, String outcome) {
        return audit.recentSince(0, 200).events().stream().anyMatch(e ->
                "incident".equals(e.get("ev")) && action.equals(e.get("action"))
                        && outcome.equals(e.get("outcome")));
    }

    private long auditCount(String action, String outcome) {
        return audit.recentSince(0, 200).events().stream().filter(e ->
                "incident".equals(e.get("ev")) && action.equals(e.get("action"))
                        && outcome.equals(e.get("outcome"))).count();
    }

    @Test
    void previewAllowsClosedIncidentWithoutCloseNote() {
        Incident inc = createIncident("c-nonote", "无结单结论", "svc-nonote", "E-NONOTE");
        incidents.patch(ALICE, inc.id(), new IncidentRequests.Patch(null, null, null, null, null, null,
                "closed", null, null, diagnosis("none", 1, "结论"), "[]", null));

        assertDoesNotThrow(() -> cases.preview(ALICE, inc.id()),
                "§5.1 预览门槛不含结单结论，closeNote 为空也应可预览");
        assertEquals(HttpStatus.CONFLICT,
                status(() -> cases.archive(ALICE, inc.id(), null, null, true)),
                "AC-3 归档门槛仍要求结单结论非空");
    }

    @Test
    void similarNeverReturnsMoreThanFive() {
        Incident first = null;
        for (int i = 0; i < 7; i++) {
            Incident inc = closedIncident("c-cap-" + i, "容量 " + i, "svc-cap", "E-CAP");
            cases.archive(ALICE, inc.id(), null, null, true);
            if (first == null) first = inc;
        }
        assertEquals(5, cases.similar(ALICE, first.id(), "20").size(),
                "AC-7：相似案例最多 5 条（limit 上探也不超过 5）");
    }

    @Test
    void invalidArchiveParamsStillWriteCaseAudit() {
        Incident inc = closedIncident("c-audit-param", "参数审计", "svc-audit", "E-AUDIT");
        long before = auditCount("case", "invalid");

        assertEquals(HttpStatus.BAD_REQUEST,
                status(() -> cases.archive(ALICE, inc.id(), "x".repeat(201), null, true)));
        assertEquals(HttpStatus.BAD_REQUEST,
                status(() -> cases.archive(ALICE, inc.id(), null,
                        List.of("t1", "t2", "t3", "t4", "t5", "t6", "t7", "t8", "t9", "t10", "t11"), true)));

        assertEquals(before + 2, auditCount("case", "invalid"),
                "AC-8：参数非法也必须落 action=case 审计");
        assertEquals(0, caseRows(inc.id()));
    }

    @Test
    void previewRejectsOpenRefuseAndClarify() {
        Incident open = createIncident("c-open", "未结单", "payment-service", "50041");
        assertEquals(HttpStatus.CONFLICT, status(() -> cases.preview(ALICE, open.id())));

        Incident refused = closedIncidentWithGate("c-refuse", "gate-refuse", "payment-service",
                "50042", "refuse", 2);
        assertEquals(HttpStatus.CONFLICT, status(() -> cases.preview(ALICE, refused.id())));

        Incident clarify = closedIncidentWithGate("c-clarify", "gate-clarify", "payment-service",
                "50043", "clarify", 2);
        assertEquals(HttpStatus.CONFLICT, status(() -> cases.preview(ALICE, clarify.id())));

        Incident noRefs = closedIncidentWithGate("c-norefs", "no-refs", "payment-service",
                "50044", "none", 0);
        assertEquals(HttpStatus.CONFLICT, status(() -> cases.preview(ALICE, noRefs.id())));
    }

    private Incident closedIncidentWithGate(String clientId, String title, String service,
                                            String errorCode, String gate, int refs) {
        Incident i = createIncident(clientId, title, service, errorCode);
        incidents.patch(ALICE, i.id(), new IncidentRequests.Patch(null, null, null, null, null, null,
                "closed", null, null, diagnosis(gate, refs, "结论"), "[]", "已处置"));
        return incidents.get(ALICE, i.id());
    }

    @Test
    void archiveRequiresConfirmAndManager() {
        Incident inc = closedIncident("c-confirm", "确认门", "payment-service", "50041");

        assertEquals(HttpStatus.BAD_REQUEST,
                status(() -> cases.archive(ALICE, inc.id(), null, null, null)));
        assertEquals(0, caseRows(inc.id()));

        assertEquals(HttpStatus.FORBIDDEN,
                status(() -> cases.archive(BOB, inc.id(), null, null, true)));
        assertEquals(0, caseRows(inc.id()));
        assertTrue(auditHas("case", "forbidden"), "越权归档必须留审计");
    }

    @Test
    void archiveIsIdempotentPerClosedPeriod() {
        Incident inc = closedIncident("c-idem", "幂等", "payment-service", "50041");

        IncidentCaseService.Archived first = cases.archive(ALICE, inc.id(), null, null, true);
        IncidentCaseService.Archived second = cases.archive(ALICE, inc.id(), "改个标题", null, true);

        assertTrue(first.created());
        assertFalse(second.created());
        assertEquals(first.caseId(), second.caseId(), "同一结单周期只能有一个案例");
        assertEquals(1, caseRows(inc.id()));
        assertEquals("幂等", second.title(), "重复归档不得覆盖既有标题");
        assertTrue(auditHas("case", "ok"));
    }

    @Test
    void reopenAndRecloseCreatesSecondCase() throws Exception {
        Incident inc = closedIncident("c-reopen", "重开", "payment-service", "50041");
        cases.archive(ALICE, inc.id(), null, null, true);

        incidents.patch(ALICE, inc.id(), new IncidentRequests.Patch(null, null, null, null, null, null,
                "open", null, null, null, null, null));
        Thread.sleep(15);
        incidents.patch(ALICE, inc.id(), new IncidentRequests.Patch(null, null, null, null, null, null,
                "closed", null, null, null, null, "第二次结单"));

        IncidentCaseService.Archived second = cases.archive(ALICE, inc.id(), null, null, true);
        assertTrue(second.created(), "新的结单周期必须产生新案例");
        assertEquals(2, caseRows(inc.id()), "旧案例保留，新案例追加");
    }

    @Test
    void tenantIsolationOnPreviewCaseAndSimilar() {
        Incident inc = closedIncident("c-tenant", "租户", "payment-service", "50041");
        String caseId = cases.archive(ALICE, inc.id(), null, null, true).caseId();
        Incident other = closedIncidentAs(ACME, "c-tenant-2", "另一个租户", "payment-service", "50041");
        String otherCase = cases.archive(ACME, other.id(), null, null, true).caseId();

        assertEquals(HttpStatus.NOT_FOUND, status(() -> cases.preview(ACME, inc.id())));
        assertEquals(HttpStatus.NOT_FOUND, status(() -> cases.getCase(ACME, caseId)));
        assertEquals(HttpStatus.NOT_FOUND, status(() -> cases.similar(ACME, inc.id(), null)));

        List<IncidentCase.Summary> mine = cases.list(ALICE, null, null, null, null);
        assertTrue(mine.stream().anyMatch(s -> s.caseId().equals(caseId)));
        assertFalse(mine.stream().anyMatch(s -> s.caseId().equals(otherCase)),
                "案例列表不得泄漏其他租户");
    }

    @Test
    void searchFiltersAndSimilarCases() {
        Incident a = closedIncident("c-a", "支付回调超时", "svc-similar", "E-SIM-1");
        Incident b = closedIncident("c-b", "支付重试风暴", "svc-similar", "E-SIM-1");
        Incident c = closedIncident("c-c", "库存超卖", "svc-other", "E-OTHER");
        String caseA = cases.archive(ALICE, a.id(), null, null, true).caseId();
        String caseB = cases.archive(ALICE, b.id(), null, null, true).caseId();
        String caseC = cases.archive(ALICE, c.id(), null, null, true).caseId();

        List<IncidentCase.Summary> hits = cases.list(ALICE, "支付", null, null, "50");
        assertTrue(hits.stream().anyMatch(s -> s.caseId().equals(caseA)));
        assertTrue(hits.stream().anyMatch(s -> s.caseId().equals(caseB)));
        assertFalse(hits.stream().anyMatch(s -> s.caseId().equals(caseC)));

        List<IncidentCase.Summary> exact = cases.list(ALICE, null, "svc-other", null, null);
        assertEquals(1, exact.size());
        assertEquals(caseC, exact.get(0).caseId());

        List<IncidentCase.Summary> similar = cases.similar(ALICE, a.id(), null);
        assertEquals(1, similar.size(), "同 service+errorCode 的案例只有 B");
        assertEquals(caseB, similar.get(0).caseId(), "必须排除来源事故自身");
    }

    @Test
    void similarIsEmptyWhenBothIdentifiersMissing() {
        Incident none = closedIncident("c-none", "无标识符", "", "");
        cases.archive(ALICE, none.id(), null, null, true);
        assertTrue(cases.similar(ALICE, none.id(), null).isEmpty());
    }

    @Test
    void reportDoesNotContainCommentBody() {
        Incident inc = closedIncident("c-comment", "评论隔离", "payment-service", "50041");
        incidents.addComment(ALICE, inc.id(), new IncidentRequests.Comment("未证实的猜测：可能是 DNS", null));

        IncidentCase c = cases.getCase(ALICE,
                cases.archive(ALICE, inc.id(), null, null, true).caseId());
        assertFalse(c.reportMd().contains("未证实的猜测"), "评论正文不得进入复盘报告");
        assertEquals(64, c.reportSha256().length());
        assertEquals(c.reportSha256(),
                new IncidentReportRenderer(new tools.jackson.databind.ObjectMapper()).sha256(c.reportMd()),
                "落库哈希必须等于报告字节摘要");
    }

    @Test
    void listLimitIsBounded() {
        assertEquals(HttpStatus.BAD_REQUEST, status(() -> cases.list(ALICE, null, null, null, "51")));
        assertEquals(HttpStatus.BAD_REQUEST, status(() -> cases.list(ALICE, null, null, null, "abc")));
    }

    // ---- B14-OS / ADR-0056 Q2：聊天诊断优先、运行结果回退 ----

    /** 已闭单但没有聊天诊断快照的事故（结单结论非空，供归档）。 */
    private Incident closedIncidentWithoutDiagnosis(String clientId, String title) {
        Incident i = createIncident(clientId, title, "payment-service", "E-B14");
        incidents.patch(ALICE, i.id(), new IncidentRequests.Patch(null, null, null, null, null, null,
                "closed", null, null, null, "[]", "扩容后恢复"));
        return incidents.get(ALICE, i.id());
    }

    private void insertRunResult(String runId, String incidentId, String resultJson, String status,
                                 String outcome) {
        jdbc.update("INSERT INTO agent_runs (run_id, tenant, incident_id, status, budget, used,"
                        + " outcome, steps_json, result_json, trace_id, running_key, created_by,"
                        + " created_at, finished_at)"
                        + " VALUES (?, 'tenant-1', ?, ?, 2, 1, ?, '[]', ?, ?, NULL, 't1-alice',"
                        + " CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)",
                runId, incidentId, status, outcome, resultJson, "agent-" + runId);
    }

    private static String runResult(String answer, int refs) {
        StringBuilder sb = new StringBuilder("{\"answer\":\"").append(answer.replace("\"", "\\\""))
                .append("\",\"refs\":[");
        for (int i = 0; i < refs; i++) {
            if (i > 0) sb.append(',');
            sb.append("{\"breadcrumb\":\"排查步骤 > 第").append(i + 1)
                    .append("步\",\"service\":\"payment-service\",\"chunkId\":\"chunk-").append(i)
                    .append("\",\"staleness\":\"fresh\"}");
        }
        return sb.append("],\"actions\":[{\"step\":\"查看连接数\",\"command\":\"kubectl get pods\"}],")
                .append("\"trace\":\"agent-runtrace1\",\"finished_at\":\"2026-12-13T00:00:00Z\"}")
                .toString();
    }

    @Test
    void previewFallsBackToRunResultWhenChatDiagnosisMissing() {
        Incident inc = closedIncidentWithoutDiagnosis("c-b14-fallback", "运行结果回退");
        insertRunResult("run_b14_fallback", inc.id(), runResult("连接池耗尽，需扩容", 2),
                "done", "diagnosed");

        IncidentCaseService.Preview preview = cases.preview(ALICE, inc.id());
        assertTrue(preview.markdown().contains("## 3. 诊断结论"));
        assertTrue(preview.markdown().contains("【来源：有界运行结果（非聊天诊断）】"),
                "AC6：回退报告必须标明来源");
        assertTrue(preview.markdown().contains("连接池耗尽，需扩容"));
        assertTrue(preview.markdown().contains("## 4. 证据（2 条）"));
        assertTrue(preview.markdown().contains("kubectl get pods"),
                "回退快照必须保留只读行动契约");

        IncidentCaseService.Archived archived = cases.archive(ALICE, inc.id(), null, null, true);
        assertTrue(archived.created(), "回退快照满足门槛时归档必须成功");
        assertEquals(64, archived.reportSha256().length());
    }

    @Test
    void chatDiagnosisTakesPriorityOverRunResult() {
        Incident inc = closedIncidentWithGate("c-b14-priority", "聊天优先", "payment-service",
                "E-B14P", "none", 1);
        insertRunResult("run_b14_priority", inc.id(), runResult("运行结果里的结论文本", 1),
                "done", "diagnosed");

        String md = cases.preview(ALICE, inc.id()).markdown();
        assertTrue(md.contains("结论"), "聊天快照优先：报告呈现用户当场所见");
        assertFalse(md.contains("【来源：有界运行结果（非聊天诊断）】"),
                "AC6：聊天快照存在时不得回退运行结果");
        assertFalse(md.contains("运行结果里的结论文本"));
    }

    @Test
    void runResultWithoutRefsOrAnswerCannotUnlockReport() {
        Incident noRefs = closedIncidentWithoutDiagnosis("c-b14-norefs", "运行结果无引用");
        insertRunResult("run_b14_norefs", noRefs.id(), runResult("只有结论", 0), "done", "diagnosed");
        assertEquals(HttpStatus.CONFLICT, status(() -> cases.preview(ALICE, noRefs.id())),
                "AC5/Q4：空引用不得为运行结果开例外");

        Incident noRun = closedIncidentWithoutDiagnosis("c-b14-norun", "无任何结论");
        assertEquals(HttpStatus.CONFLICT, status(() -> cases.preview(ALICE, noRun.id())),
                "既无聊天诊断也无运行结果时必须 409");
    }

    @Test
    void escalatedRunResultDoesNotUnlockReport() {
        Incident inc = closedIncidentWithoutDiagnosis("c-b14-escalated", "升级运行");
        insertRunResult("run_b14_escalated", inc.id(), runResult("部分答案", 1),
                "escalated", "escalated");
        assertEquals(HttpStatus.CONFLICT, status(() -> cases.preview(ALICE, inc.id())),
                "AC5：只有 done+diagnosed 运行可回退，escalated 部分结果不得解锁");
    }
}
