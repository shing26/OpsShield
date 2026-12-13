package com.opspilot.agent;

import com.opspilot.auth.UserContext;
import com.opspilot.auth.UserStore;
import com.opspilot.incident.Incident;
import com.opspilot.incident.IncidentCaseService;
import com.opspilot.incident.IncidentRequests;
import com.opspilot.incident.IncidentService;
import com.opspilot.metrics.AuditService;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A3-M2：运行账本、预算、终态、租户隔离、超时回收与保留期清扫。
 *
 * <p>测试直接调用包内维护方法，不等待 {@code @Scheduled} 的真实时钟。
 */
@SpringBootTest(properties = {
        "opspilot.storage.mode=memory", "opspilot.dashscope.mode=mock",
        "opspilot.probes.enabled=false",
        "spring.datasource.url=jdbc:h2:mem:agentruns;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.flyway.clean-disabled=true",
        "opspilot.agent.scan-initial-delay-ms=86400000",
        "opspilot.agent.scan-interval-ms=86400000",
        "opspilot.agent.orchestrator-enabled=false"})
class AgentRunServiceTest {

    @org.springframework.test.context.DynamicPropertySource
    static void jwtSecret(org.springframework.test.context.DynamicPropertyRegistry r) {
        r.add("JWT_SECRET", () -> "agentruns".repeat(4));
    }

    @Autowired AgentRunService runs;
    @Autowired IncidentService incidents;
    @Autowired IncidentCaseService cases;
    @Autowired UserStore users;
    @Autowired AuditService audit;
    @Autowired JdbcTemplate jdbc;

    static final UserContext ALICE = new UserContext("t1-alice", "sre", 3, "tenant-1");
    static final UserContext BOB = new UserContext("t1-bob", "sre", 3, "tenant-1");
    static final UserContext ACME = new UserContext("t2-carol", "sre", 3, "tenant-2");
    static final UserContext PLATFORM = new UserContext("platform-1", "platform", 3, "tenant-1");

    @BeforeEach
    void seedUsers() {
        jdbc.update("DELETE FROM agent_runs");
        seed("t1-alice", "tenant-1", "sre");
        seed("t1-bob", "tenant-1", "sre");
        seed("t2-carol", "tenant-2", "sre");
        seed("platform-1", "tenant-1", "platform");
    }

    private void seed(String sub, String tenant, String role) {
        if (users.find(sub) != null) return;
        users.insert(sub, "x", tenant, 3, role);
    }

    private Incident incident() {
        return incidents.create(ALICE, new IncidentRequests.Create(
                "cid-" + java.util.UUID.randomUUID(), "有界排障单", "支付 502", "payment-service",
                "50041", "prod", "", "manual", "P1")).incident();
    }

    private Incident closedIncident() {
        Incident i = incident();
        String diagnosis = "{\"answer\":\"连接池耗尽\",\"refs\":[{\"chunkId\":\"chunk-1\","
                + "\"service\":\"payment-service\",\"staleness\":\"fresh\"}],"
                + "\"actions\":[],\"meta\":{\"gate\":\"none\"}}";
        incidents.patch(ALICE, i.id(), new IncidentRequests.Patch(null, null, null, null, null, null,
                "closed", null, null, diagnosis, "[]", "扩容后恢复"));
        return incidents.get(ALICE, i.id());
    }

    private static HttpStatus status(Runnable r) {
        ResponseStatusException e = assertThrows(ResponseStatusException.class, r::run);
        return HttpStatus.valueOf(e.getStatusCode().value());
    }

    private AgentRunService.RunView create(UserContext user, String incidentId) {
        return runs.create(user, incidentId, new AgentRunRequests.Create(null), "agent-testtrace1");
    }

    private static AgentRunRequests.Step step(String phase, String tool, String outcome, int calls) {
        return new AgentRunRequests.Step(phase, tool, outcome, "ok", calls);
    }

