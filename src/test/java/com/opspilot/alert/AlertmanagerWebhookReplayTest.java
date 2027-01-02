package com.opspilot.alert;

import com.opspilot.cache.L1CacheService;
import com.opspilot.cache.L2SemanticCacheService;
import com.opspilot.llm.LlmClient;
import com.opspilot.llm.EmbeddingClient;
import com.opspilot.metrics.AuditService;
import com.opspilot.resilience.DegradationState;
import com.opspilot.resilience.AdmissionGate;
import com.opspilot.resilience.QuotaService;
import com.opspilot.retrieval.HybridSearchService;
import com.opspilot.retrieval.LegTimings;
import com.opspilot.retrieval.ScoredChunk;
import com.opspilot.retrieval.SearchOutcome;
import com.opspilot.store.KvStore;
import com.opspilot.storm.FingerprintService;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * OS-ALERT-1 回放集（ADR-0058）：用真实 Alertmanager 格式样本驱动网关原生 webhook，
 * 覆盖同 fingerprint 收敛、resolved 关闭/幂等/未知、脏字段不崩、多组多告警摊平、
 * 未授权零写入，以及 LLM/RAG 不可用时告警落库未诊断 + 恢复后回填 diagnosed。
 *
 * <p>推理不可用通过 @MockitoBean LlmClient / HybridSearchService 注入桩，走真实
 * ChatOrchestrator（准入/配额/收敛/检索→LLM 管线/审计/诊断状态回填）。
 */
@SpringBootTest(properties = {
        "opspilot.storage.mode=memory", "opspilot.dashscope.mode=mock",
        "opspilot.probes.enabled=false",
        "spring.datasource.url=jdbc:h2:mem:alertmanagerwebhook;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa", "spring.datasource.password=",
        "opspilot.alert.retention-days=30", "opspilot.alert.max-per-tenant=500",
        "opspilot.alert.webhook.token=test-webhook-token",
        "opspilot.alert.webhook.tenant=tenant-am",
        "opspilot.alert.webhook.subject=am-webhook",
        "opspilot.alert.webhook.auth-level=3",
        "opspilot.degrade.llm-failure-threshold=1000",
        "opspilot.degrade.llm-open-seconds=1",
        "opspilot.admission.tenant-permits=32"})
class AlertmanagerWebhookReplayTest {

    private static final String TENANT = "tenant-am";
    private static final String SUBJECT = "am-webhook";
    private static final String TOKEN = "Bearer test-webhook-token";
    private static final String ALERT_ID = "am-a1b2c3d4e5f60718";
    private static final LegTimings LEGS = new LegTimings(1, 1, 1, 1);

    @DynamicPropertySource
    static void jwtSecret(DynamicPropertyRegistry r) {
        r.add("JWT_SECRET", () -> "alertmanagerwebhook".repeat(3));
    }

    @Autowired AlertmanagerWebhookController controller;
    @Autowired AlertIntakeStore store;
    @Autowired AlertIntakeService intake;
    @Autowired AlertmanagerPayloadParser parser;
    @Autowired L1CacheService l1;
    @Autowired L2SemanticCacheService l2;
    @Autowired EmbeddingClient embedding;
    @Autowired DegradationState degrade;
    @Autowired JdbcTemplate jdbc;
    @Autowired FingerprintService fingerprint;
    @Autowired AdmissionGate admission;
    @Autowired QuotaService quota;
    @Autowired KvStore kv;

    @MockitoBean HybridSearchService search;
    @MockitoBean LlmClient llm;
    @MockitoBean AuditService audit;

    @BeforeEach
    void resetState() throws InterruptedException {
        awaitAdmissionIdle();
        store.deleteOlderThan(Instant.now().plus(1, ChronoUnit.HOURS));
        l1.flush();
        l2.flush();
        kv.delete("quota:" + SUBJECT + ":" + java.time.LocalDate.now());
        degrade.manualClear();
        clearInvocations(audit);
        when(search.search(anyString(), anyString(), anyInt(), anyString())).thenReturn(outcome());
        doAnswer(inv -> {
            @SuppressWarnings("unchecked")
            Consumer<String> onToken = inv.getArgument(1);
            onToken.accept("诊断答案");
            return "诊断答案";
        }).when(llm).streamChat(any(), any());
    }

    // ---------- AC-3 同 fingerprint 收敛 ----------

