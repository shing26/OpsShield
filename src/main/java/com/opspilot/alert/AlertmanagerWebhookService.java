package com.opspilot.alert;

import com.opspilot.auth.UserContext;
import com.opspilot.config.OpsPilotProperties;
import com.opspilot.gateway.ChatOrchestrator;
import com.opspilot.gateway.ChatSink;
import com.opspilot.gateway.DeliveryOutcome;
import com.opspilot.gateway.Meta;
import com.opspilot.gateway.dto.ChatRequest;
import com.opspilot.metrics.RequestIdFilter;
import com.opspilot.resilience.AdmissionGate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;

/**
 * Alertmanager 标准 webhook 的网关原生适配器（ADR-0058 / OS-ALERT-1）。
 *
 * <p><b>先落库、再诊断</b>：每条 firing 先写既有 {@code alert_intake}（firing + undiagnosed），
 * 再复用既有 {@link ChatOrchestrator}（准入/配额/收敛/检索/LLM/审计）异步诊断；诊断不可用
 * （准入/配额拒绝、RAG/LLM 失败、SOP、拒答）时告警仍保留且保持 undiagnosed，webhook 仍 200。
 * 诊断终态由 {@code ChatOrchestrator} 的告警 sink 包装回填，本类不自行判定已诊断。
 *
 * <p><b>resolved</b> 只关闭既有台账行、不提交诊断、不新建行；重复 resolved 幂等。
 * 多告警组按既有桥的「摊平」口径逐条独立处理（不互相压成一条），同组共用
 * {@code am-<32hex>} 关联 trace_id。
 */
@Service
public class AlertmanagerWebhookService {

    private static final Logger log = LoggerFactory.getLogger(AlertmanagerWebhookService.class);

    private static final ChatSink NOOP_SINK = new ChatSink() {
        @Override
        public void meta(Meta meta) {
        }

        @Override
        public void delta(String token) {
        }

        @Override
        public void deliver(DeliveryOutcome outcome) {
        }
    };

    private final AlertmanagerPayloadParser parser;
    private final AlertIntakeService intake;
    private final ChatOrchestrator orchestrator;
    private final AdmissionGate admission;
    private final OpsPilotProperties props;

    public AlertmanagerWebhookService(AlertmanagerPayloadParser parser, AlertIntakeService intake,
                                      ChatOrchestrator orchestrator, AdmissionGate admission,
                                      OpsPilotProperties props) {
        this.parser = parser;
        this.intake = intake;
        this.orchestrator = orchestrator;
        this.admission = admission;
        this.props = props;
    }

    public record Result(String alertId, String status, String outcome) {
    }

    public record WebhookResponse(
            int processed,
            int firing,
            int resolved,
            int skipped,
            int diagnosisSubmitted,
            boolean degraded,
            int derivedFingerprint,
            List<Result> results) {

        public Map<String, Object> toMap() {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("processed", processed);
            out.put("firing", firing);
            out.put("resolved", resolved);
            out.put("skipped", skipped);
            out.put("diagnosisSubmitted", diagnosisSubmitted);
            out.put("degraded", degraded);
            out.put("derivedFingerprint", derivedFingerprint);
            List<Map<String, Object>> rows = new ArrayList<>();
            for (Result r : results) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("alertId", r.alertId());
                row.put("status", r.status());
                row.put("outcome", r.outcome());
                rows.add(row);
            }
            out.put("results", rows);
            return out;
        }
    }

    public WebhookResponse handle(String rawBody) {
        AlertmanagerPayloadParser.ParsedPayload payload = parser.parse(rawBody);
        OpsPilotProperties.Alert.Webhook cfg = props.alert().webhook();
        if (!cfg.active()) {
            // Controller 已先判未启用；此处防御性兜底，绝不在无租户配置下写入。
            return new WebhookResponse(0, 0, 0, payload.skipped(), 0, true, 0, List.of());
        }
        String tenant = cfg.tenant();
        UserContext principal = new UserContext(cfg.subject(), "integration", cfg.authLevel(), tenant);
        int firing = 0;
        int resolved = 0;
        int submitted = 0;
        int derived = 0;
        List<Result> results = new ArrayList<>();

        for (AlertmanagerPayloadParser.ParsedAlert a : payload.alerts()) {
            if (a.derivedFingerprint()) derived++;
            if ("resolved".equals(a.status())) {
                resolved++;
                AlertIntakeService.ResolveOutcome outcome = intake.resolve(tenant, a.alertId());
                String name = switch (outcome) {
                    case RESOLVED -> "resolved";
                    case ALREADY_RESOLVED -> "already_resolved";
                    case UNKNOWN -> "unknown";
                };
                results.add(new Result(a.alertId(), "resolved", name));
                continue;
            }
            firing++;
            long generation = intake.recordFiring(tenant, a.alertId(), a.traceId(), a.query(),
                    a.service(), a.env(), a.errorCode());
            boolean accepted = submitDiagnosis(a, principal, generation);
            if (accepted) submitted++;
            results.add(new Result(a.alertId(), "firing",
                    accepted ? "accepted" : "accepted_undiagnosed"));
        }
        int processed = payload.alerts().size() + payload.skipped();
        return new WebhookResponse(processed, firing, resolved, payload.skipped(), submitted,
                payload.degraded(), derived, List.copyOf(results));
    }

    /**
     * 复用既有准入 + 配额 + 异步编排；任何提前拒绝/提交失败都只返回 false，告警已在台账里
     * 以 undiagnosed 保留，绝不向 Alertmanager 返回 5xx 触发整组重发风暴。
     */
    private boolean submitDiagnosis(AlertmanagerPayloadParser.ParsedAlert a, UserContext principal,
                                    long generation) {
        AdmissionGate.Permit permit = null;
        String previousTrace = MDC.get(RequestIdFilter.TRACE_KEY);
        try {
            permit = admission.tryAcquire(principal.tenantId());
            if (permit == null) {
                orchestrator.recordAdmissionRejected();
                return false;
            }
            orchestrator.precheck(principal);
            if (a.traceId() != null && !a.traceId().isBlank()) {
                MDC.put(RequestIdFilter.TRACE_KEY, a.traceId());
            }
            ChatRequest req = new ChatRequest(a.query(), "alert", a.service(), a.env(), a.alertId());
            orchestrator.submit(req, principal, NOOP_SINK, "alertmanager-webhook", permit, true,
                    generation);
            return true;
        } catch (RuntimeException e) {
            if (permit != null) permit.release();   // Permit.release 幂等；编排异常时兜底归还
            log.warn("alertmanager webhook diagnosis skipped (alert kept undiagnosed): "
                    + "alertId={} err={}", a.alertId(), e.toString());
            return false;
        } finally {
            if (a.traceId() != null && !a.traceId().isBlank()) {
                if (previousTrace == null) {
                    MDC.remove(RequestIdFilter.TRACE_KEY);
                } else {
                    MDC.put(RequestIdFilter.TRACE_KEY, previousTrace);
                }
            }
        }
    }
}
