package com.opspilot.alert;

import com.opspilot.config.OpsPilotProperties;
import com.opspilot.metrics.AuditService;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * 入口鉴权安全默认：未配置 token/tenant → 404 零调用；缺/错 Bearer → 401 且留拒绝审计。
 * 这些分支必须在进入解析/落库前短路，证明未鉴权入口不是跨租户写入面。
 */
class AlertmanagerWebhookAuthTest {

    private static OpsPilotProperties props(String token, String tenant) {
        return new OpsPilotProperties(null, null, null, null, null, null, null, null, null,
                new OpsPilotProperties.Alert(30, 500,
                        new OpsPilotProperties.Alert.Webhook(token, tenant, "am-webhook", 3)),
                null);
    }

    @Test
    void disabledWhenTokenOrTenantMissing() {
        AlertmanagerWebhookService service = mock(AlertmanagerWebhookService.class);
        AuditService audit = mock(AuditService.class);
        var noToken = new AlertmanagerWebhookController(service, props("", "tenant-a"), audit);
        var noTenant = new AlertmanagerWebhookController(service, props("tok", " "), audit);
        var defaultProps = new AlertmanagerWebhookController(service,
                new OpsPilotProperties(null, null, null, null, null, null, null, null), audit);

        for (var c : java.util.List.of(noToken, noTenant, defaultProps)) {
            var r = c.receive("Bearer whatever", "{}", new MockHttpServletRequest("POST",
                    AlertmanagerWebhookController.PATH));
            assertEquals(HttpStatus.NOT_FOUND, r.getStatusCode());
        }
        verifyNoInteractions(service, audit);
    }

    @Test
    void missingOrWrongTokenIs401AndNeverCallsService() {
        AlertmanagerWebhookService service = mock(AlertmanagerWebhookService.class);
        AuditService audit = mock(AuditService.class);
        var controller = new AlertmanagerWebhookController(service, props("s3cret-token", "tenant-a"),
                audit);
        var req = new MockHttpServletRequest("POST", AlertmanagerWebhookController.PATH);

        var missing = controller.receive(null, "{}", req);
        assertEquals(HttpStatus.UNAUTHORIZED, missing.getStatusCode());
        assertEquals("Bearer", missing.getHeaders().getFirst("WWW-Authenticate"));

        var wrong = controller.receive("Bearer nope", "{}", req);
        assertEquals(HttpStatus.UNAUTHORIZED, wrong.getStatusCode());

        var basic = controller.receive("Basic s3cret-token", "{}", req);
        assertEquals(HttpStatus.UNAUTHORIZED, basic.getStatusCode());

        verify(service, never()).handle(anyString());
        verify(audit, times(3)).logAuthDenied(anyString(), anyString(), anyString(), anyString());
    }
}
