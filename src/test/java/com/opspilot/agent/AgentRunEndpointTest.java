package com.opspilot.agent;

import com.opspilot.auth.JwtAuthFilter;
import com.opspilot.auth.JwtService;
import com.opspilot.auth.UserContext;
import com.opspilot.auth.UserStore;
import com.opspilot.config.OpsPilotProperties;
import com.opspilot.metrics.AuditService;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import javax.crypto.SecretKey;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * A3 §6：运行账本没有编辑/删除端点；读路径仍要求身份。
 * B14-OS AC1/AC4：finish 新字段（answer/refs/actions/trace）的 401/403/200/400/413 矩阵。
 */
class AgentRunEndpointTest {

    private static final String SECRET = "endpoint-b14-secret-endpoint-b14-secret";

    private final MockMvc mvc = MockMvcBuilders
            .standaloneSetup(new AgentRunController(mock(AgentRunService.class)))
            .build();

    private AgentRunService service;
    private MockMvc authed;

    @BeforeEach
    void setUp() {
        service = mock(AgentRunService.class);
        UserStore store = mock(UserStore.class);
        when(store.find("t1-alice")).thenReturn(
                new UserStore.User("t1-alice", "tenant-1", 3, "sre", false, 1));
        JwtAuthFilter filter = new JwtAuthFilter(
                new JwtService(new OpsPilotProperties(null, null, null,
                        new OpsPilotProperties.Jwt(SECRET, 3600), null, null, null, null)),
                store, mock(AuditService.class));
        authed = MockMvcBuilders.standaloneSetup(new AgentRunController(service))
                .addFilters(filter)
                .build();
    }

    private static String token() {
        SecretKey key = Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8));
        return Jwts.builder().subject("t1-alice").claim("role", "sre")
                .claim("auth_level", 3).claim("tenant_id", "tenant-1").claim("tver", 1)
                .expiration(new Date(System.currentTimeMillis() + 60_000))
                .signWith(key).compact();
    }

    private static AgentRunService.RunView doneView() {
        return new AgentRunService.RunView("run_1", "INC-1", AgentRun.STATUS_DONE, 2, 1,
                AgentRun.OUTCOME_DIAGNOSED, null, "agent-trace123", "t1-alice",
                Instant.parse("2026-12-13T00:00:00Z"), Instant.parse("2026-12-13T00:01:00Z"),
                List.of(), null);
    }

    @Test
    void runLedgerHasNoPutOrDelete() throws Exception {
        mvc.perform(delete("/api/v1/copilot/agent-runs/run_1"))
                .andExpect(status().isMethodNotAllowed());
        mvc.perform(put("/api/v1/copilot/agent-runs/run_1"))
                .andExpect(status().isMethodNotAllowed());
    }

    @Test
    void readsRequireIdentity() throws Exception {
        mvc.perform(get("/api/v1/copilot/incidents/INC-1/agent-runs"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/copilot/agent-runs/run_1"))
                .andExpect(status().isForbidden());
    }

    @Test
    void finishWithoutBearerIsUnauthorized() throws Exception {
        authed.perform(post("/api/v1/copilot/agent-runs/run_1/finish")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"done\",\"outcome\":\"diagnosed\"}"))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(service);
    }

    @Test
    void finishDeserializesResultFieldsAndReturnsView() throws Exception {
        when(service.finish(any(UserContext.class), eq("run_1"), any()))
                .thenReturn(doneView());

        authed.perform(post("/api/v1/copilot/agent-runs/run_1/finish")
                        .header("Authorization", "Bearer " + token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"done\",\"outcome\":\"diagnosed\","
                                + "\"answer\":\"连接池耗尽\","
                                + "\"refs\":[{\"breadcrumb\":\"ops/x#c1\","
                                + "\"service\":\"payment-service\",\"chunkId\":\"chunk-1\","
                                + "\"staleness\":\"fresh\"}],"
                                + "\"actions\":[{\"step\":\"查看\","
                                + "\"command\":\"kubectl get pods\"}],"
                                + "\"trace\":\"agent-trace123\"}"))
                .andExpect(status().isOk());

        ArgumentCaptor<AgentRunRequests.Finish> captor =
                ArgumentCaptor.forClass(AgentRunRequests.Finish.class);
        verify(service).finish(any(UserContext.class), eq("run_1"), captor.capture());
        AgentRunRequests.Finish finish = captor.getValue();
        assertEquals("done", finish.status());
        assertEquals("diagnosed", finish.outcome());
        assertEquals("连接池耗尽", finish.answer());
        assertEquals(1, finish.refs().size());
        assertEquals("payment-service", finish.refs().get(0).service());
        assertEquals(1, finish.actions().size());
        assertEquals("kubectl get pods", finish.actions().get(0).command());
        assertEquals("agent-trace123", finish.trace());
    }

    /** AC3：空 answer / 空 refs 的 done 由服务层 400，端点不得吞成 2xx。 */
    @Test
    void finishRejectsEmptyDoneAsBadRequest() throws Exception {
        when(service.finish(any(UserContext.class), eq("run_1"), any()))
                .thenThrow(new ResponseStatusException(
                        org.springframework.http.HttpStatus.BAD_REQUEST, "done 运行必须带非空 answer"));

        authed.perform(post("/api/v1/copilot/agent-runs/run_1/finish")
                        .header("Authorization", "Bearer " + token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"done\",\"outcome\":\"diagnosed\"}"))
                .andExpect(status().isBadRequest());
    }

    /** AC3：`refs:[null]` 反序列化后 null 项原样到达服务层，由服务层 400，端点不得吞成 2xx。 */
    @Test
    void finishKeepsNullRefElementForServiceToReject() throws Exception {
        when(service.finish(any(UserContext.class), eq("run_1"), any()))
                .thenThrow(new ResponseStatusException(
                        org.springframework.http.HttpStatus.BAD_REQUEST,
                        "result.refs 不能包含 null 项"));

        authed.perform(post("/api/v1/copilot/agent-runs/run_1/finish")
                        .header("Authorization", "Bearer " + token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"done\",\"outcome\":\"diagnosed\","
                                + "\"answer\":\"ok\",\"refs\":[null]}"))
                .andExpect(status().isBadRequest());

        ArgumentCaptor<AgentRunRequests.Finish> captor =
                ArgumentCaptor.forClass(AgentRunRequests.Finish.class);
        verify(service).finish(any(UserContext.class), eq("run_1"), captor.capture());
        assertEquals(1, captor.getValue().refs().size());
        assertNull(captor.getValue().refs().get(0),
                "Jackson 反序列化必须保留 null 项，交由服务层显式拒绝");
    }

    /** AC3：result_json 超 64KB 由服务层 413，端点必须原样透出。 */
    @Test
    void finishPropagatesPayloadTooLarge() throws Exception {
        when(service.finish(any(UserContext.class), eq("run_1"), any()))
                .thenThrow(new ResponseStatusException(
                        org.springframework.http.HttpStatus.PAYLOAD_TOO_LARGE,
                        "运行结果超过 64KB，拒绝写入"));

        authed.perform(post("/api/v1/copilot/agent-runs/run_1/finish")
                        .header("Authorization", "Bearer " + token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"done\",\"outcome\":\"diagnosed\","
                                + "\"answer\":\"ok\","
                                + "\"refs\":[{\"breadcrumb\":\"b\",\"service\":\"s\"}]}"))
                .andExpect(status().isPayloadTooLarge());
    }
}
