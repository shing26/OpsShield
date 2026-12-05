package com.opspilot.agent;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 有界排障能力探测（AC1）：四档判定必须与启动器的真实条件一致，且顺序固定——
 * 显式关闭优先，其次脚本，最后 Python。只读文件系统，不拉进程、不写库。
 */
class AgentRunCapabilityTest {

    @TempDir
    Path dir;

    @Test
    void capabilityReportsDisabledScriptMissingPythonMissingAndReady() throws Exception {
        Path script = Files.createFile(dir.resolve("agent_upstream_demo.py"));
        Path python = Files.createFile(dir.resolve("python"));
        Path missingPython = dir.resolve("no-such-python");
        Path missingScript = dir.resolve("no-such-script.py");

        // 1) 显式关闭优先于其它条件：脚本与 Python 都在，也只报 disabled。
        assertEquals(new AgentRunLauncher.Capability(false, "disabled"),
                launcher(false, script, python).capability());

        // 2) 脚本路径不是普通文件。
        assertEquals(new AgentRunLauncher.Capability(false, "script-missing"),
                launcher(true, missingScript, python).capability());

        // 3) Python 解析不到：用绝对路径指向不存在的文件，不依赖本机 PATH。
        assertEquals(new AgentRunLauncher.Capability(false, "python-missing"),
                launcher(true, script, missingPython).capability());

        // 4) 三个条件都满足。
        assertEquals(new AgentRunLauncher.Capability(true, ""),
                launcher(true, script, python).capability());
    }

    /** 能力探测不触碰 jwt/users，便捷构造传 null 即可。 */
    private static AgentRunLauncher launcher(boolean enabled, Path script, Path python) {
        return new AgentRunLauncher(null, null, enabled, python.toString(), script.toString(),
                "", "8081", 300);
    }
}