    @Test
    void duplicateFiringWithSameFingerprintConvergesToOneRow() throws Exception {
        var first = post("duplicate-firing-01.json");
        assertEquals(HttpStatus.OK, first.getStatusCode());
        assertEquals(1, first.getBody().get("firing"));
        assertEquals(1, first.getBody().get("diagnosisSubmitted"));
        assertEquals(0, first.getBody().get("derivedFingerprint"));
        assertEquals(false, first.getBody().get("degraded"), "完整正常 payload 不得误标降级");

        AlertIntake row1 = store.find(TENANT, ALERT_ID).orElseThrow();
        assertEquals(1, row1.seenCount());
        assertEquals("firing", row1.alertStatus());
        assertEquals("undiagnosed", row1.diagnosisStatus(), "先落库时必须是未诊断");
        Instant firstSeen = row1.firstSeen();
        awaitDiagnosis(TENANT, ALERT_ID, "diagnosed");

        var second = post("duplicate-firing-02.json");
        assertEquals(HttpStatus.OK, second.getStatusCode());
        AlertIntake row2 = store.find(TENANT, ALERT_ID).orElseThrow();
        assertEquals(2, row2.seenCount(), "同 fingerprint 重复投递只递增 seen_count，不新建行");
        assertEquals(firstSeen, row2.firstSeen());
        assertTrue(row2.summary().contains("480"), "可变字段按最新投递刷新");
        assertEquals(1, countRows(TENANT), "台账只有一行");
        assertEquals(0, countRows("tenant-evil"), "payload 的 tenant label 不能决定租户");
        assertTrue(store.find("tenant-evil", ALERT_ID).isEmpty());
        awaitDiagnosis(TENANT, ALERT_ID, "diagnosed");

        // 收敛键仍是既有 FingerprintService.identity(alertId)，不是新造哈希
        verify(audit, timeout(5_000).atLeastOnce()).log(any(), eq("chat"), eq("alertmanager-webhook"), eq("alert"),
                anyString(), eq(fingerprint.identity(ALERT_ID)), anyString(), anyString(), anyBoolean(),
                anyInt(), anyLong(), any(), any(), any(), any(), any(), any());
    }

    // ---------- AC-4 resolved 关闭 / 幂等 / 未知 / 重开 ----------

    @Test
    void resolvedClosesExistingRowIsIdempotentAndUnknownResolvedInsertsNothing() throws Exception {
        post("duplicate-firing-01.json");
        awaitDiagnosis(TENANT, ALERT_ID, "diagnosed");
        Instant beforeResolve = store.find(TENANT, ALERT_ID).orElseThrow().lastSeen();

        var resolved = post("resolved.json");   // 逐条 status 缺席，回退组级 resolved
        assertEquals(HttpStatus.OK, resolved.getStatusCode());
        assertEquals(1, resolved.getBody().get("resolved"));
        assertEquals("resolved", firstResult(resolved).get("outcome"));
        AlertIntake closed = store.find(TENANT, ALERT_ID).orElseThrow();
        assertEquals("resolved", closed.alertStatus());
        assertEquals(1, closed.seenCount(), "resolved 不增加 seen_count");
        assertFalse(closed.lastSeen().isBefore(beforeResolve));
        Instant resolvedAt = closed.lastSeen();

        var again = post("resolved.json");
        assertEquals("already_resolved", firstResult(again).get("outcome"));
        AlertIntake againRow = store.find(TENANT, ALERT_ID).orElseThrow();
        assertEquals(1, againRow.seenCount());
        assertEquals(resolvedAt, againRow.lastSeen(), "重复 resolved 幂等：不刷新 last_seen");

        var explicit = post("resolved-explicit.json");   // 逐条 resolved 优先于组级 firing
        assertEquals("already_resolved", firstResult(explicit).get("outcome"));
        assertEquals(1, store.find(TENANT, ALERT_ID).orElseThrow().seenCount());

        var unknown = post("resolved-unknown.json");
        assertEquals("unknown", firstResult(unknown).get("outcome"));
        assertTrue(store.find(TENANT, "am-ffffffffffffffff").isEmpty(),
                "未知 resolved 零插入，不得新建未诊断脏行");
        assertEquals(1, countRows(TENANT));

        // resolved 后再 firing：重开同一行并重新诊断
        var reopen = post("duplicate-firing-01.json");
        assertEquals(HttpStatus.OK, reopen.getStatusCode());
        AlertIntake reopened = awaitDiagnosis(TENANT, ALERT_ID, "diagnosed");
        assertEquals("firing", reopened.alertStatus());
        assertEquals(2, reopened.seenCount());
    }

    // ---------- AC-5 脏字段 / 空数组 / 畸形根 ----------

