package com.opspilot.agent;

import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** A3 §6：运行账本没有编辑/删除端点；读路径仍要求身份。 */
class AgentRunEndpointTest {

    private final MockMvc mvc = MockMvcBuilders
            .standaloneSetup(new AgentRunController(mock(AgentRunService.class)))
            .build();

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
}
