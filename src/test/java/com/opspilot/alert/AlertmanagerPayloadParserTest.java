package com.opspilot.alert;

import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.*;

/**
 * OS-ALERT-1 / ADR-0058 解析与身份映射锁：
 * - status 不参与身份（firing 与 resolved 同 alertId）；
 * - 显式 fingerprint 优先，缺失时 labels 字典序派生且忽略 tenant label；
 * - 脏字段/空数组不崩，未知状态跳过；畸形根 400 语义（MalformedPayloadException）。
 */
class AlertmanagerPayloadParserTest {

    private final AlertmanagerPayloadParser parser = new AlertmanagerPayloadParser(new ObjectMapper());

    @Test
    void fingerprintMapsToStableAlertIdAndStatusDoesNotSplitIdentity() {
        String firing = """
                {"version":"4","groupKey":"g1","status":"firing","receiver":"r","alerts":[
                  {"status":"firing","labels":{"alertname":"A","job":"j"},
                   "annotations":{"summary":"boom 1"},
                   "startsAt":"2026-12-30T01:00:00.000Z","fingerprint":"a1b2c3d4e5f60718"}]}
                """;
        String resolved = """
                {"version":"4","groupKey":"g1","status":"resolved","receiver":"r","alerts":[
                  {"status":"resolved","labels":{"alertname":"A","job":"j"},
                   "annotations":{"summary":"boom 2"},
                   "startsAt":"2026-12-30T01:00:00.000Z","fingerprint":"a1b2c3d4e5f60718"}]}
                """;
        var a = parser.parse(firing).alerts().get(0);
        var b = parser.parse(resolved).alerts().get(0);
        assertEquals("am-a1b2c3d4e5f60718", a.alertId());
        assertEquals(a.alertId(), b.alertId(), "firing/resolved 必须同 alertId 才能关闭");
        assertEquals("firing", a.status());
        assertEquals("resolved", b.status());
        assertFalse(a.derivedFingerprint());
        assertEquals(a.traceId(), b.traceId(), "同 groupKey+最早 startsAt → 同关联 trace_id");
        assertTrue(a.traceId().matches("am-[0-9a-f]{32}"));

        // 契约口径：清洗后非空且 ≤64 个 [A-Za-z0-9] 即合法；短 fingerprint 不因长度被拒。
        String shortFp = """
                {"status":"firing","alerts":[{"status":"firing","labels":{"alertname":"A"},
                  "fingerprint":" fp1 "}]}
                """;
        var shortAlert = parser.parse(shortFp).alerts().get(0);
        assertEquals("am-fp1", shortAlert.alertId());
        assertFalse(shortAlert.derivedFingerprint());

        // 超长或含非 [A-Za-z0-9] 字符的 fingerprint 视为非法 → 按 labels 派生降级。
        String overlong = "a".repeat(65);
        String badFp = """
                {"status":"firing","alerts":[
                  {"status":"firing","labels":{"alertname":"A"},"fingerprint":"%s"},
                  {"status":"firing","labels":{"alertname":"A"},"fingerprint":"fp-1"}]}
                """.formatted(overlong);
        var badParsed = parser.parse(badFp);
        assertTrue(badParsed.alerts().stream().allMatch(a2 -> a2.derivedFingerprint()));
        assertTrue(badParsed.alerts().stream().allMatch(a2 -> a2.alertId().matches("am-[0-9a-f]{32}")));
    }

    @Test
    void missingFingerprintDerivesFromLabelsIgnoringTenantLabel() {
        String withTenant = """
                {"status":"firing","alerts":[{"status":"firing",
                  "labels":{"alertname":"A","job":"j","tenant":"tenant-evil","env":"prod"},
                  "annotations":{"summary":"boom"}}]}
                """;
        String withoutTenant = """
                {"status":"firing","alerts":[{"status":"firing",
                  "labels":{"env":"prod","job":"j","alertname":"A"},
                  "annotations":{"summary":"different text"}}]}
                """;
        var a = parser.parse(withTenant).alerts().get(0);
        var b = parser.parse(withoutTenant).alerts().get(0);
        assertTrue(a.derivedFingerprint());
        assertTrue(a.alertId().matches("am-[0-9a-f]{32}"));
        assertEquals(a.alertId(), b.alertId(),
                "labels 字典序派生：顺序/文本/tenant label 不得改变身份");
    }

