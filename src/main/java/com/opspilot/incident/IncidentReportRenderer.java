package com.opspilot.incident;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 复盘报告的确定性渲染器（契约 §6）。
 *
 * <p>输入只有「已存事故快照 + 固定时钟 + 已解析诊断」；不读环境、不取随机数、不访问网络，
 * 因此同一快照与同一时钟必然产出字节相同的 Markdown。这是案例可核对的前提，
 * 也是「报告不是第二次生成」与「报告不是 LLM 写的」这两条承诺的落地方式。
 */
@Component
public class IncidentReportRenderer {

    public static final int MAX_REPORT_BYTES = 128 * 1024;
    private static final int MAX_TIMELINE = 20;
    private static final DateTimeFormatter TS = DateTimeFormatter
            .ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'")
            .withZone(ZoneOffset.UTC);

    private final ObjectMapper json;

    public IncidentReportRenderer(ObjectMapper json) {
        this.json = json;
    }

    public String render(Incident inc, Instant generatedAt, JsonNode diagnosis) {
        StringBuilder md = new StringBuilder(4096);
        JsonNode meta = diagnosis.path("meta");

        md.append("# 事故复盘报告：").append(oneLine(inc.title())).append("\n\n");
        md.append("> 本报告由事故快照确定性渲染，未调用 LLM、未访问网络。\n");
        md.append("> 生成时间：").append(TS.format(generatedAt)).append("\n\n");

        md.append("## 1. 元数据\n\n");
        md.append("| 字段 | 值 |\n| --- | --- |\n");
        row(md, "事故 ID", inc.id());
        row(md, "标题", inc.title());
        row(md, "服务", inc.service());
        row(md, "错误码", inc.errorCode());
        row(md, "环境", inc.env());
        row(md, "优先级", inc.priority());
        row(md, "负责人", inc.owner());
        row(md, "来源", inc.source());
        row(md, "告警 ID", inc.alertId());
        row(md, "创建时间", ts(inc.createdAt()));
        row(md, "结单时间", ts(inc.closedAt()));
        row(md, "结单人", inc.closedBy());
        row(md, "诊断门控", meta.path("gate").asText("none"));
        md.append('\n');

        md.append("## 2. 症状\n\n").append(block(inc.query())).append("\n\n");

        md.append("## 3. 诊断结论\n\n").append(block(diagnosis.path("answer").asText(""))).append("\n\n");

        JsonNode refs = diagnosis.path("refs");
        int refCount = refs.isArray() ? refs.size() : 0;
        md.append("## 4. 证据（").append(refCount).append(" 条）\n\n");
        for (int i = 0; i < refCount; i++) {
            JsonNode r = refs.get(i);
            md.append(i + 1).append(". ");
            String chunkId = r.path("chunkId").asText("");
            if (!chunkId.isBlank()) md.append('`').append(chunkId).append("` ");
            String docId = r.path("docId").asText("");
            if (!docId.isBlank()) {
                md.append(docId);
                String version = r.path("docVersion").isNumber()
                        ? "v" + r.path("docVersion").asInt() : "版本未知";
                String status = r.path("docStatus").asText("");
                md.append("（").append(version).append(" · ")
                        .append(status.isBlank() ? "状态未知" : status).append("）");
                String digest = r.path("docDigest").asText("");
                if (!digest.isBlank()) md.append('@').append(digest);
                md.append(' ');
            }
            String service = r.path("service").asText("");
            if (!service.isBlank()) md.append("· ").append(service).append(' ');
            md.append("· 时效：").append(staleness(r.path("staleness").asText("")));
            String reviewedAt = r.path("reviewedAt").asText("");
            if (!reviewedAt.isBlank()) md.append(" · 审查：").append(reviewedAt);
            String breadcrumb = r.path("breadcrumb").asText("");
            if (!breadcrumb.isBlank()) md.append(" · ").append(oneLine(breadcrumb));
            md.append('\n');
        }
        if (refCount == 0) md.append("（无引用）\n");
        md.append('\n');

        JsonNode actions = diagnosis.path("actions");
        int actionCount = actions.isArray() ? actions.size() : 0;
        md.append("## 5. 只读命令（").append(actionCount).append(" 条，网关不执行）\n\n");
        for (int i = 0; i < actionCount; i++) {
            JsonNode a = actions.get(i);
            String command = a.path("command").asText("");
            String fence = command.contains("```") ? "````" : "```";
            md.append("**#").append(a.path("n").asText(String.valueOf(i + 1))).append("** ");
            md.append(oneLine(a.path("step").asText(""))).append("\n\n");
            md.append(fence).append("text\n").append(command.replace("\r\n", "\n")).append('\n')
                    .append(fence).append("\n\n");
            String breadcrumb = a.path("breadcrumb").asText("");
            String service = a.path("service").asText("");
            if (!breadcrumb.isBlank() || !service.isBlank()) {
                md.append("来源：").append(oneLine(breadcrumb));
                if (!service.isBlank()) md.append(" · ").append(service);
                md.append("\n\n");
            }
        }
        if (actionCount == 0) md.append("（本次引用不含可执行代码围栏）\n\n");

        md.append("## 6. 处置时间线（最近 20 条）\n\n");
        md.append(timelineBlock(inc));
        md.append('\n');

        md.append("## 7. 结单结论\n\n").append(block(inc.closeNote())).append("\n\n");

        md.append("## 8. 边界声明\n\n");
        md.append("- 报告由事故快照生成，未调用 LLM；同一快照与固定时钟产出字节相同的 Markdown。\n");
        md.append("- 案例库与主知识库（ES / Qdrant / corpus）隔离；本报告不会自动进入 RAG 语料。\n");
        md.append("- 命令只读，网关未执行任何命令；需要写操作时由值班人核对后自行执行。\n");
        return md.toString();
    }

