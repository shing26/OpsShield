package com.opspilot.incident;

import java.time.Instant;
import java.util.Set;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.*;

/**
 * OS-ALERT-2：飞书原生签名、interactive 卡片、text 回落与脱敏口径。
 */
class IncidentPushPayloadTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String GOLDEN_SECRET = "vector-input-1700";
    private static final String GOLDEN_TIMESTAMP = "1700000000";
    // 与 offline/tests/test_notify.py 同一固定向量（分段写避免被当成真实凭据）。
    private static final String GOLDEN_SIGN =
            "g42Z" + "KCMN" + "TwFz" + "DJ5s" + "vOCF" + "NK1j"
                    + "ooTV" + "x/L0" + "HgnN" + "xBlZ" + "T5Q=";

    private static IncidentPushPayload.Body body() {
        return new IncidentPushPayload.Body(
                "[OpsPilot] 事故通知 · 新建\n事故：INC-1 支付网关 502",
                "INC-1", "created", "P1", "t1-alice",
                "https://ops.example.test/?inc=INC-1", 42L);
    }

    private static FeishuCardBuilder.Card card(String url) {
        return new FeishuCardBuilder.Card("created", "P1", "INC-1", "支付网关 502", "t1-alice",
                Instant.parse("2026-11-25T04:30:00Z"),
                Instant.parse("2026-11-25T04:00:00Z"), 42L, url);
    }

    @Test
    void feishuSignMatchesSharedGoldenVectorWithNotifyPy() {
        assertEquals(GOLDEN_SIGN, IncidentPushPayload.feishuSign(GOLDEN_SECRET, GOLDEN_TIMESTAMP));
        assertEquals(44, GOLDEN_SIGN.length());
    }

    @Test
    void feishuTextEnvelopeAddsTimestampAndSignOnlyWhenSecretSet() throws Exception {
        JsonNode signed = JSON.readTree(IncidentPushPayload.feishu(
                JSON, body(), GOLDEN_SECRET, GOLDEN_TIMESTAMP));
        assertEquals("text", signed.get("msg_type").asString());
        assertEquals(body().text(), signed.get("content").get("text").asString());
        assertEquals(GOLDEN_TIMESTAMP, signed.get("timestamp").asString());
        assertEquals(GOLDEN_SIGN, signed.get("sign").asString());
        assertFalse(signed.has("card"));
        assertEquals(Set.of("msg_type", "content", "timestamp", "sign"),
                Set.copyOf(signed.propertyNames()));

        JsonNode unsigned = JSON.readTree(IncidentPushPayload.feishu(JSON, body()));
        assertFalse(unsigned.has("timestamp"));
        assertFalse(unsigned.has("sign"));
        assertEquals(Set.of("msg_type", "content"), Set.copyOf(unsigned.propertyNames()));
        assertEquals(IncidentPushPayload.feishu(JSON, body()),
                IncidentPushPayload.body("feishu", JSON, body()),
                "body(feishu) 未配 secret 时与旧版 text 信封逐字段一致");
    }

    @Test
    void feishuInteractiveEnvelopeCarriesCardSummaryDeepLinkAndOptionalSign() throws Exception {
        IncidentPushPayload.FeishuDelivery unsigned = IncidentPushPayload.feishuDelivery(
                JSON, body(), card("https://ops.example.test/?inc=INC-1"), "", null);
        assertNull(unsigned.fallbackError());
        JsonNode root = JSON.readTree(unsigned.body());
        assertEquals("interactive", root.get("msg_type").asString());
        assertFalse(root.has("timestamp"));
        assertFalse(root.has("sign"));
        assertTrue(root.has("card"));
        String cardText = root.get("card").toString();
        assertTrue(cardText.contains("优先级"));
        assertTrue(cardText.contains("P1"));
        assertTrue(cardText.contains("指纹"));
        assertTrue(cardText.contains("INC-1"));
        assertTrue(cardText.contains("标题"));
        assertTrue(cardText.contains("支付网关 502"));
        assertTrue(cardText.contains("时间"));
        assertTrue(cardText.contains("2026-11-25T04:00:00Z"));
        assertTrue(cardText.contains("计数"));
        assertTrue(cardText.contains("#42"));
        assertTrue(cardText.contains("https://ops.example.test/?inc=INC-1"));

        IncidentPushPayload.FeishuDelivery signed = IncidentPushPayload.feishuDelivery(
                JSON, body(), card("https://ops.example.test/?inc=INC-1"),
                GOLDEN_SECRET, GOLDEN_TIMESTAMP);
        assertNull(signed.fallbackError());
        JsonNode signedRoot = JSON.readTree(signed.body());
        assertEquals("interactive", signedRoot.get("msg_type").asString());
        assertEquals(GOLDEN_TIMESTAMP, signedRoot.get("timestamp").asString());
        assertEquals(GOLDEN_SIGN, signedRoot.get("sign").asString());
        assertFalse(signed.body().contains(GOLDEN_SECRET), "卡片信封不得回显 secret");
    }

    @Test
    void feishuCardBuildFailureFallsBackToSignedTextWithReason() throws Exception {
        IncidentPushPayload.FeishuDelivery delivery = IncidentPushPayload.feishuDelivery(
                JSON, body(), card(""), GOLDEN_SECRET, GOLDEN_TIMESTAMP);
        assertNotNull(delivery.fallbackError());
        assertTrue(delivery.fallbackError().startsWith("feishu card fallback:"));
        JsonNode root = JSON.readTree(delivery.body());
        assertEquals("text", root.get("msg_type").asString());
        assertEquals(GOLDEN_TIMESTAMP, root.get("timestamp").asString());
        assertEquals(GOLDEN_SIGN, root.get("sign").asString());
        assertTrue(root.get("content").get("text").asString().contains("支付网关 502"));
        assertFalse(delivery.body().contains(GOLDEN_SECRET));
    }

    @Test
    void safeDeepLinkStripsUserinfoAndExtraQueryAndEncodesIncidentId() {
        assertEquals("https://ops.example.test/app/?inc=INC-1",
                IncidentPushPayload.safeDeepLink(
                        "https://user:pass@ops.example.test/app/?token=leak#frag", "INC-1"));
        assertEquals("https://ops.example.test/?inc=INC+1%26x%3D2",
                IncidentPushPayload.safeDeepLink("https://ops.example.test/", "INC 1&x=2"));
        assertEquals("", IncidentPushPayload.safeDeepLink("", "INC-1"));
        assertEquals("", IncidentPushPayload.safeDeepLink("javascript:alert(1)", "INC-1"));
    }

    @Test
    void feishuBusinessErrorCapsMsgAt120BeforeSanitize() {
        String error = IncidentPushPayload.feishuBusinessError(
                "19021", "m".repeat(200), "http://127.0.0.1:9/hook?token=abc", "synthetic");
        assertTrue(error.startsWith("feishu code=19021 msg="));
        assertTrue(error.contains("m".repeat(120)));
        assertFalse(error.contains("m".repeat(121)));
        assertTrue(error.length() <= 500);

        String sanitized = IncidentPushPayload.feishuBusinessError(
                "19021", "synthetic-value http://127.0.0.1:9/hook?token=abc", null, "synthetic-value");
        assertFalse(sanitized.contains("synthetic-value"));
        assertFalse(sanitized.contains("token=abc"));
    }

    @Test
    void feishuNonJsonErrorShape() {
        assertEquals("feishu non-JSON response status=200 bytes=17",
                IncidentPushPayload.feishuNonJsonError(200, 17,
                        "http://127.0.0.1:9/hook", "synthetic"));
    }

    @Test
    void genericPayloadIsUnchanged() throws Exception {
        JsonNode generic = JSON.readTree(IncidentPushPayload.generic(JSON, body()));
        assertEquals(Set.of("text", "incidentId", "kind", "priority", "recipient", "url",
                        "deliveryId"),
                Set.copyOf(generic.propertyNames()));
        assertFalse(generic.has("timestamp"));
        assertFalse(generic.has("sign"));
        assertFalse(generic.has("msg_type"));
        assertEquals("INC-1", generic.get("incidentId").asString());
        assertEquals(42L, generic.get("deliveryId").asLong());
    }
}
