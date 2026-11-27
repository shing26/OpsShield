package com.opspilot.incident;

import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.ObjectMapper;

import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 契约 §12：案例 append-only，没有编辑/删除端点。
 * 405 钉在路由层，避免以后有人加兜底映射把删除变成静默成功。
 */
class IncidentCaseEndpointTest {

    private final MockMvc mvc = MockMvcBuilders
            .standaloneSetup(new IncidentCaseController(mock(IncidentCaseService.class), new ObjectMapper()))
            .build();

    @Test
    void caseDeleteAndPutAreMethodNotAllowed() throws Exception {
        mvc.perform(delete("/api/v1/copilot/cases/case_1"))
                .andExpect(status().isMethodNotAllowed());
        mvc.perform(put("/api/v1/copilot/cases/case_1"))
                .andExpect(status().isMethodNotAllowed());
    }

    @Test
    void archiveEndpointHasNoDelete() throws Exception {
        mvc.perform(delete("/api/v1/copilot/incidents/INC-1/case"))
                .andExpect(status().isMethodNotAllowed());
    }

    @Test
    void readsStillRequireIdentity() throws Exception {
        // 反证：403 说明路由命中，405 不是「路径不存在」的假阳性。
        mvc.perform(get("/api/v1/copilot/cases")).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/copilot/incidents/INC-1/report")).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/copilot/incidents/INC-1/similar-cases")).andExpect(status().isForbidden());
    }
}
