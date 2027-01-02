package com.opspilot.incident;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 飞书 interactive 卡片构造（ADR-0059）。
 *
 * <p>只使用 outbox 行已有字段（事件、优先级、事故单号、标题、负责人、时限、创建时间、
 * 投递 id、深链），不读取 query / 诊断正文 / 评论正文，也不把 secret / sign 放进卡片。
 * 构造不出合法卡片时抛 {@link IllegalArgumentException}，由调用方回落带签名的 text 信封
 * 并把原因写进 {@code last_error}——不静默丢告警。
 */
public final class FeishuCardBuilder {

    public record Card(String kind, String priority, String incidentId, String title,
                       String recipient, Instant dueAt, Instant createdAt,
                       long deliveryId, String url) {}

    private FeishuCardBuilder() {}

    public static Map<String, Object> build(Card data) {
        if (data == null) throw new IllegalArgumentException("card data missing");
        String incidentId = trim(data.incidentId());
        if (incidentId.isEmpty()) throw new IllegalArgumentException("incidentId missing");
        String link = trim(data.url());
        if (link.isEmpty()) throw new IllegalArgumentException("deep link missing");
        validateLink(link);

        String priority = trim(data.priority());
        String priorityLabel = priority.isEmpty() ? "未定" : priority;
        String title = trim(data.title());
        String recipient = trim(data.recipient());
        String ownerLabel = recipient.isEmpty() ? "未指派" : recipient;
        String createdAt = data.createdAt() == null ? "—" : data.createdAt().toString();

        Map<String, Object> card = new LinkedHashMap<>();
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("wide_screen_mode", true);
        card.put("config", config);

        Map<String, Object> header = new LinkedHashMap<>();
        header.put("template", headerTemplate(priority));
        Map<String, Object> headerTitle = new LinkedHashMap<>();
        headerTitle.put("tag", "plain_text");
        headerTitle.put("content", "[OpsPilot] 事故通知 · "
                + IncidentPushPayload.eventLabel(data.kind()));
        header.put("title", headerTitle);
        card.put("header", header);

        List<Map<String, Object>> fields = new ArrayList<>();
        fields.add(field("优先级", priorityLabel));
        fields.add(field("指纹（事故单）", incidentId));
        fields.add(field("标题", title.isEmpty() ? "（无标题）" : title));
        fields.add(field("时间（创建）", createdAt));
        if (data.dueAt() != null) fields.add(field("时限", data.dueAt().toString()));
        fields.add(field("计数（投递）", "#" + data.deliveryId()));
        fields.add(field("负责人", ownerLabel));

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("tag", "div");
        summary.put("fields", fields);

        Map<String, Object> button = new LinkedHashMap<>();
        button.put("tag", "button");
        Map<String, Object> buttonText = new LinkedHashMap<>();
        buttonText.put("tag", "plain_text");
        buttonText.put("content", "查看事故单");
        button.put("text", buttonText);
        button.put("type", "primary");
        button.put("url", link);

        Map<String, Object> action = new LinkedHashMap<>();
        action.put("tag", "action");
        action.put("actions", List.of(button));

        List<Map<String, Object>> elements = new ArrayList<>();
        elements.add(summary);
        elements.add(action);
        card.put("elements", elements);
        return card;
    }

    private static Map<String, Object> field(String label, String value) {
        Map<String, Object> text = new LinkedHashMap<>();
        text.put("tag", "plain_text");
        text.put("content", label + "\n" + value);
        Map<String, Object> field = new LinkedHashMap<>();
        field.put("is_short", false);
        field.put("text", text);
        return field;
    }

    private static String headerTemplate(String priority) {
        return switch (priority == null ? "" : priority) {
            case "P1" -> "red";
            case "P2" -> "orange";
            case "P3" -> "blue";
            default -> "grey";
        };
    }

    private static void validateLink(String link) {
        URI uri;
        try {
            uri = URI.create(link);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("invalid deep link");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!("http".equals(scheme) || "https".equals(scheme)) || uri.getHost() == null) {
            throw new IllegalArgumentException("invalid deep link");
        }
    }

    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }
}