    /** B14-OS：done 必须带非空 answer 与 refs；这是满足新契约的合法 fixture，断言不变。 */
    private static AgentRunRequests.Finish doneFinish() {
        return new AgentRunRequests.Finish("done", "diagnosed", "连接池耗尽",
                List.of(new AgentRunRequests.Ref("ops/db-pool#c1", "payment-service",
                        "chunk-1", null, null, null, null, "fresh", null)),
                List.of(new AgentRunRequests.Action("查看连接池", "kubectl get pods")),
                null);
    }

    private HttpStatus stepStatus(String runId, int calls) {
        try {
            runs.appendStep(ALICE, runId, step("followup", "ask_ops", "answered", calls));
            return HttpStatus.OK;
        } catch (ResponseStatusException e) {
            return HttpStatus.valueOf(e.getStatusCode().value());
        }
    }

    private HttpStatus handoffStatus(String runId, String reason) {
        try {
            runs.handoff(ALICE, runId, new AgentRunRequests.Handoff(reason));
            return HttpStatus.OK;
        } catch (ResponseStatusException e) {
            return HttpStatus.valueOf(e.getStatusCode().value());
        }
    }

    private static <T> List<T> runConcurrently(Callable<T> task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        Callable<T> gated = () -> {
            start.await();
            return task.call();
        };
        try {
            Future<T> first = pool.submit(gated);
            Future<T> second = pool.submit(gated);
            start.countDown();
            return List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
    }

    private long auditCount(String outcome) {
        return audit.recentSince(0, 500).events().stream().filter(e ->
                "incident".equals(e.get("ev")) && "agent".equals(e.get("action"))
                        && outcome.equals(e.get("outcome"))).count();
    }

    @Test
    void createRequiresManagerAndAllowsOnlyOneRunning() {
        Incident inc = incident();
        AgentRunService.RunView run = create(ALICE, inc.id());

        assertEquals(AgentRun.STATUS_RUNNING, run.status());
        assertEquals(2, run.budget());
        assertEquals(0, run.used());
        assertEquals("agent-testtrace1", run.traceId());
        assertTrue(run.steps().isEmpty());

        assertEquals(HttpStatus.CONFLICT, status(() -> create(ALICE, inc.id())));
        assertEquals(HttpStatus.FORBIDDEN, status(() -> create(BOB, inc.id())));
        assertEquals(HttpStatus.NOT_FOUND, status(() -> create(ACME, inc.id())));
        assertEquals(HttpStatus.NOT_FOUND, status(() -> runs.get(ACME, run.runId())));
        assertEquals(HttpStatus.NOT_FOUND, status(() -> runs.list(ACME, inc.id(), null)));

        runs.finish(ALICE, run.runId(), doneFinish());
        assertDoesNotThrow(() -> create(ALICE, inc.id()),
                "终态把 running_key 置空后，同一事故可以再启动一次");
        assertTrue(auditCount("ok") >= 2, "启动必须留审计");
    }

    @Test
    void budgetStopsAtTwoAndThirdAttemptEscalatesWithoutIncrement() {
        AgentRunService.RunView run = create(ALICE, incident().id());
        runs.appendStep(ALICE, run.runId(), step("triage", "ask_ops", "answered", 1));
        runs.appendStep(ALICE, run.runId(), step("followup", "ask_ops", "answered", 1));

        AgentRunService.RunView escalated = runs.appendStep(ALICE, run.runId(),
                step("followup", "ask_ops", "answered", 1));

        assertEquals(AgentRun.STATUS_ESCALATED, escalated.status());
        assertEquals(AgentRun.OUTCOME_ESCALATED, escalated.outcome());
        assertEquals(2, escalated.used(), "第 3 次尝试不得把 used 推到 3");
        assertEquals("budget_exhausted", escalated.steps().get(2).path("outcome").asText());
        assertEquals(2, jdbc.queryForObject(
                "SELECT used FROM agent_runs WHERE run_id = ?", Integer.class, run.runId()));
        assertTrue(auditCount("escalated") >= 1);
    }

    @Test
    void finishIsTerminalAndCannotRepeat() {
        AgentRunService.RunView run = create(ALICE, incident().id());
        AgentRunService.RunView done = runs.finish(ALICE, run.runId(),
                doneFinish());

        assertEquals(AgentRun.STATUS_DONE, done.status());
        assertEquals(AgentRun.OUTCOME_DIAGNOSED, done.outcome());
        assertNotNull(done.finishedAt());
        assertEquals("finish", done.steps().get(done.steps().size() - 1).path("phase").asText());
        assertEquals("done", done.steps().get(done.steps().size() - 1).path("outcome").asText(),
                "步骤 outcome 必须落在契约枚举内，diagnosed 只属于运行列");
        assertEquals(HttpStatus.CONFLICT, status(() -> runs.finish(ALICE, run.runId(),
                doneFinish())));
    }

    @Test
    void concurrentStepsNeverExceedBudgetOrDropAcceptedSteps() throws Exception {
        AgentRunService.RunView run = create(ALICE, incident().id());
        runs.appendStep(ALICE, run.runId(), step("triage", "ask_ops", "answered", 1));

        List<HttpStatus> statuses = runConcurrently(() -> stepStatus(run.runId(), 1));
        AgentRunService.RunView finalRun = runs.get(ALICE, run.runId());

        assertEquals(List.of(HttpStatus.OK, HttpStatus.OK), statuses,
                "两个并发回调都必须得到明确回应：一个推进，一个落预算耗尽");
        assertEquals(AgentRun.STATUS_ESCALATED, finalRun.status());
        assertEquals(2, finalRun.used(), "第 3 次尝试不得把 used 推到 3");
        assertEquals(3, finalRun.steps().size(), "前置 1 步 + 并发 1 步 + budget_exhausted");
        assertEquals(2, finalRun.steps().stream().mapToInt(s -> s.path("calls").asInt()).sum(),
                "账本中的 calls 总数必须等于实际放行的网关调用数");
        assertEquals("budget_exhausted",
                finalRun.steps().get(finalRun.steps().size() - 1).path("outcome").asText());
    }

    @Test
    void concurrentHandoffSucceedsOnceAndRejectsTheSecond() throws Exception {
        AgentRunService.RunView run = create(ALICE, incident().id());
        runs.finish(ALICE, run.runId(), new AgentRunRequests.Finish("failed", "error"));

        List<HttpStatus> statuses = runConcurrently(
                () -> handoffStatus(run.runId(), "并发接管"));
        AgentRunService.RunView handed = runs.get(ALICE, run.runId());

        assertTrue(statuses.contains(HttpStatus.OK));
        assertTrue(statuses.contains(HttpStatus.CONFLICT), "重复接管必须 409，不能静默丢一条");
        assertEquals(1, handed.steps().stream()
                .filter(s -> "handoff".equals(s.path("phase").asText())).count());
    }

    @Test
    void handoffOnlyAfterTerminalAndOnlyOnce() {
        AgentRunService.RunView run = create(ALICE, incident().id());
        assertEquals(HttpStatus.CONFLICT, status(() -> runs.handoff(ALICE, run.runId(),
                new AgentRunRequests.Handoff("现在接管"))));

        runs.finish(ALICE, run.runId(), new AgentRunRequests.Finish("failed", "error"));
        AgentRunService.RunView handed = runs.handoff(ALICE, run.runId(),
                new AgentRunRequests.Handoff("工具超时，人工接管"));

        assertEquals(AgentRun.STATUS_FAILED, handed.status());
        assertEquals("handoff", handed.steps().get(handed.steps().size() - 1)
                .path("phase").asText());
        assertEquals(HttpStatus.CONFLICT, status(() -> runs.handoff(ALICE, run.runId(),
                new AgentRunRequests.Handoff("重复"))));

        AgentRunService.RunView done = create(ALICE, incident().id());
        runs.finish(ALICE, done.runId(), doneFinish());
        assertEquals(HttpStatus.CONFLICT, status(() -> runs.handoff(ALICE, done.runId(),
                new AgentRunRequests.Handoff("已完成无需接管"))));
        assertTrue(auditCount("handoff") >= 1);
    }

    @Test
    void stepsJsonIsCappedWithoutTruncation() {
        AgentRunService.RunView run = create(ALICE, incident().id());
        boolean rejected = false;
        for (int i = 0; i < 160; i++) {
            try {
                runs.appendStep(ALICE, run.runId(), new AgentRunRequests.Step(
                        "report", "none", "done", "x".repeat(500), 0));
            } catch (ResponseStatusException e) {
                assertEquals(HttpStatus.PAYLOAD_TOO_LARGE, e.getStatusCode());
                rejected = true;
                break;
            }
        }
        assertTrue(rejected, "超过 64KB 必须失败，而不是截断后继续");
    }

    @Test
    void staleRunningIsRecoveredToFailed() {
        AgentRunService.RunView run = create(ALICE, incident().id());
        jdbc.update("UPDATE agent_runs SET created_at = ? WHERE run_id = ?",
                Timestamp.from(Instant.now().minus(Duration.ofMinutes(11))), run.runId());

        assertEquals(1, runs.recoverStale(Instant.now()));
        AgentRunService.RunView failed = runs.get(ALICE, run.runId());

        assertEquals(AgentRun.STATUS_FAILED, failed.status());
        assertEquals(AgentRun.OUTCOME_ERROR, failed.outcome());
        assertNotNull(failed.finishedAt());
        assertEquals("timeout", failed.steps().get(failed.steps().size() - 1)
                .path("phase").asText());
    }

    @Test
    void staleTimeoutKeepsEveryStepWhenBudgetOfBytesIsFull() {
        AgentRunService.RunView run = create(ALICE, incident().id());
        int accepted = fillStepsToByteLimit(run.runId());
        List<String> snapshot = runs.get(ALICE, run.runId()).steps().stream()
                .map(Object::toString).toList();
        assertEquals(accepted, snapshot.size());

        jdbc.update("UPDATE agent_runs SET created_at = ? WHERE run_id = ?",
                Timestamp.from(Instant.now().minus(Duration.ofMinutes(11))), run.runId());
        assertEquals(1, runs.recoverStale(Instant.now()));

        AgentRunService.RunView failed = runs.get(ALICE, run.runId());
        assertEquals(AgentRun.STATUS_FAILED, failed.status());
        assertEquals(AgentRun.OUTCOME_ERROR, failed.outcome());
        assertTrue(failed.steps().size() >= accepted, "超时收口只能追加，绝不能覆盖既有步骤");
        for (int i = 0; i < accepted; i++) {
            assertEquals(snapshot.get(i), failed.steps().get(i).toString(),
                    "第 " + (i + 1) + " 条历史步骤在超时收口后必须原样保留");
        }
        if (failed.steps().size() == accepted) {
            assertNotNull(failed.finishedAt(), "放不下 timeout 步骤时也必须留下 failed 终态");
        } else {
            assertEquals(accepted + 1, failed.steps().size());
            assertEquals("timeout",
                    failed.steps().get(failed.steps().size() - 1).path("phase").asText());
        }
    }

    @Test
    void launcherFailureMarksRunningFailedAndKeepsSteps() {
        AgentRunService.RunView run = create(ALICE, incident().id());
        runs.appendStep(ALICE, run.runId(), step("triage", "ask_ops", "answered", 0));

        runs.failRun("tenant-1", run.runId(), "编排器进程异常退出（exit 9），运行落 failed");
        AgentRunService.RunView failed = runs.get(ALICE, run.runId());

        assertEquals(AgentRun.STATUS_FAILED, failed.status());
        assertEquals(AgentRun.OUTCOME_ERROR, failed.outcome());
        assertNotNull(failed.finishedAt());
        assertEquals(2, failed.steps().size());
        assertEquals("triage", failed.steps().get(0).path("phase").asText());
        assertEquals("finish", failed.steps().get(1).path("phase").asText());
        assertEquals("error", failed.steps().get(1).path("outcome").asText());

        runs.failRun("tenant-1", run.runId(), "重复通知不得追加第二条终态");
        assertEquals(2, runs.get(ALICE, run.runId()).steps().size());
    }

    private int fillStepsToByteLimit(String runId) {
        int accepted = 0;
        boolean full = false;
        while (!full) {
            try {
                runs.appendStep(ALICE, runId, new AgentRunRequests.Step(
                        "report", "none", "done", "x".repeat(500), 0));
                accepted++;
            } catch (ResponseStatusException e) {
                assertEquals(HttpStatus.PAYLOAD_TOO_LARGE, e.getStatusCode());
                full = true;
            }
        }
        full = false;
        while (!full) {
            try {
                runs.appendStep(ALICE, runId, new AgentRunRequests.Step(
                        "report", "none", "done", "", 0));
                accepted++;
            } catch (ResponseStatusException e) {
                assertEquals(HttpStatus.PAYLOAD_TOO_LARGE, e.getStatusCode());
                full = true;
            }
        }
        return accepted;
    }

    @Test
    void retentionPurgesOnlyTerminalRuns() {
        AgentRunService.RunView done = create(ALICE, incident().id());
        runs.finish(ALICE, done.runId(), doneFinish());
        jdbc.update("UPDATE agent_runs SET created_at = ? WHERE run_id = ?",
                Timestamp.from(Instant.now().minus(Duration.ofDays(91))), done.runId());

        AgentRunService.RunView running = create(ALICE, incident().id());
        jdbc.update("UPDATE agent_runs SET created_at = ? WHERE run_id = ?",
                Timestamp.from(Instant.now().minus(Duration.ofDays(91))), running.runId());

        assertEquals(1, runs.cleanup(Instant.now()), "只清 90 天前的终态行");
        assertFalse(jdbc.queryForObject("SELECT COUNT(*) FROM agent_runs WHERE run_id = ?",
                Integer.class, done.runId()) > 0);
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM agent_runs WHERE run_id = ?",
                Integer.class, running.runId()), "running 不得被保留期清扫直接删除");
    }

    @Test
    void archiveLinksCaseIdBackToRun() {
        Incident inc = closedIncident();
        AgentRunService.RunView run = create(ALICE, inc.id());

        IncidentCaseService.Archived archived = cases.archive(ALICE, inc.id(), null, null, true);
        AgentRunService.RunView linked = runs.get(ALICE, run.runId());

        assertEquals(archived.caseId(), linked.caseId());
        assertTrue(auditCount("ok") >= 2);
    }

    @Test
    void invalidTraceAndLimitAreRejected() {
        Incident inc = incident();
        assertEquals(HttpStatus.BAD_REQUEST, status(() -> runs.create(ALICE, inc.id(),
                new AgentRunRequests.Create("short"), null)));
        assertEquals(HttpStatus.BAD_REQUEST, status(() -> runs.list(ALICE, inc.id(), "0")));
        assertEquals(HttpStatus.BAD_REQUEST, status(() -> runs.list(ALICE, inc.id(), "51")));
    }

    @Test
    void platformCanManageRuns() {
        Incident inc = incident();
        AgentRunService.RunView run = runs.create(PLATFORM, inc.id(),
                new AgentRunRequests.Create("agent-platform1"), null);
        assertEquals(AgentRun.STATUS_RUNNING, run.status());
        assertDoesNotThrow(() -> runs.get(BOB, run.runId()), "同租户 authLevel>=1 可读");
    }

    // ---- B14-OS / ADR-0056：结果落账、门槛、脱敏、遮蔽 ----

    @Test
    void finishStoresResultJsonInSameUpdateAndExposesIt() {
        Incident inc = incident();
        AgentRunService.RunView run = create(ALICE, inc.id());
        AgentRunService.RunView done = runs.finish(ALICE, run.runId(), doneFinish());

        assertNotNull(done.result());
        assertEquals("连接池耗尽", done.result().path("answer").asText());
        assertEquals(1, done.result().path("refs").size());
        assertEquals("payment-service", done.result().path("refs").get(0).path("service").asText());
        assertEquals(1, done.result().path("actions").size());
        assertEquals("agent-testtrace1", done.result().path("trace").asText());
        assertNotNull(done.result().path("finished_at").asText());
        String raw = jdbc.queryForObject("SELECT result_json FROM agent_runs WHERE run_id = ?",
                String.class, run.runId());
        assertNotNull(raw, "result_json 必须与 status 在同一 UPDATE 落账");
        assertEquals("done", jdbc.queryForObject(
                "SELECT status FROM agent_runs WHERE run_id = ?", String.class, run.runId()));
        assertTrue(audit.recentSince(0, 500).events().stream().anyMatch(e ->
                "agent".equals(e.get("action")) && "done".equals(e.get("outcome"))
                        && String.valueOf(e.get("detail")).contains("result=present")));
    }

    @Test
    void doneRequiresNonEmptyAnswerAndRefs() {
        Incident inc = incident();
        AgentRunService.RunView run = create(ALICE, inc.id());
        assertEquals(HttpStatus.BAD_REQUEST, status(() -> runs.finish(ALICE, run.runId(),
                new AgentRunRequests.Finish("done", "diagnosed", "", List.of(), null, null))));
        assertEquals(HttpStatus.BAD_REQUEST, status(() -> runs.finish(ALICE, run.runId(),
                new AgentRunRequests.Finish("done", "diagnosed", "有答案", null, null, null))));
        assertEquals(AgentRun.STATUS_RUNNING, runs.get(ALICE, run.runId()).status(),
                "被拒的 done 不得改变行状态");
        assertNull(jdbc.queryForObject("SELECT result_json FROM agent_runs WHERE run_id = ?",
                String.class, run.runId()));
    }

    @Test
    void escalatedAndFailedMayCarryPartialResultButNeverDone() {
        Incident inc = incident();
        AgentRunService.RunView a = create(ALICE, inc.id());
        AgentRunService.RunView esc = runs.finish(ALICE, a.runId(),
                new AgentRunRequests.Finish("escalated", "escalated", "部分答案",
                        List.of(new AgentRunRequests.Ref("ops/x#c1", "payment-service",
                                "chunk-1", null, null, null, null, "fresh", null)),
                        null, null));
        assertEquals(AgentRun.STATUS_ESCALATED, esc.status());
        assertNotNull(esc.result(), "部分结果可以落账，但状态不得是 done");
        assertEquals("部分答案", esc.result().path("answer").asText());

        AgentRunService.RunView b = create(ALICE, inc.id());
        AgentRunService.RunView failed = runs.finish(ALICE, b.runId(),
                new AgentRunRequests.Finish("failed", "error"));
        assertEquals(AgentRun.STATUS_FAILED, failed.status());
        assertNull(failed.result(), "无结论的 failed 结果字段为 null");
    }

    @Test
    void resultOverSizeLimitIsRejectedWithoutChangingRow() {
        Incident inc = incident();
        AgentRunService.RunView run = create(ALICE, inc.id());
        String huge = "x".repeat(AgentRunService.MAX_ANSWER_BYTES + 1);
        AgentRunRequests.Finish req = new AgentRunRequests.Finish("done", "diagnosed", huge,
                List.of(new AgentRunRequests.Ref("ops/x#c1", "payment-service",
                        "chunk-1", null, null, null, null, "fresh", null)), null, null);
        assertEquals(HttpStatus.BAD_REQUEST, status(() -> runs.finish(ALICE, run.runId(), req)),
                "answer 32KB 上限按字段级 400 拒绝");
        AgentRunRequests.Finish tooManyRefs = new AgentRunRequests.Finish("done", "diagnosed", "ok",
                java.util.stream.IntStream.range(0, 51).mapToObj(i ->
                        new AgentRunRequests.Ref("ops/x#c" + i, "payment-service", null, null,
                                null, null, null, "fresh", null)).toList(), null, null);
        assertEquals(HttpStatus.BAD_REQUEST, status(() -> runs.finish(ALICE, run.runId(), tooManyRefs)));
        assertEquals(AgentRun.STATUS_RUNNING, runs.get(ALICE, run.runId()).status());
    }

    /** AC3：`refs:[null]` / `actions:[null]` 是畸形请求，服务端必须显式 400，不能跳过。 */
    @Test
    void nullRefsOrActionsCannotBypassDoneGate() {
        Incident inc = incident();
        AgentRunService.RunView run = create(ALICE, inc.id());
        AgentRunRequests.Ref goodRef = new AgentRunRequests.Ref("ops/x#c1", "payment-service",
                "chunk-1", null, null, null, null, "fresh", null);

        assertEquals(HttpStatus.BAD_REQUEST, status(() -> runs.finish(ALICE, run.runId(),
                new AgentRunRequests.Finish("done", "diagnosed", "有答案",
                        java.util.Arrays.asList((AgentRunRequests.Ref) null), null, null))),
                "refs 只有 null 项时不得算作非空 refs");
        assertEquals(HttpStatus.BAD_REQUEST, status(() -> runs.finish(ALICE, run.runId(),
                new AgentRunRequests.Finish("done", "diagnosed", "有答案",
                        java.util.Arrays.asList(goodRef, null), null, null))),
                "refs 混入 null 项必须显式 400，不能跳过后退化成更少的 refs");
        assertEquals(HttpStatus.BAD_REQUEST, status(() -> runs.finish(ALICE, run.runId(),
                new AgentRunRequests.Finish("done", "diagnosed", "有答案", List.of(goodRef),
                        java.util.Arrays.asList((AgentRunRequests.Action) null), null))),
                "actions 混入 null 项同样必须 400");

        assertRowUnchanged(run.runId());
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM agent_runs WHERE status = 'done'", Integer.class),
                "不得留下 done + 空 refs 行");
    }

    /** AC3：总量 >64KB 必须 413 且行不变（不是只靠端点层 mock 抛异常）。 */
    @Test
    void resultOver64KbTotalIsRejectedWith413AndRowUnchanged() {
        AgentRunService.RunView run = create(ALICE, incident().id());
        String answer = "a".repeat(AgentRunService.MAX_ANSWER_BYTES);  // 字段级合法（=32KB）
        AgentRunRequests.Ref bigRef = new AgentRunRequests.Ref(
                "b".repeat(20_000), "c".repeat(12_000), null, null, null, null, null,
                "fresh", null);  // 序列化后 ≈32KB，仍低于 refs 上限
        AgentRunRequests.Finish req = new AgentRunRequests.Finish("done", "diagnosed", answer,
                List.of(bigRef),
                List.of(new AgentRunRequests.Action("查看", "d".repeat(2_000))), null);

        assertEquals(413, status(() -> runs.finish(ALICE, run.runId(), req)).value(),
                "answer+refs+actions 总量超过 64KB 必须 413，不得截断写入");
        assertRowUnchanged(run.runId());
    }

    /** AC3：refs 序列化后 >32KB → 400 且行不变。 */
    @Test
    void refsOver32KbIsRejectedWith400AndRowUnchanged() {
        AgentRunService.RunView run = create(ALICE, incident().id());
        AgentRunRequests.Ref big = new AgentRunRequests.Ref("b".repeat(33_000),
                "payment-service", null, null, null, null, null, "fresh", null);
        assertEquals(HttpStatus.BAD_REQUEST, status(() -> runs.finish(ALICE, run.runId(),
                new AgentRunRequests.Finish("done", "diagnosed", "ok", List.of(big), null, null))),
                "refs 总字节超过 32KB 必须 400");
        assertRowUnchanged(run.runId());
    }

    /** AC3：actions >20 项 → 400 且行不变。 */
    @Test
    void actionsOver20AreRejectedWith400AndRowUnchanged() {
        AgentRunService.RunView run = create(ALICE, incident().id());
        List<AgentRunRequests.Action> tooMany = java.util.stream.IntStream.range(0, 21)
                .mapToObj(i -> new AgentRunRequests.Action("步骤" + i, "kubectl get pods"))
                .toList();
        assertEquals(HttpStatus.BAD_REQUEST, status(() -> runs.finish(ALICE, run.runId(),
                new AgentRunRequests.Finish("done", "diagnosed", "ok",
                        List.of(new AgentRunRequests.Ref("ops/x#c1", "payment-service", null, null,
                                null, null, null, "fresh", null)), tooMany, null))),
                "actions 超过 20 项必须 400");
        assertRowUnchanged(run.runId());
    }

    /** AC4：非触发人（BOB）对 step/finish/handoff 全部 403，且每次留 forbidden 审计。 */
    @Test
    void nonOwnerAdvanceAttemptsAreForbiddenAndAudited() {
        AgentRunService.RunView run = create(ALICE, incident().id());
        long before = auditCount("forbidden");

        assertEquals(HttpStatus.FORBIDDEN, status(() -> runs.appendStep(BOB, run.runId(),
                step("followup", "ask_ops", "answered", 1))));
        assertEquals(HttpStatus.FORBIDDEN, status(() -> runs.finish(BOB, run.runId(), doneFinish())));
        assertEquals(HttpStatus.FORBIDDEN, status(() -> runs.handoff(BOB, run.runId(),
                new AgentRunRequests.Handoff("越权接管"))));

        assertEquals(before + 3, auditCount("forbidden"),
                "step/finish/handoff 每次越权都必须留 forbidden 审计");
        assertEquals(AgentRun.STATUS_RUNNING, runs.get(ALICE, run.runId()).status(),
                "越权尝试不得改变运行状态");
        assertNull(jdbc.queryForObject("SELECT result_json FROM agent_runs WHERE run_id = ?",
                String.class, run.runId()), "越权尝试不得写入结果");
    }

    private void assertRowUnchanged(String runId) {
        assertEquals(AgentRun.STATUS_RUNNING, jdbc.queryForObject(
                "SELECT status FROM agent_runs WHERE run_id = ?", String.class, runId),
                "被拒的结果不得改变行状态");
        assertNull(jdbc.queryForObject("SELECT result_json FROM agent_runs WHERE run_id = ?",
                String.class, runId), "被拒的结果不得写入 result_json");
    }

    @Test
    void resultIsRedactedBeforePersist() {
        Incident inc = incident();
        AgentRunService.RunView run = create(ALICE, inc.id());
        String jwt = "eyJ" + "hbGciOiJIUzI1NiJ9.eyJzdWIiOiJhIn0.signature123456";
        String secretAnswer = "token " + jwt
                + " password=super-secret-123 Authorization: Bearer abcdefghijklmnopqrst"
                + " 手机号 13812345678";
        AgentRunService.RunView done = runs.finish(ALICE, run.runId(),
                new AgentRunRequests.Finish("done", "diagnosed", secretAnswer,
                        List.of(new AgentRunRequests.Ref("ops/x#c1", "payment-service",
                                "chunk-1", null, null, null, null, "fresh", null)),
                        List.of(new AgentRunRequests.Action("查看", "cmd password=hunter2")), null));
        String raw = jdbc.queryForObject("SELECT result_json FROM agent_runs WHERE run_id = ?",
                String.class, run.runId());
        assertNotNull(raw);
        assertFalse(raw.contains("eyJhbGciOiJIUzI1NiJ9"), "JWT 不得落账");
        assertFalse(raw.contains("hunter2"), "口令不得落账");
        assertFalse(raw.contains("super-secret-123"), "口令值不得落账");
        assertFalse(raw.contains("Bearer abcdefghijklmnopqrst"), "Authorization 值不得落账");
        assertFalse(raw.contains("13812345678"), "完整手机号不得落账");
        assertFalse(raw.contains("hunter2"), "命令里的口令也不得落账");
        assertTrue(done.result().path("answer").asText().contains("***"));
    }

    @Test
    void resultIsOwnerMaskedOnGetButVisibleToCreatorAndPlatform() {
        Incident inc = incident();
        AgentRunService.RunView run = create(ALICE, inc.id());
        runs.finish(ALICE, run.runId(), doneFinish());

        assertNotNull(runs.get(ALICE, run.runId()).result(), "触发人可读 result");
        assertNotNull(runs.get(PLATFORM, run.runId()).result(), "平台管理员可读 result");
        // BOB 是同租户已认证读者：可读运行元数据，但 result 被遮蔽。
        AgentRunService.RunView asBob = runs.get(BOB, run.runId());
        assertEquals(AgentRun.STATUS_DONE, asBob.status());
        assertNull(asBob.result(), "非触发人/owner/platform 的读者 result=null");
        assertEquals(HttpStatus.NOT_FOUND, status(() -> runs.get(ACME, run.runId())),
                "跨租户 runId 必须是 404");
    }
}