    @Test
    void dirtyMissingAndOversizedFieldsDoNotCrash() throws Exception {
        var dirty = post("dirty-missing.json");
        assertEquals(HttpStatus.OK, dirty.getStatusCode());
        Map<String, Object> body = dirty.getBody();
        assertEquals(5, body.get("processed"));
        assertEquals(3, body.get("firing"));
        assertEquals(2, body.get("skipped"), "非对象元素 + 未知状态");
        assertEquals(true, body.get("degraded"));
        assertEquals(3, body.get("derivedFingerprint"));
        assertEquals(3, results(dirty).size());
        assertEquals(3, countRows(TENANT));
        assertEquals(0, countRows("tenant-evil"), "payload tenant label 不生效");
        assertTrue(store.find(TENANT, "am-bbbbbbbbbbbbbbbb").isEmpty(),
                "未知状态跳过，不猜成 firing");

        String firstId = String.valueOf(results(dirty).get(0).get("alertId"));
        AlertIntake longRow = store.find(TENANT, firstId).orElseThrow();
        assertEquals(200, longRow.summary().length(), "超长 summary 按既有列宽截断");
        assertEquals("firing", longRow.alertStatus());
        assertTrue(store.find(TENANT, "am-unlabeled").isPresent(),
                "labels 类型异常降级到确定性 unlabeled 桶");
        assertEquals(1, store.find(TENANT, "am-unlabeled").orElseThrow().seenCount());

        var empty = post("empty-alerts.json");
        assertEquals(HttpStatus.OK, empty.getStatusCode());
        assertEquals(0, empty.getBody().get("processed"));
        assertEquals(0, empty.getBody().get("firing"));
        assertEquals(List.of(), empty.getBody().get("results"));
        assertEquals(3, countRows(TENANT), "空数组零写入");

        var malformed = postRaw("{\"status\":\"firing\"}");
        assertEquals(HttpStatus.BAD_REQUEST, malformed.getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST, postRaw("not-json").getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST, postRaw("{\"alerts\":{}}").getStatusCode());
        assertEquals(3, countRows(TENANT), "畸形请求零写入且不 5xx");
        for (Map<String, Object> result : results(dirty)) {
            awaitDiagnosis(TENANT, String.valueOf(result.get("alertId")), "diagnosed");
        }
    }

    // ---------- 多告警组 / 多组摊平 ----------

    @Test
    void multiAlertGroupsAreFlattenedAndShareGroupTraceId() throws Exception {
        var mixed = post("multi-alert-mixed.json");
        assertEquals(HttpStatus.OK, mixed.getStatusCode());
        assertEquals(3, mixed.getBody().get("processed"));
        assertEquals(2, mixed.getBody().get("firing"));
        assertEquals(1, mixed.getBody().get("resolved"));
        assertEquals(0, mixed.getBody().get("skipped"));
        assertEquals(false, mixed.getBody().get("degraded"));

        AlertIntake a = store.find(TENANT, "am-1111111111111111").orElseThrow();
        AlertIntake b = store.find(TENANT, "am-2222222222222222").orElseThrow();
        assertTrue(store.find(TENANT, "am-3333333333333333").isEmpty());
        assertEquals("firing", a.alertStatus(), "逐条 status 缺席回退组级 firing");
        assertTrue(a.traceId().matches("am-[0-9a-f]{32}"));
        assertEquals(a.traceId(), b.traceId(), "同组告警共用上游分组关联键");

        var second = post("multi-group-second.json");
        assertEquals(HttpStatus.OK, second.getStatusCode());
        AlertIntake c = store.find(TENANT, "am-4444444444444444").orElseThrow();
        assertNotEquals(a.traceId(), c.traceId(), "不同 groupKey 是不同事故关联");
        assertEquals(3, countRows(TENANT));
        awaitDiagnosis(TENANT, "am-1111111111111111", "diagnosed");
        awaitDiagnosis(TENANT, "am-2222222222222222", "diagnosed");
        awaitDiagnosis(TENANT, "am-4444444444444444", "diagnosed");
    }

    // ---------- AC-2 鉴权 / 租户 ----------

    @Test
    void unauthorizedRequestsNeverWriteAndPayloadTenantIsIgnored() throws Exception {
        var noToken = post("duplicate-firing-01.json", null);
        assertEquals(HttpStatus.UNAUTHORIZED, noToken.getStatusCode());
        var wrongToken = post("duplicate-firing-01.json", "Bearer wrong-token");
        assertEquals(HttpStatus.UNAUTHORIZED, wrongToken.getStatusCode());
        assertEquals(0, countRows(TENANT), "未授权请求零写入");
        verify(audit, times(2)).logAuthDenied(anyString(), anyString(), anyString(), anyString());

        MockHttpServletRequest req = new MockHttpServletRequest("POST",
                AlertmanagerWebhookController.PATH);
        req.setQueryString("tenant=tenant-evil");
        var ok = controller.receive(TOKEN, read("duplicate-firing-02.json"), req);
        assertEquals(HttpStatus.OK, ok.getStatusCode());
        assertTrue(store.find(TENANT, ALERT_ID).isPresent());
        assertEquals(0, countRows("tenant-evil"), "query/header/payload 都不能指定租户");
        awaitDiagnosis(TENANT, ALERT_ID, "diagnosed");
    }

