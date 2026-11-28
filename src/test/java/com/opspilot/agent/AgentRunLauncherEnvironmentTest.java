package com.opspilot.agent;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** 编排器子进程环境必须最小化：只带启动变量，不带网关密钥。 */
class AgentRunLauncherEnvironmentTest {

    @Test
    void orchestratorEnvironmentDropsGatewaySecrets() {
        Map<String, String> parent = new HashMap<>();
        parent.put("JWT_SECRET", "jwt-secret");
        parent.put("H2_DB_PASSWORD", "db-password");
        parent.put("DASHSCOPE_API_KEY", "llm-key");
        parent.put("DEMO_PASSWORD", "demo-password");
        parent.put("OPSPILOT_AGENT_TOKEN", "inherited-token");
        parent.put("PYTHONPATH", "inherited-pythonpath");
        parent.put("Path", "C:\\Windows\\System32");
        parent.put("SystemRoot", "C:\\Windows");
        parent.put("TEMP", "C:\\Temp");

        Map<String, String> env = AgentRunLauncher.orchestratorEnvironment(
                parent, "short-lived-token", "http://127.0.0.1:8081");

        assertFalse(env.containsKey("JWT_SECRET"));
        assertFalse(env.containsKey("H2_DB_PASSWORD"));
        assertFalse(env.containsKey("DASHSCOPE_API_KEY"));
        assertFalse(env.containsKey("DEMO_PASSWORD"));
        assertFalse(env.containsKey("PYTHONPATH"));
        assertEquals("C:\\Windows\\System32", env.get("Path"));
        assertEquals("C:\\Windows", env.get("SystemRoot"));
        assertEquals("C:\\Temp", env.get("TEMP"));
        assertEquals("short-lived-token", env.get("OPSPILOT_AGENT_TOKEN"));
        assertEquals("http://127.0.0.1:8081", env.get("OPSPILOT_BASE"));
        assertEquals("utf-8", env.get("PYTHONIOENCODING"));
        assertEquals(Set.of("Path", "SystemRoot", "TEMP", "OPSPILOT_AGENT_TOKEN",
                "OPSPILOT_BASE", "PYTHONIOENCODING"), env.keySet());
    }
}
