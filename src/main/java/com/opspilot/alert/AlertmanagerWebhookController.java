package com.opspilot.alert;

import com.opspilot.config.OpsPilotProperties;
import com.opspilot.metrics.AuditService;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * Alertmanager webhook 机器入口（ADR-0058 / OS-ALERT-1）。
 *
 * <p>路径在 {@code /api/v1/integrations/**}：现有 JwtAuthFilter 不守卫该前缀（与执行侧回调
 * 同形态），故本类自带鉴权，绝不依赖未鉴权写入：
 * <ul>
 *   <li>未配置（token 或 tenant 为空）→ 404，零写入、不暴露写入面；</li>
 *   <li>{@code Authorization: Bearer <token>} 常量时间比较，缺失/错误 → 401 + 拒绝审计；</li>
 *   <li>tenant 只来自 {@code opspilot.alert.webhook.tenant}，payload/query/header 的 tenant
 *       一律不参与。</li>
 * </ul>
 * 畸形 JSON / 根或 alerts 数组形状错误 → 400；单条 dirty 字段由解析器降级，不 500。
 */
@RestController
public class AlertmanagerWebhookController {

    public static final String PATH = "/api/v1/integrations/alertmanager/webhook";
    private static final Logger log = LoggerFactory.getLogger(AlertmanagerWebhookController.class);

    private final AlertmanagerWebhookService service;
    private final OpsPilotProperties props;
    private final AuditService audit;

    public AlertmanagerWebhookController(AlertmanagerWebhookService service, OpsPilotProperties props,
                                         AuditService audit) {
        this.service = service;
        this.props = props;
        this.audit = audit;
    }

    @PostMapping(PATH)
    public ResponseEntity<Map<String, Object>> receive(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestBody(required = false) String rawBody,
            HttpServletRequest http) {
        OpsPilotProperties.Alert.Webhook cfg = props.alert().webhook();
        if (!cfg.active()) {
            return error(HttpStatus.NOT_FOUND, "NOT_FOUND",
                    "Alertmanager webhook 未启用（需配置 token 与 tenant）");
        }
        String token = bearer(authorization);
        if (token == null || !constantTimeEquals(token, cfg.token())) {
            audit.logAuthDenied("alertmanager-webhook", http.getRequestURI(), "denied",
                    token == null ? "missing_bearer" : "bad_webhook_token");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .header(HttpHeaders.WWW_AUTHENTICATE, "Bearer")
                    .body(body("UNAUTHORIZED", "无效的 webhook 凭证"));
        }
        try {
            return ResponseEntity.ok(service.handle(rawBody).toMap());
        } catch (AlertmanagerPayloadParser.MalformedPayloadException e) {
            audit.logInvalid(null, http.getRequestURI(), "Alertmanager payload 结构不合法");
            return error(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", e.getMessage());
        } catch (Exception e) {
            log.warn("alertmanager webhook failed: {}", e.toString());
            throw e;
        }
    }

    private static ResponseEntity<Map<String, Object>> error(HttpStatus status, String code,
                                                            String message) {
        return ResponseEntity.status(status).body(body(code, message));
    }

    private static Map<String, Object> body(String code, String message) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", code);
        out.put("message", message);
        return out;
    }

    /** 与 JwtAuthFilter 同口径：scheme 大小写不敏感，冒号后多空白容忍，裸值/空 token = null。 */
    private static String bearer(String header) {
        if (header == null) return null;
        String h = header.trim();
        int sp = h.indexOf(' ');
        if (sp <= 0 || !"bearer".equalsIgnoreCase(h.substring(0, sp))) return null;
        String token = h.substring(sp + 1).trim();
        return token.isEmpty() ? null : token;
    }

    private static boolean constantTimeEquals(String provided, String expected) {
        if (provided == null || expected == null) return false;
        return MessageDigest.isEqual(provided.getBytes(StandardCharsets.UTF_8),
                expected.getBytes(StandardCharsets.UTF_8));
    }
}