    // ---------- AC-6 降级直通：准入/配额拒绝 ----------

    @Test
    void admissionRejectionKeepsAlertStoredUndiagnosedAndReturns200() throws Exception {
        java.util.List<AdmissionGate.Permit> held = new java.util.ArrayList<>();
        try {
            AdmissionGate.Permit permit;
            while ((permit = admission.tryAcquire(TENANT)) != null) held.add(permit);
            assertFalse(held.isEmpty(), "准入测试必须先占满本租户许可");

            var resp = postRaw(firingPayload("7777777777777777", "准入拒绝告警"));
            assertEquals(HttpStatus.OK, resp.getStatusCode(), "准入拒绝不得让 webhook 5xx");
            assertEquals(1, resp.getBody().get("firing"));
            assertEquals(0, resp.getBody().get("diagnosisSubmitted"));
            assertEquals("accepted_undiagnosed", firstResult(resp).get("outcome"));
            AlertIntake row = store.find(TENANT, "am-7777777777777777").orElseThrow();
            assertEquals("firing", row.alertStatus());
            assertEquals("undiagnosed", row.diagnosisStatus(), "准入拒绝必须保留告警并标记未诊断");
            assertEquals(1, row.seenCount());
        } finally {
            held.forEach(AdmissionGate.Permit::release);
        }
    }

    @Test
    void quotaExhaustionKeepsAlertStoredUndiagnosedAndReleasesPermit() throws Exception {
        for (int i = 0; i < quota.dailyLimit(); i++) quota.checkAndConsume(SUBJECT);
        try {
            var resp = postRaw(firingPayload("8888888888888888", "配额耗尽告警"));
            assertEquals(HttpStatus.OK, resp.getStatusCode(), "配额 429 不得让 webhook 5xx");
            assertEquals(1, resp.getBody().get("firing"));
            assertEquals(0, resp.getBody().get("diagnosisSubmitted"));
            assertEquals("accepted_undiagnosed", firstResult(resp).get("outcome"));
            AlertIntake row = store.find(TENANT, "am-8888888888888888").orElseThrow();
            assertEquals("firing", row.alertStatus());
            assertEquals("undiagnosed", row.diagnosisStatus(), "配额 429 后告警仍落库且未诊断");
            assertEquals(1, row.seenCount());
            assertEquals(32, admission.availableGlobalPermits(), "precheck 429 后许可必须归还不泄漏");
            assertEquals(32, admission.availableTenantPermits(TENANT));
        } finally {
            kv.delete("quota:" + SUBJECT + ":" + java.time.LocalDate.now());
        }
    }

    // ---------- AC-6 推理不可用直通 + 恢复 ----------

    @Test
    void llmUnavailableKeepsAlertStoredUndiagnosedThenRecoveryMarksDiagnosed() throws Exception {
        doThrow(new LlmClient.LlmHttpException(503)).when(llm).streamChat(any(), any());

        var first = post("duplicate-firing-01.json");
        assertEquals(HttpStatus.OK, first.getStatusCode(), "推理不可用不得让 webhook 5xx");
        assertEquals(1, first.getBody().get("firing"));
        assertEquals(1, first.getBody().get("diagnosisSubmitted"));
        AlertIntake row = store.find(TENANT, ALERT_ID).orElseThrow();
        assertEquals("firing", row.alertStatus());
        assertEquals("undiagnosed", row.diagnosisStatus(), "告警先落库且明确未诊断");
        assertEquals(1, row.seenCount());

        verify(audit, timeout(5_000)).logChatFailed(any(), eq("alertmanager-webhook"), eq("alert"),
                anyString(), any(), any(), anyString());
        AlertIntake afterFailure = store.find(TENANT, ALERT_ID).orElseThrow();
        assertEquals(1, afterFailure.seenCount(), "失败不丢告警、不新增行");
        assertEquals("undiagnosed", afterFailure.diagnosisStatus(), "不能把失败假装成已诊断");

        // 恢复后重复 firing 投递 → 同一行走既有诊断链路并回填 diagnosed
        doAnswer(inv -> {
            @SuppressWarnings("unchecked")
            Consumer<String> onToken = inv.getArgument(1);
            onToken.accept("恢复后的诊断答案");
            return "恢复后的诊断答案";
        }).when(llm).streamChat(any(), any());
        var recovered = post("duplicate-firing-01.json");
        assertEquals(HttpStatus.OK, recovered.getStatusCode());
        AlertIntake diagnosed = awaitDiagnosis(TENANT, ALERT_ID, "diagnosed");
        assertEquals("firing", diagnosed.alertStatus());
        assertEquals(2, diagnosed.seenCount());
        assertEquals(1, countRows(TENANT));
    }

