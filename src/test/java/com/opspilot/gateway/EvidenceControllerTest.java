package com.opspilot.gateway;

import com.opspilot.auth.UserContext;
import com.opspilot.metrics.AuditService;
import com.opspilot.retrieval.ScoredChunk;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 证据下钻端点的边界锁（契约 §2 / §4）。
 *
 * <p>核心不变式：三种 404 原因响应体完全一致（防枚举）；400/403/404 不落审计；成功读取落
 * {@code evidence_read} 且 query=chunkId、正文不进审计；archived 正常 200。
 */
class EvidenceControllerTest {

    private static final String BODY = "完整正文 :: / 中文 与空格（不得进审计）";

    private final EvidenceService svc = mock(EvidenceService.class);
    private final AuditService audit = mock(AuditService.class);
    private final EvidenceController controller = new EvidenceController(svc, audit);

    private static MockHttpServletRequest withUser(int level) {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setAttribute(UserContext.REQUEST_ATTR, new UserContext("u", "sre", level, "tenant-demo"));
        return req;
    }

    private static ScoredChunk chunk(String chunkId, int authLevel, String docStatus) {
        return new ScoredChunk(chunkId, "doc-1", "markdown", BODY, "Ops > svc > 排查",
                "pay-service", List.of(), authLevel,
                "a1b2c3d4e5f6", "2026-09-16", 3, docStatus,
                new ScoredChunk.Scores(0, 0, 0, 0));
    }

    @Test
    void noUserAndNonPositiveLevelAreForbidden() {
        var noUser = assertThrows(ResponseStatusException.class,
                () -> controller.evidence("c-1", new MockHttpServletRequest()));
        assertEquals(HttpStatus.FORBIDDEN, noUser.getStatusCode());

        var zero = assertThrows(ResponseStatusException.class,
                () -> controller.evidence("c-1", withUser(0)));
        assertEquals(HttpStatus.FORBIDDEN, zero.getStatusCode());

        verifyNoInteractions(svc, audit);
    }

    @Test
    void missingOrBlankChunkIdIsBadRequestWithoutStorageOrAudit() {
        for (String id : new String[]{null, "", "   "}) {
            var ex = assertThrows(ResponseStatusException.class,
                    () -> controller.evidence(id, withUser(2)), "chunk_id=" + id);
            assertEquals(HttpStatus.BAD_REQUEST, ex.getStatusCode());
        }
        verifyNoInteractions(svc, audit);
    }

    @Test
    void successReturnsAllFieldsAndAuditsWithoutBody() throws Exception {
        String chunkId = "svc::GET /orders/{id} 中文";
        when(svc.byChunkIdForEvidence(chunkId, "tenant-demo", 2))
                .thenReturn(chunk(chunkId, 2, "active"));

        ResponseEntity<Map<String, Object>> resp = controller.evidence(chunkId, withUser(2));

        assertEquals(HttpStatus.OK, resp.getStatusCode());
        Map<String, Object> b = resp.getBody();
        assertNotNull(b);
        assertEquals("ok", b.get("status"));
        assertEquals(chunkId, b.get("chunk_id"));
        assertEquals("doc-1", b.get("doc_id"));
        assertEquals("markdown", b.get("type"));
        assertEquals(BODY, b.get("text"), "正文必须逐字返回，不截断不脱敏");
        assertEquals("Ops > svc > 排查", b.get("breadcrumb"));
        assertEquals("pay-service", b.get("service"));
        assertEquals(2, b.get("auth_level"));
        assertEquals("active", b.get("doc_status"));
        assertEquals("a1b2c3d4e5f6", b.get("doc_digest"));
        assertEquals("2026-09-16", b.get("reviewed_at"), "reviewed_at 原样字符串，不重新格式化");
        assertEquals(3, b.get("doc_version"));
        assertEquals(false, b.get("truncated"));

        verify(svc).byChunkIdForEvidence(chunkId, "tenant-demo", 2);
        verify(audit, times(1)).log(any(), any(), any(), any(), any(), any(), any(), any(),
                anyBoolean(), anyInt(), anyLong(), any(), any(), any(), any());
        Object[] args = mockingDetails(audit).getInvocations().iterator().next().getArguments();
        assertEquals("evidence_read", args[1]);
        assertEquals("evidence-api", args[2]);
        assertEquals(chunkId, args[4], "审计 query 必须是 chunkId");
        assertFalse(Arrays.stream(args).anyMatch(a -> a instanceof String s && s.contains(BODY)),
                "审计不得记录正文");
    }

    /**
     * 三种 404 原因（不存在 / 跨租户 / 越级）在服务层收敛为 null，控制器只能给出同一个响应体。
     * 这里直接对三种输入各调一次并逐字节比较。
     */
    @Test
    void allMissingReasonsShareOneResponseBody() throws Exception {
        when(svc.byChunkIdForEvidence(anyString(), anyString(), anyInt())).thenReturn(null);

        ResponseEntity<Map<String, Object>> missing =
                controller.evidence("c-missing", withUser(2));
        ResponseEntity<Map<String, Object>> crossTenant =
                controller.evidence("c-cross-tenant", withUser(2));
        ResponseEntity<Map<String, Object>> overLevel =
                controller.evidence("c-over-level", withUser(1));

        for (var r : List.of(missing, crossTenant, overLevel)) {
            assertEquals(HttpStatus.NOT_FOUND, r.getStatusCode());
            assertEquals(2, r.getBody().size(), "404 体只有 status 与 chunk_id");
            assertEquals("missing", r.getBody().get("status"));
        }
        assertEquals(Map.of("status", "missing", "chunk_id", "c-missing"), missing.getBody());
        assertEquals(Map.of("status", "missing", "chunk_id", "c-cross-tenant"), crossTenant.getBody());
        assertEquals(Map.of("status", "missing", "chunk_id", "c-over-level"), overLevel.getBody());
        verifyNoInteractions(audit);
    }

    @Test
    void archivedChunkIsServedWithArchivedStatus() throws Exception {
        String chunkId = "c-archived";
        when(svc.byChunkIdForEvidence(chunkId, "tenant-demo", 2))
                .thenReturn(chunk(chunkId, 1, "archived"));

        ResponseEntity<Map<String, Object>> resp = controller.evidence(chunkId, withUser(2));

        assertEquals(HttpStatus.OK, resp.getStatusCode());
        assertEquals("archived", resp.getBody().get("doc_status"));
        assertEquals(BODY, resp.getBody().get("text"));
        verify(audit, times(1)).log(any(), any(), any(), any(), any(), any(), any(), any(),
                anyBoolean(), anyInt(), anyLong(), any(), any(), any(), any());
    }

    @Test
    void storageFailureBecomes503AndIsNotAudited() throws Exception {
        when(svc.byChunkIdForEvidence(anyString(), anyString(), anyInt()))
                .thenThrow(new java.io.IOException("es down"));
        var ex = assertThrows(ResponseStatusException.class,
                () -> controller.evidence("c-1", withUser(2)));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, ex.getStatusCode());
        verifyNoInteractions(audit);
    }
}
