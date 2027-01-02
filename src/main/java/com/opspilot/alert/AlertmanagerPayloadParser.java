package com.opspilot.alert;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Alertmanager 标准 webhook payload → 内部告警事实（ADR-0058 / OS-ALERT-1）。
 *
 * <p><b>为什么不解析成内部 DTO 后直接信任</b>：这是外部协议面，payload 是不可信输入。
 * 根/数组形状错误是客户端错误（400）；单条 alert 的 labels/annotations/fingerprint 缺失、
 * 类型异常、超长或未知字段必须降级处理而不是 500。文本清洗沿用既有桥的「去控制字符/
 * 折叠空白/截断」口径（分别为 summary 200、error_code 64、service 128、env 32）。
 *
 * <p><b>身份映射</b>：firing 与 resolved 必须落在同一个 alertId（否则 resolved 无法关闭
 * firing 行）。因此 status 不参与身份：优先用 Alertmanager 权威 fingerprint → {@code am-<fp>}；
 * 缺失/非法时用清洗后的 labels 按 key 字典序派生 SHA-256 前 32 位十六进制 → {@code am-<32hex>}。
 * 收敛键仍由 {@code FingerprintService.identity(alertId)} 统一计算，不在此重复造哈希规则。
 */
@Component
public class AlertmanagerPayloadParser {