    public String sha256(String markdown) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(markdown.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("运行环境缺少 SHA-256", e);
        }
    }

    public static int utf8Length(String text) {
        return text.getBytes(StandardCharsets.UTF_8).length;
    }

    private String timelineBlock(Incident inc) {
        // timeline_json 是事故快照里的独立字段；这里刻意不解析 diagnosis，避免把两份快照混在一起。
        if (inc.timelineJson() == null || inc.timelineJson().isBlank()) {
            return "（无处置记录）\n";
        }
        JsonNode events;
        try {
            events = json.readTree(inc.timelineJson());
        } catch (RuntimeException e) {
            return "（处置记录不可解析：已按原样保留，不猜测内容）\n";
        }
        if (!events.isArray() || events.isEmpty()) return "（无处置记录）\n";
        int from = Math.max(0, events.size() - MAX_TIMELINE);
        StringBuilder out = new StringBuilder();
        for (int i = from; i < events.size(); i++) {
            JsonNode ev = events.get(i);
            out.append("- ").append(oneLine(ev.path("at").asText("")));
            String kind = ev.path("kind").asText("");
            if (!kind.isBlank()) out.append(" `").append(kind).append('`');
            String text = ev.path("text").asText("");
            if (!text.isBlank()) out.append(' ').append(oneLine(text));
            String meta = ev.path("meta").asText("");
            if (!meta.isBlank()) out.append(" — ").append(oneLine(meta));
            out.append('\n');
        }
        return out.toString();
    }

    private static void row(StringBuilder md, String key, String value) {
        md.append("| ").append(key).append(" | ").append(cell(value)).append(" |\n");
    }

    private static String cell(String raw) {
        if (raw == null || raw.isBlank()) return "—";
        return raw.replace("\\", "\\\\").replace("|", "\\|")
                .replace("\r", " ").replace("\n", " ").trim();
    }

    private static String block(String raw) {
        if (raw == null || raw.isBlank()) return "（无）";
        return raw.replace("\r\n", "\n").trim();
    }

    private static String oneLine(String raw) {
        if (raw == null) return "";
        return raw.replace("\r", " ").replace("\n", " ").trim();
    }

    private static String ts(Instant instant) {
        return instant == null ? "—" : TS.format(instant);
    }

    private static String staleness(String raw) {
        return switch (raw == null ? "" : raw) {
            case "fresh" -> "未过期";
            case "stale" -> "已过期";
            default -> "未标注";
        };
    }
}
