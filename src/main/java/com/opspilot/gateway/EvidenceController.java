package com.opspilot.gateway;

import com.opspilot.auth.JwtAuthFilter;
import com.opspilot.auth.UserContext;
import com.opspilot.metrics.AuditService;
import com.opspilot.retrieval.DocumentLifecycle;
import com.opspilot.retrieval.ScoredChunk;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * 证据正文下钻：单条只读端点（契约 §2）。
 *
 * <p>路径固定在 {@code /api/v1/copilot} 下，自动继承 {@link JwtAuthFilter} 的守卫；控制器内再按
 * {@code SearchController} 现有兜底拦 {@code authLevel < 1}（防绕过 filter 的直调路径）。
 *
 * <p><b>三种 404 必须同形</b>：chunk 不存在 / 跨租户 / 越级都回 {@code {"status":"missing","chunk_id":...}}，
 * 不让调用方从响应区分原因——否则端点就成了跨租户与密级的枚举器。归档文档不是 404：
 * {@code doc_status=archived} 正常 200（ADR-0051 的复核口径）。
 *
 * <p><b>审计</b>：仅 200 落 {@code ev=evidence_read}，query 为 chunkId；400/403/404 不落。
 * 正文绝不进审计——{@code AuditService.log} 没有正文参数，这里也不传。
 */
@RestController
@RequestMapping("/api/v1/copilot")
public class EvidenceController {

    private final EvidenceService evidence;
    private final AuditService audit;

    public EvidenceController(EvidenceService evidence, AuditService audit) {
        this.evidence = evidence;
        this.audit = audit;
    }

    @GetMapping("/evidence")
    public ResponseEntity<Map<String, Object>> evidence(
            @RequestParam(value = "chunk_id", required = false) String chunkId,
            HttpServletRequest http) {
        UserContext user = JwtAuthFilter.from(http);
        if (user == null || user.authLevel() < 1) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "auth_level 非法（须 >=1）");
        }
        if (chunkId == null || chunkId.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "chunk_id 不能为空");
        }

        long t0 = System.nanoTime();
        ScoredChunk chunk;
        try {
            chunk = evidence.byChunkIdForEvidence(chunkId, user.tenantId(), user.authLevel());
        } catch (Exception e) {
            // 存储不可用时必须显式 503：回退成 404 会把「ES 挂了」伪装成「引用失效」。
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "证据存储暂不可用");
        }
        if (chunk == null || chunk.authLevel() > user.authLevel()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(missing(chunkId));
        }

        long tookMs = (System.nanoTime() - t0) / 1_000_000L;
        // 与 SearchController 同一写法：单一 entry、无正文参数。
        audit.log(user, "evidence_read", "evidence-api", "manual", chunkId, null, "none",
                null, false, chunk.authLevel(), tookMs, null, null, null, null);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "ok");
        out.put("chunk_id", chunkId);
        out.put("doc_id", chunk.docId());
        out.put("type", chunk.type());
        out.put("text", chunk.text());
        out.put("breadcrumb", chunk.breadcrumb());
        out.put("service", chunk.service());
        out.put("auth_level", chunk.authLevel());
        out.put("doc_status", normalizedStatus(chunk.docStatus()));
        out.put("doc_digest", chunk.docDigest());
        out.put("reviewed_at", chunk.reviewedAt());
        out.put("doc_version", chunk.docVersion());
        out.put("truncated", false);
        return ResponseEntity.ok(out);
    }

    /** 404 的唯一形状：三种原因（不存在 / 跨租户 / 越级）不得可区分。 */
    private static Map<String, Object> missing(String chunkId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "missing");
        body.put("chunk_id", chunkId);
        return body;
    }

    /** 源为 null 时归一为 active（与 {@link DocumentLifecycle} 的缺省口径一致）。 */
    private static String normalizedStatus(String docStatus) {
        return docStatus == null || docStatus.isBlank() ? DocumentLifecycle.ACTIVE : docStatus;
    }
}