    @Test
    void ragUnavailableAlsoKeepsAlertStoredUndiagnosed() throws Exception {
        when(search.search(anyString(), anyString(), anyInt(), anyString()))
                .thenThrow(new RuntimeException("es/qdrant unavailable"));
        String raw = firingPayload("6666666666666666", "检索不可用告警");
        var resp = postRaw(raw);
        assertEquals(HttpStatus.OK, resp.getStatusCode());
        assertEquals(1, resp.getBody().get("firing"));
        verify(audit, timeout(5_000)).logChatFailed(any(), eq("alertmanager-webhook"), eq("alert"),
                anyString(), any(), any(), anyString());
        AlertIntake row = store.find(TENANT, "am-6666666666666666").orElseThrow();
        assertEquals("undiagnosed", row.diagnosisStatus());
        assertEquals("firing", row.alertStatus());
    }

    @Test
    void sopFallbackNeverPretendsDiagnosed() throws Exception {
        degrade.manualSet(DegradationState.Level.L2);
        try {
            var resp = postRaw(firingPayload("5555555555555555", "熔断 SOP 告警"));
            assertEquals(HttpStatus.OK, resp.getStatusCode());
            verify(audit, timeout(5_000)).log(any(), eq("chat"), eq("alertmanager-webhook"),
                    eq("alert"), anyString(), anyString(), anyString(), eq("sop_fallback"),
                    eq(false), anyInt(), anyLong(), any(), any(), any(), any());
            AlertIntake row = store.find(TENANT, "am-5555555555555555").orElseThrow();
            assertEquals("undiagnosed", row.diagnosisStatus(), "L2 SOP 兜底不是诊断结论");
        } finally {
            degrade.manualClear();
        }
    }

    // ---------- AC-5 缺失 labels/annotations 的可辨识降级（P1-2） ----------

    @Test
    void explicitFingerprintWithMissingLabelsOrAnnotationsDegradesWithout500() throws Exception {
        String missingLabels = """
                {"version":"4","groupKey":"g-missing-labels","status":"firing","alerts":[
                  {"status":"firing","annotations":{"summary":"缺 labels"},
                   "startsAt":"2026-12-30T07:00:00.000Z","fingerprint":"abababababababab"}]}
                """;
        String missingAnnotations = """
                {"version":"4","groupKey":"g-missing-annotations","status":"firing","alerts":[
                  {"status":"firing","labels":{"alertname":"NoAnn","job":"job-noann"},
                   "startsAt":"2026-12-30T07:01:00.000Z","fingerprint":"cdcdcdcdcdcdcdcd"}]}
                """;

        var a = postRaw(missingLabels);
        assertEquals(HttpStatus.OK, a.getStatusCode(), "显式 fingerprint 缺 labels 不得 500");
        assertEquals(true, a.getBody().get("degraded"), "缺 labels 必须可辨识降级");
        assertEquals(0, a.getBody().get("derivedFingerprint"));
        AlertIntake rowA = store.find(TENANT, "am-abababababababab").orElseThrow();
        assertEquals("", rowA.service(), "缺 labels 不得写脏值，落空串");
        assertEquals("缺 labels", rowA.summary());
        assertEquals("firing", rowA.alertStatus());

        var b = postRaw(missingAnnotations);
        assertEquals(HttpStatus.OK, b.getStatusCode(), "显式 fingerprint 缺 annotations 不得 500");
        assertEquals(true, b.getBody().get("degraded"), "缺 annotations 必须可辨识降级");
        assertEquals(0, b.getBody().get("derivedFingerprint"));
        AlertIntake rowB = store.find(TENANT, "am-cdcdcdcdcdcdcdcd").orElseThrow();
        assertEquals("NoAnn", rowB.summary(), "缺 annotations 时 query 回退到 alertname，不落脏值");
        assertEquals("job-noann", rowB.service());
        assertEquals("firing", rowB.alertStatus());

        awaitDiagnosis(TENANT, "am-abababababababab", "diagnosed");
        awaitDiagnosis(TENANT, "am-cdcdcdcdcdcdcdcd", "diagnosed");
    }

    // ---------- AC-4/AC-6 resolved→refire 独立新世代诊断（P1-3） ----------