    @Test
    void dirtyFieldsDegradeWithoutThrowing() {
        String dirty = """
                {"version":"4","status":"firing","unknownTop":{"x":1},"alerts":[
                  {"labels":{"alertname":"DirtyA","job":"job-a","error_code":"50099_DIRTY","env":"prod"},
                   "annotations":{"summary":"%s"},"startsAt":"2026-12-30T03:00:00.000Z",
                   "unknownField":{"nested":true}},
                  {"status":"firing","labels":"not-an-object","annotations":42,
                   "fingerprint":12345,"startsAt":null},
                  "not-an-alert-object",
                  {"status":"paused","labels":{"alertname":"BadStatus"},
                   "fingerprint":"bbbbbbbbbbbbbbbb"},
                  {"status":"firing","labels":{"alertname":"WithTenant","job":"job-b","tenant":"tenant-evil"},
                   "annotations":{"description":"fallback desc"},"fingerprint":""}
                ]}
                """.formatted("超长摘要".repeat(80));
        var parsed = parser.parse(dirty);
        assertEquals(3, parsed.alerts().size(), "非对象和未知状态跳过，其余降级处理");
        assertEquals(2, parsed.skipped());
        assertTrue(parsed.degraded());
        assertEquals(3, parsed.alerts().stream().filter(a -> a.derivedFingerprint()).count());

        var a0 = parsed.alerts().get(0);
        assertTrue(a0.alertId().matches("am-[0-9a-f]{32}"));
        assertTrue(a0.query().length() <= 265, "summary 200 + error_code 64 + 空格");
        assertEquals("firing", a0.status(), "逐条 status 缺席回退组级 firing");

        var a1 = parsed.alerts().get(1);
        assertEquals("am-unlabeled", a1.alertId(), "labels 非对象 → 确定性降级桶");
        assertEquals("Alertmanager alert", a1.query());

        var a2 = parsed.alerts().get(2);
        assertEquals("job-b", a2.job());
        assertTrue(a2.query().startsWith("fallback desc"));
    }

    @Test
    void explicitAlertStatusWinsOverGroupStatus() {
        String payload = """
                {"status":"firing","alerts":[
                  {"status":"resolved","labels":{"alertname":"A"},"fingerprint":"1234567890abcdef"},
                  {"labels":{"alertname":"B"},"fingerprint":"1111111111111111"},
                  {"status":"paused","labels":{"alertname":"C"},"fingerprint":"2222222222222222"}]}
                """;
        var parsed = parser.parse(payload);
        assertEquals(2, parsed.alerts().size());
        assertEquals("resolved", parsed.alerts().get(0).status());
        assertEquals("firing", parsed.alerts().get(1).status(), "缺席逐条 status 回退组级");
        assertEquals(1, parsed.skipped(), "未知逐条状态不得被组级 firing 覆盖");
    }

    @Test
    void emptyAlertsIsNoOpNotError() {
        var parsed = parser.parse("{\"version\":\"4\",\"status\":\"firing\",\"alerts\":[]}");
        assertEquals(List.of(), parsed.alerts());
        assertEquals(0, parsed.skipped());
        assertFalse(parsed.degraded());
    }

