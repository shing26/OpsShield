package com.opspilot.incident;

import java.time.Instant;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.*;

/**
 * AC-1 / AC-2：同一事故快照 + 固定时钟，报告必须字节一致；八段必须齐全，
 * 且不能把客户端可改的未校验正文混进报告。
 */
class IncidentReportRendererTest {

    private static final Instant FIXED = Instant.parse("2026-11-28T02:00:00Z");
    private static final ObjectMapper JSON = new ObjectMapper();
    private final IncidentReportRenderer renderer = new IncidentReportRenderer(JSON);

    private static Incident incident(String diagnosis, String timeline) {
        Instant created = Instant.parse("2026-11-20T08:00:00Z");
        Instant closed = Instant.parse("2026-11-20T09:30:00Z");
        return new Incident("INC-R1", "tenant-1", "cid-r1", "支付网关 502 突增",
                "支付回调大量超时，502 占比 37%", "payment-service", "50041_PAY_GATEWAY_502",
                "prod", "alert-1", "alert", "P1", "closed", "t1-bob", "t1-alice",
                created, closed, closed, "t1-bob", "扩容连接池并回滚配置后恢复",
                diagnosis, timeline, closed, "ok");
    }

    private static String diagnosis(int refs, int actions) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"answer\":\"## 问题定位\\n连接池耗尽导致 502。\\n\\n## 处置\\n扩容并回滚。\",\"refs\":[");
        for (int i = 0; i < refs; i++) {
            if (i > 0) sb.append(',');
            sb.append("{\"chunkId\":\"chunk-").append(i).append("\",\"docId\":\"runbook-")
                    .append(i).append("\",\"docDigest\":\"sha-").append(i)
                    .append("\",\"docVersion\":2,\"docStatus\":\"archived")
                    .append("\",\"service\":\"payment-service\",\"staleness\":\"fresh\",")
                    .append("\"reviewedAt\":\"2026-11-01\",\"breadcrumb\":\"排查步骤 > 第")
                    .append(i + 1).append("步\"}");
        }
        sb.append("],\"actions\":[");
        for (int i = 0; i < actions; i++) {
            if (i > 0) sb.append(',');
            sb.append("{\"n\":").append(i + 1).append(",\"step\":\"查看连接数\",\"command\":\"kubectl exec pod-")
                    .append(i).append(" -- jcmd 1 VM.native_memory\",\"breadcrumb\":\"Runbook\",")
                    .append("\"service\":\"payment-service\"}");
        }
        sb.append("],\"meta\":{\"gate\":\"none\",\"ms\":1234}}");
        return sb.toString();
    }

    private static String timeline(int count) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < count; i++) {
            if (i > 0) sb.append(',');
            sb.append("{\"at\":\"2026-11-20T09:").append(String.format("%02d", i % 60))
                    .append(":00Z\",\"kind\":\"diagnosis\",\"text\":\"事件 ").append(i)
                    .append("\",\"meta\":\"m").append(i).append("\"}");
        }
        return sb.append(']').toString();
    }

    @Test
    void sameSnapshotAndClockProducesIdenticalBytes() throws Exception {
        Incident inc = incident(diagnosis(2, 1), timeline(3));
        JsonNode node = JSON.readTree(inc.diagnosisJson());

        String a = renderer.render(inc, FIXED, node);
        String b = renderer.render(inc, FIXED, node);

        assertEquals(a, b, "同一快照 + 同一时钟必须字节一致");
        assertTrue(IncidentReportRenderer.utf8Length(a) < IncidentReportRenderer.MAX_REPORT_BYTES);
    }

    @Test
    void reportContainsAllEightSectionsAndSnapshotCounts() throws Exception {
        Incident inc = incident(diagnosis(3, 2), timeline(2));
        String md = renderer.render(inc, FIXED, JSON.readTree(inc.diagnosisJson()));

        for (String section : new String[]{"## 1. 元数据", "## 2. 症状", "## 3. 诊断结论",
                "## 4. 证据（3 条）", "## 5. 只读命令（2 条，网关不执行）",
                "## 6. 处置时间线（最近 20 条）", "## 7. 结单结论", "## 8. 边界声明"}) {
            assertTrue(md.contains(section), "缺少段落：" + section);
        }
        assertTrue(md.contains("chunk-0") && md.contains("chunk-2"), "引用必须逐条列出");
        assertTrue(md.contains("runbook-0（v2 · archived）@sha-0"),
                "复盘报告必须显示版本标签与归档状态；实际：\n" + md);
        assertTrue(md.contains("kubectl exec pod-0"), "只读命令必须逐条列出");
        assertTrue(md.contains("扩容连接池并回滚配置后恢复"), "结单结论必须写入报告");
        assertEquals(64, renderer.sha256(md).length());
    }

    @Test
    void timelineKeepsOnlyLastTwentyEvents() {
        Incident inc = incident(diagnosis(1, 1), timeline(25));
        String md = renderer.render(inc, FIXED, new ObjectMapper().readTree(inc.diagnosisJson()));
        long rendered = md.lines().filter(l -> l.startsWith("- 2026-11-20T09:")).count();
        assertEquals(20, rendered, "时间线只保留最近 20 条");
        assertFalse(md.contains("事件 4\n"), "最早的 5 条必须被截掉");
        assertTrue(md.contains("事件 24"), "最新一条必须在报告里");
    }

    /** B14-OS AC5/AC6：运行结果回退快照（breadcrumb/service 型 refs + meta.source）与渲染器兼容。 */
    @Test
    void runResultFallbackSnapshotRendersWithSourceLabel() throws Exception {
        Incident inc = incident(null, timeline(1));
        JsonNode snapshot = JSON.readTree("{\"answer\":\"【来源：有界运行结果（非聊天诊断）】\\n"
                + "连接池耗尽，扩容并回滚。\",\"refs\":[{\"breadcrumb\":\"排查步骤 > 第1步\","
                + "\"service\":\"payment-service\",\"chunkId\":\"chunk-1\",\"staleness\":\"fresh\"}],"
                + "\"actions\":[{\"step\":\"查看连接数\",\"command\":\"kubectl get pods\"}],"
                + "\"meta\":{\"gate\":\"none\",\"source\":\"agent_run\",\"trace\":\"agent-trace123\"}}");

        String md = renderer.render(inc, FIXED, snapshot);
        assertTrue(md.contains("【来源：有界运行结果（非聊天诊断）】"));
        assertTrue(md.contains("## 4. 证据（1 条）"));
        assertTrue(md.contains("排查步骤 > 第1步"), "回退快照的 breadcrumb 必须可渲染");
        assertTrue(md.contains("kubectl get pods"), "回退快照的只读命令必须可渲染");
        assertEquals(renderer.render(inc, FIXED, snapshot), md, "同一快照与时钟必须字节一致");
    }

}