    @Test
    void refireAfterResolvedStartsNewGenerationAndIgnoresStaleSuccess() throws Exception {
        CountDownLatch oldEntered = new CountDownLatch(1);
        CountDownLatch releaseOld = new CountDownLatch(1);
        CountDownLatch newEntered = new CountDownLatch(1);
        CountDownLatch releaseNew = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        doAnswer(inv -> {
            int call = calls.incrementAndGet();
            @SuppressWarnings("unchecked")
            Consumer<String> onToken = inv.getArgument(1);
            if (call == 1) {
                oldEntered.countDown();
                if (!releaseOld.await(15, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("old generation gate timeout");
                }
                onToken.accept("旧世代答案");
                return "旧世代答案";
            }
            newEntered.countDown();
            if (!releaseNew.await(15, TimeUnit.SECONDS)) {
                throw new IllegalStateException("new generation gate timeout");
            }
            onToken.accept("新世代答案");
            return "新世代答案";
        }).when(llm).streamChat(any(), any());

        try {
            var first = post("duplicate-firing-01.json");
            assertEquals(HttpStatus.OK, first.getStatusCode());
            assertTrue(oldEntered.await(10, TimeUnit.SECONDS), "旧 firing 必须进入在途诊断 LLM");
            assertEquals("undiagnosed", store.find(TENANT, ALERT_ID).orElseThrow().diagnosisStatus());

            var resolved = post("resolved.json");
            assertEquals("resolved", firstResult(resolved).get("outcome"));

            var refire = post("duplicate-firing-01.json");
            assertEquals(HttpStatus.OK, refire.getStatusCode());
            assertEquals(1, refire.getBody().get("diagnosisSubmitted"));
            assertTrue(newEntered.await(10, TimeUnit.SECONDS),
                    "refire 必须独立发起新一轮诊断，不能复用旧世代 SingleFlight future");
            assertEquals(2, calls.get(), "旧世代与 refire 新世代各有一次真实 LLM 调用");
            AlertIntake reopened = store.find(TENANT, ALERT_ID).orElseThrow();
            assertEquals("firing", reopened.alertStatus());
            assertEquals(2, reopened.seenCount());
            assertEquals("undiagnosed", reopened.diagnosisStatus(), "新世代尚未完成时仍为未诊断");

            // 旧世代先成功：不得把 refire 的新世代行回填成 diagnosed
            releaseOld.countDown();
            verify(audit, timeout(5_000).times(1)).log(any(), eq("chat"),
                    eq("alertmanager-webhook"), eq("alert"), anyString(), anyString(), anyString(),
                    anyString(), eq(false), anyInt(), anyLong(), any(), any(), any(), any(), any(),
                    any());
            assertEquals("undiagnosed", store.find(TENANT, ALERT_ID).orElseThrow().diagnosisStatus(),
                    "旧世代成功答案不得回填到新世代");

            releaseNew.countDown();
            AlertIntake diagnosed = awaitDiagnosis(TENANT, ALERT_ID, "diagnosed");
            assertEquals("firing", diagnosed.alertStatus());
            assertEquals(2, diagnosed.seenCount());
            assertEquals(2, calls.get());
        } finally {
            releaseOld.countDown();
            releaseNew.countDown();
        }
    }

    @Test
    void refireAfterResolvedStartsNewGenerationWhenOldGenerationFails() throws Exception {
        CountDownLatch oldEntered = new CountDownLatch(1);
        CountDownLatch releaseOld = new CountDownLatch(1);
        CountDownLatch newEntered = new CountDownLatch(1);
        CountDownLatch releaseNew = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        doAnswer(inv -> {
            int call = calls.incrementAndGet();
            @SuppressWarnings("unchecked")
            Consumer<String> onToken = inv.getArgument(1);
            if (call == 1) {
                oldEntered.countDown();
                if (!releaseOld.await(15, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("old generation gate timeout");
                }
                throw new LlmClient.LlmHttpException(503);
            }
            newEntered.countDown();
            if (!releaseNew.await(15, TimeUnit.SECONDS)) {
                throw new IllegalStateException("new generation gate timeout");
            }
            onToken.accept("新世代答案");
            return "新世代答案";
        }).when(llm).streamChat(any(), any());

        try {
            post("duplicate-firing-01.json");
            assertTrue(oldEntered.await(10, TimeUnit.SECONDS), "旧 firing 必须进入在途诊断 LLM");
            assertEquals("resolved", firstResult(post("resolved.json")).get("outcome"));

            var refire = post("duplicate-firing-01.json");
            assertEquals(HttpStatus.OK, refire.getStatusCode());
            assertEquals(1, refire.getBody().get("diagnosisSubmitted"));
            assertTrue(newEntered.await(10, TimeUnit.SECONDS),
                    "旧世代在途失败也不得阻断新世代独立诊断");
            assertEquals(2, calls.get(), "新世代必须真实发起自己的 LLM 调用");

            releaseOld.countDown();
            verify(audit, timeout(5_000)).logChatFailed(any(), eq("alertmanager-webhook"),
                    eq("alert"), anyString(), isNull(), any(), anyString());
            AlertIntake stillPending = store.find(TENANT, ALERT_ID).orElseThrow();
            assertEquals("firing", stillPending.alertStatus(), "旧世代失败不得丢新世代告警行");
            assertEquals("undiagnosed", stillPending.diagnosisStatus(),
                    "新世代尚未完成时，旧世代失败不得冒充本轮结论");

            releaseNew.countDown();
            AlertIntake diagnosed = awaitDiagnosis(TENANT, ALERT_ID, "diagnosed");
            assertEquals("firing", diagnosed.alertStatus());
            assertEquals(2, diagnosed.seenCount());
        } finally {
            releaseOld.countDown();
            releaseNew.countDown();
        }
    }

    @Test
    void refireAfterResolvedDoesNotReplayOldGenerationL1OrL2Cache() throws Exception {
        AtomicReference<String> answer = new AtomicReference<>("旧世代答案");
        AtomicInteger llmCalls = new AtomicInteger();
        doAnswer(inv -> {
            llmCalls.incrementAndGet();
            @SuppressWarnings("unchecked")
            Consumer<String> onToken = inv.getArgument(1);
            String text = answer.get();
            onToken.accept(text);
            return text;
        }).when(llm).streamChat(any(), any());

        String query = parser.parse(read("duplicate-firing-01.json")).alerts().get(0).query();
        String fp = fingerprint.identity(ALERT_ID);

        var first = post("duplicate-firing-01.json");
        assertEquals(HttpStatus.OK, first.getStatusCode());
        awaitDiagnosis(TENANT, ALERT_ID, "diagnosed");
        long oldGen = intake.activeDiagnosisGeneration(TENANT, ALERT_ID);
        assertTrue(oldGen > 0, "旧 firing 应有活动世代");
        String oldCacheFp = fp + ":gen=" + oldGen;
        String oldCached = l1.get(TENANT, 3, oldCacheFp);
        assertNotNull(oldCached, "旧世代成功答案应预热 L1");
        assertTrue(oldCached.contains("旧世代答案"));

        // webhook 告警世代按 P1-3 不改写共享 L2；这里直接预置旧世代 L2 成功答案，并放一份到
        // 无世代旧 L1 键（模拟修复前/其他路径已存在的旧缓存），验证 refire 新世代都不会命中。
        l2.store(query, embedding.embedOne(query), oldCached, 3, TENANT);
        L2SemanticCacheService.CacheHit seededL2 = awaitL2Hit(query);
        assertTrue(seededL2.payloadJson().contains("旧世代答案"));
        l1.put(TENANT, 3, fp, oldCached);

        clearInvocations(search, llm);
        llmCalls.set(0);
        answer.set("新世代答案");

        var resolved = post("resolved.json");
        assertEquals("resolved", firstResult(resolved).get("outcome"));
        assertEquals(0L, intake.activeDiagnosisGeneration(TENANT, ALERT_ID),
                "resolved 必须清掉旧世代");

        var refire = post("duplicate-firing-01.json");
        assertEquals(HttpStatus.OK, refire.getStatusCode());
        assertEquals(1, refire.getBody().get("diagnosisSubmitted"));
        AlertIntake diagnosed = awaitDiagnosis(TENANT, ALERT_ID, "diagnosed");
        assertEquals("firing", diagnosed.alertStatus());

        verify(search, timeout(5_000).times(1)).search(anyString(), eq(TENANT), eq(3), anyString());
        verify(llm, timeout(5_000).times(1)).streamChat(any(), any());
        assertEquals(1, llmCalls.get(), "refire 新世代必须真实进入检索/LLM，不得回放旧 L1/L2 缓存");

        long newGen = intake.activeDiagnosisGeneration(TENANT, ALERT_ID);
        assertTrue(newGen > oldGen, "refire 必须分配新世代");
        String newCached = l1.get(TENANT, 3, fp + ":gen=" + newGen);
        assertNotNull(newCached, "新世代答案应写入其独立 L1 键");
        assertTrue(newCached.contains("新世代答案"), "新世代 L1 必须是新答案");
        assertFalse(newCached.contains("旧世代答案"), "新世代不得回放旧世代 L1 答案");
        assertTrue(l1.get(TENANT, 3, oldCacheFp).contains("旧世代答案"), "旧世代 L1 条目不被覆盖");
        assertTrue(l1.get(TENANT, 3, fp).contains("旧世代答案"), "无世代旧 L1 键不得被新世代改写");
        assertTrue(awaitL2Hit(query).payloadJson().contains("旧世代答案"),
                "旧 L2 条目仍在，但新世代不得命中它");

        // 同世代顺序重复 firing 仍复用同世代 L1，不重复调用检索/LLM。
        clearInvocations(search, llm, audit);
        llmCalls.set(0);
        var duplicate = post("duplicate-firing-02.json");
        assertEquals(HttpStatus.OK, duplicate.getStatusCode());
        assertEquals(1, duplicate.getBody().get("diagnosisSubmitted"));
        verify(audit, timeout(5_000).atLeastOnce()).log(any(), eq("chat"),
                eq("alertmanager-webhook"), eq("alert"), anyString(), anyString(), eq("L1"),
                anyString(), eq(false), anyInt(), anyLong(), any(), any(), any(), any(), any(), any());
        AlertIntake dupRow = store.find(TENANT, ALERT_ID).orElseThrow();
        assertEquals(diagnosed.seenCount() + 1, dupRow.seenCount());
        assertEquals("firing", dupRow.alertStatus());
        assertEquals("diagnosed", dupRow.diagnosisStatus());
        verify(llm, times(0)).streamChat(any(), any());
        assertEquals(0, llmCalls.get(), "同世代重复 firing 不得重复调用 LLM");
    }

    private L2SemanticCacheService.CacheHit awaitL2Hit(String query) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            var hit = l2.lookup(query, TENANT, 3);
            if (hit != null) return hit;
            Thread.sleep(20);
        }
        fail("L2 旧世代答案未在 10s 内预热完成");
        return null;
    }

