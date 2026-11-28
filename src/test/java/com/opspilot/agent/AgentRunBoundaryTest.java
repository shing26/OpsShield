package com.opspilot.agent;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A3 边界静态证据：agent 包只记账，不带 LLM 循环、不写案例、没有删除入口。
 *
 * <p>这是构造性检查的补充，不是替代运行时测试：它防的是「以后有人顺手把
 * archive/LLM 客户端塞进运行路径」。
 */
class AgentRunBoundaryTest {

    private static final Path AGENT_SRC = Path.of("src", "main", "java", "com", "opspilot", "agent");

    private static String allSources() throws IOException {
        try (var stream = Files.walk(AGENT_SRC)) {
            return stream.filter(p -> p.toString().endsWith(".java"))
                    .map(p -> {
                        try {
                            return Files.readString(p);
                        } catch (IOException e) {
                            throw new RuntimeException(e);
                        }
                    })
                    .reduce("", (a, b) -> a + "\n" + b);
        }
    }

    @Test
    void agentPackageDoesNotCallLlmOrArchive() throws IOException {
        String src = allSources();
        assertFalse(src.contains("IncidentCaseService"), "agent 包不得依赖案例服务");
        assertFalse(src.contains("cases.archive"), "agent 包不得调用归档");
        assertFalse(src.contains("LlmClient"), "agent 包不得持有 LLM 客户端");
        assertFalse(src.contains("ChatClient"), "agent 包不得持有聊天客户端");
        assertFalse(src.contains("tool_calls"), "agent 包不得引入 tool-calling 字段");
    }

    @Test
    void controllerHasNoDeleteOrPutMapping() throws IOException {
        String controller = Files.readString(AGENT_SRC.resolve("AgentRunController.java"));
        assertFalse(controller.contains("@DeleteMapping"));
        assertFalse(controller.contains("@PutMapping"));
    }

    @Test
    void migrationHasNoDeleteStatement() throws IOException {
        String sql = Files.readString(Path.of("src", "main", "resources", "db", "migration",
                "V15__agent_runs.sql"));
        List<String> lines = sql.lines()
                .map(String::trim)
                .filter(l -> l.toUpperCase(java.util.Locale.ROOT).startsWith("DELETE"))
                .toList();
        assertTrue(lines.isEmpty(), "V15 不得包含删除语句");
    }
}