    static final int MAX_FINGERPRINT = 64;
    private static final Pattern FINGERPRINT_OK = Pattern.compile("[A-Za-z0-9]{1," + MAX_FINGERPRINT + "}");
    private static final Pattern TEXT_SAFE =
            Pattern.compile("[^\\w\\s:.,;/()\\[\\]=@+\\-]", Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern WS = Pattern.compile("\\s+");

    private final ObjectMapper mapper;

    public AlertmanagerPayloadParser(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    /** 根或 alerts 数组形状不合法：客户端错误（400），不是 5xx。 */
    public static class MalformedPayloadException extends RuntimeException {
        public MalformedPayloadException(String message) {
            super(message);
        }
    }

    public record ParsedAlert(
            String alertId,
            String status,
            boolean derivedFingerprint,
            String traceId,
            String alertname,
            String job,
            String errorCode,
            String query,
            String service,
            String env) {
    }

    public record ParsedPayload(List<ParsedAlert> alerts, int skipped, boolean degraded) {
    }

    public ParsedPayload parse(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new MalformedPayloadException("请求体不能为空");
        }
        JsonNode root;
        try {
            root = mapper.readTree(raw);
        } catch (Exception e) {
            throw new MalformedPayloadException("请求体不是合法 JSON");
        }
        if (root == null || !root.isObject()) {
            throw new MalformedPayloadException("Alertmanager payload 根必须是 JSON 对象");
        }
        JsonNode alerts = root.get("alerts");
        if (alerts == null || !alerts.isArray()) {
            throw new MalformedPayloadException("Alertmanager payload 缺少 alerts 数组");
        }

        String groupKey = text(root, "groupKey");
        String groupStatus = normalizeStatus(text(root, "status"));
        String traceId = deriveTraceId(groupKey, minStartsAt(alerts));
        List<ParsedAlert> out = new ArrayList<>();
        int skipped = 0;
        boolean degraded = false;
        for (JsonNode a : alerts) {
            if (a == null || !a.isObject()) {
                skipped++;
                degraded = true;
                continue;
            }
            String rawStatus = text(a, "status");
            String status;
            if (rawStatus != null && !rawStatus.isBlank()) {
                status = normalizeStatus(rawStatus);
            } else {
                status = groupStatus;
            }
            if (status == null) {
                skipped++;
                degraded = true;
                continue;
            }

            JsonNode rawLabels = a.get("labels");
            JsonNode rawAnnotations = a.get("annotations");
            boolean dirtyTypes = (rawLabels != null && !rawLabels.isObject())
                    || (rawAnnotations != null && !rawAnnotations.isObject());
            JsonNode labels = rawLabels != null && rawLabels.isObject() ? rawLabels : null;
            JsonNode annotations = rawAnnotations != null && rawAnnotations.isObject()
                    ? rawAnnotations : null;

            String fingerprint = cleanFingerprint(text(a, "fingerprint"));
            String alertname = label(labels, "alertname", 64);
            String job = label(labels, "job", 128);
            String errorCode = label(labels, "error_code", 64);
            Identity identity = identity(fingerprint, labels, alertname, job, errorCode);

            String summaryRaw = annotation(annotations, "summary");
            if (summaryRaw == null) summaryRaw = annotation(annotations, "description");
            String summary = cleanText(summaryRaw, 200);
            String query = composeQuery(summary, errorCode, alertname);
            String service = job;
            String env = cleanText(label(labels, "env", 32), 32);

            out.add(new ParsedAlert(identity.alertId(), status, identity.derivedFingerprint(),
                    traceId, alertname, job, errorCode, query, service, env));
            boolean missingLabels = labels == null || labels.size() == 0;
            boolean missingAnnotations = summaryRaw == null;
            degraded |= dirtyTypes || missingLabels || missingAnnotations
                    || identity.derivedFingerprint() || identity.degraded();
        }
        return new ParsedPayload(List.copyOf(out), skipped, degraded || skipped > 0);
    }

    private record Identity(String alertId, boolean derivedFingerprint, boolean degraded) {
    }

    /**
     * 显式 fingerprint 是 Alertmanager 的去重权威；缺失/非法才派生。派生键不含 tenant label
     * （租户只来自配置，不能进身份）；labels 全空时退到可见的 alertname/job/error_code，
     * 仍为空则落确定性的 am-unlabeled 并标记降级。
     */
    private Identity identity(String fingerprint, JsonNode labels, String alertname, String job,
                              String errorCode) {
        if (fingerprint != null) {
            return new Identity("am-" + fingerprint, false, false);
        }
        TreeMap<String, String> canonical = new TreeMap<>();
        if (labels != null) {
            for (Map.Entry<String, JsonNode> entry : labels.properties()) {
                String key = entry.getKey();
                if (key == null || key.isBlank() || "tenant".equalsIgnoreCase(key)) continue;
                JsonNode value = entry.getValue();
                if (value == null || !value.isString()) continue;
                String k = cleanText(key, 64);
                String v = cleanText(value.asText(), 256);
                if (k != null && v != null) canonical.put(k, v);
            }
        }
        boolean pseudo = false;
        if (canonical.isEmpty()) {
            pseudo = true;
            if (alertname != null) canonical.put("alertname", alertname);
            if (job != null) canonical.put("job", job);
            if (errorCode != null) canonical.put("error_code", errorCode);
        }
        if (canonical.isEmpty()) {
            return new Identity("am-unlabeled", true, true);
        }
        StringBuilder basis = new StringBuilder();
        for (Map.Entry<String, String> e : canonical.entrySet()) {
            if (!basis.isEmpty()) basis.append('\n');
            basis.append(e.getKey()).append('=').append(e.getValue());
        }
        return new Identity("am-" + sha256Hex32(basis.toString()), true, pseudo);
    }

    private static String composeQuery(String summary, String errorCode, String alertname) {
        if (summary != null && errorCode != null) return summary + " " + errorCode;
        if (summary != null) return summary;
        if (errorCode != null) return errorCode;
        if (alertname != null) return alertname;
        return "Alertmanager alert";
    }

    private static String cleanFingerprint(String raw) {
        if (raw == null) return null;
        String trimmed = raw.trim();
        return FINGERPRINT_OK.matcher(trimmed).matches() ? trimmed : null;
    }

    static String cleanText(String raw, int cap) {
        if (raw == null) return null;
        String s = TEXT_SAFE.matcher(raw).replaceAll(" ");
        s = WS.matcher(s.trim()).replaceAll(" ");
        if (s.isEmpty()) return null;
        return s.length() <= cap ? s : s.substring(0, cap);
    }

    private static String label(JsonNode labels, String key, int cap) {
        if (labels == null) return null;
        JsonNode v = labels.get(key);
        if (v == null || !v.isString()) return null;
        return cleanText(v.asText(), cap);
    }

    private static String annotation(JsonNode annotations, String key) {
        if (annotations == null) return null;
        JsonNode v = annotations.get(key);
        if (v == null || !v.isString()) return null;
        String s = v.asText();
        return s.isBlank() ? null : s;
    }

    private static String text(JsonNode obj, String key) {
        if (obj == null) return null;
        JsonNode v = obj.get(key);
        return v != null && v.isString() ? v.asText() : null;
    }

    private static String normalizeStatus(String raw) {
        if (raw == null) return null;
        String s = raw.trim().toLowerCase(java.util.Locale.ROOT);
        return "firing".equals(s) || "resolved".equals(s) ? s : null;
    }

    private static String minStartsAt(JsonNode alerts) {
        String min = null;
        for (JsonNode a : alerts) {
            if (a == null || !a.isObject()) continue;
            JsonNode starts = a.get("startsAt");
            if (starts == null || !starts.isString()) continue;
            String s = starts.asText().trim();
            if (s.isEmpty()) continue;
            if (min == null || s.compareTo(min) < 0) min = s;
        }
        return min == null ? "" : min;
    }

    /** 与既有桥同口径：groupKey + 组内最早 startsAt → am-<32hex>，只作关联 trace_id。 */
    static String deriveTraceId(String groupKey, String minStartsAt) {
        return "am-" + sha256Hex32((groupKey == null ? "" : groupKey) + "|"
                + (minStartsAt == null ? "" : minStartsAt));
    }

    private static String sha256Hex32(String raw) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256")
                    .digest(raw.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d).substring(0, 32);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