    // ---------- helpers ----------

    private ResponseEntity<Map<String, Object>> post(String fixture) throws Exception {
        return post(fixture, TOKEN);
    }

    private ResponseEntity<Map<String, Object>> post(String fixture, String authorization)
            throws Exception {
        return controller.receive(authorization, read(fixture),
                new MockHttpServletRequest("POST", AlertmanagerWebhookController.PATH));
    }

    private ResponseEntity<Map<String, Object>> postRaw(String raw) {
        return controller.receive(TOKEN, raw,
                new MockHttpServletRequest("POST", AlertmanagerWebhookController.PATH));
    }

    private static String read(String fixture) throws Exception {
        try (InputStream in = AlertmanagerWebhookReplayTest.class
                .getResourceAsStream("/alertmanager/replay/" + fixture)) {
            assertNotNull(in, "missing replay fixture: " + fixture);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String firingPayload(String fingerprint, String summary) {
        return """
                {"version":"4","groupKey":"{}/{alertname=\\"Inline\\"}","status":"firing",
                 "receiver":"opspilot-gateway","groupLabels":{},"commonLabels":{},
                 "commonAnnotations":{},"externalURL":"http://alertmanager:9093","alerts":[
                  {"status":"firing","labels":{"alertname":"Inline","job":"opspilot","env":"prod"},
                   "annotations":{"summary":"%s"},"startsAt":"2026-12-30T06:00:00.000Z",
                   "generatorURL":"http://prometheus:9090/graph","fingerprint":"%s"}]}
                """.formatted(summary, fingerprint);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> results(ResponseEntity<Map<String, Object>> r) {
        return (List<Map<String, Object>>) r.getBody().get("results");
    }

    private static Map<String, Object> firstResult(ResponseEntity<Map<String, Object>> r) {
        return results(r).get(0);
    }

    private int countRows(String tenant) {
        Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM alert_intake WHERE tenant = ?", Integer.class, tenant);
        return n == null ? 0 : n;
    }

    private AlertIntake awaitDiagnosis(String tenant, String alertId, String expected)
            throws InterruptedException {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(15);
        AlertIntake last = null;
        while (System.nanoTime() < deadline) {
            last = store.find(tenant, alertId).orElse(null);
            if (last != null && expected.equals(last.diagnosisStatus())) return last;
            Thread.sleep(25);
        }
        fail("diagnosis_status 未在 15s 内变为 " + expected + "：row=" + last);
        return last;
    }

    private void awaitAdmissionIdle() throws InterruptedException {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        while ((admission.availableGlobalPermits() < 32
                || admission.availableTenantPermits(TENANT) < 32)
                && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
    }

    private static SearchOutcome outcome() {
        ScoredChunk chunk = new ScoredChunk("chunk-am-1", "doc-am-1", "runbook",
                "数据库连接池耗尽：先确认连接数并回滚最近变更。", "runbooks/db", "opspilot",
                List.of("50012_DB_TIMEOUT"), 3, new ScoredChunk.Scores(1, 1, 1, 1));
        return new SearchOutcome(List.of(chunk), "hybrid", true, false, 1.0, 3, LEGS);
    }
}