    @Test
    void serviceKeepsUpToColumnWidth128() {
        String sixtyFive = "j".repeat(65);
        String oneTwentyEight = "j".repeat(128);
        String oneTwentyNine = "j".repeat(129);
        String payload = """
                {"status":"firing","alerts":[
                  {"status":"firing","labels":{"alertname":"Svc","job":"%s"},
                   "annotations":{"summary":"s1"},"fingerprint":"a111111111111111"},
                  {"status":"firing","labels":{"alertname":"Svc","job":"%s"},
                   "annotations":{"summary":"s2"},"fingerprint":"a222222222222222"},
                  {"status":"firing","labels":{"alertname":"Svc","job":"%s"},
                   "annotations":{"summary":"s3"},"fingerprint":"a333333333333333"}]}
                """.formatted(sixtyFive, oneTwentyEight, oneTwentyNine);
        var parsed = parser.parse(payload);
        assertEquals(3, parsed.alerts().size());
        assertEquals(65, parsed.alerts().get(0).service().length(), "65 长 job 不得被截成 64");
        assertEquals(oneTwentyEight, parsed.alerts().get(1).service(), "128 长 job 原样保留");
        assertEquals(128, parsed.alerts().get(2).service().length(), "129 长 job 按 service 128 截断");
    }

    @Test
    void missingLabelsAnnotationsOrFingerprintIsRecognizableDegraded() {
        String explicitFpMissingLabels = """
                {"status":"firing","alerts":[{"status":"firing",
                  "annotations":{"summary":"s"},"fingerprint":"abcd1234abcd1234"}]}
                """;
        var a = parser.parse(explicitFpMissingLabels);
        assertTrue(a.degraded(), "显式 fingerprint 但缺 labels 必须可辨识降级");
        assertFalse(a.alerts().get(0).derivedFingerprint());
        assertEquals("am-abcd1234abcd1234", a.alerts().get(0).alertId());

        String explicitFpMissingAnnotations = """
                {"status":"firing","alerts":[{"status":"firing",
                  "labels":{"alertname":"A","job":"j"},"fingerprint":"abcd1234abcd1234"}]}
                """;
        var b = parser.parse(explicitFpMissingAnnotations);
        assertTrue(b.degraded(), "显式 fingerprint 但缺 annotations 必须可辨识降级");
        assertFalse(b.alerts().get(0).derivedFingerprint());

        String emptyLabelsAndAnnotations = """
                {"status":"firing","alerts":[{"status":"firing","labels":{},"annotations":{},
                  "fingerprint":"abcd1234abcd1234"}]}
                """;
        assertTrue(parser.parse(emptyLabelsAndAnnotations).degraded(),
                "空 labels/annotations 也是降级");

        String missingFingerprint = """
                {"status":"firing","alerts":[{"status":"firing",
                  "labels":{"alertname":"A","job":"j"},"annotations":{"summary":"s"}}]}
                """;
        var d = parser.parse(missingFingerprint);
        assertTrue(d.degraded(), "缺 fingerprint 派生身份属于降级");
        assertTrue(d.alerts().get(0).derivedFingerprint());

        String complete = """
                {"status":"firing","alerts":[{"status":"firing",
                  "labels":{"alertname":"A","job":"j"},"annotations":{"summary":"s"},
                  "fingerprint":"abcd1234abcd1234"}]}
                """;
        assertFalse(parser.parse(complete).degraded(), "完整正常 payload 不得误标降级");
    }

    @Test
    void malformedRootOrAlertsShapeThrowsClientError() {
        assertThrows(AlertmanagerPayloadParser.MalformedPayloadException.class,
                () -> parser.parse(""));
        assertThrows(AlertmanagerPayloadParser.MalformedPayloadException.class,
                () -> parser.parse("not-json"));
        assertThrows(AlertmanagerPayloadParser.MalformedPayloadException.class,
                () -> parser.parse("[]"));
        assertThrows(AlertmanagerPayloadParser.MalformedPayloadException.class,
                () -> parser.parse("{\"status\":\"firing\"}"));
        assertThrows(AlertmanagerPayloadParser.MalformedPayloadException.class,
                () -> parser.parse("{\"alerts\":{}}"));
    }
}
