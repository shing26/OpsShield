package com.opspilot.agent;

import com.opspilot.auth.JwtService;
import com.opspilot.auth.UserContext;
import com.opspilot.auth.UserStore;
import jakarta.annotation.PreDestroy;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 仓内 Python 编排器的启动器（A3 方案 A）。
 *
 * <p>只做三件事：为触发人签发短时 JWT、以固定参数拉起脚本、在进程退出时通知
 * 服务层收口。决策表、网关调用与步骤内容都在 Python 脚本里；Java 不持有任何
 * LLM 客户端或会话态。
 */
@Component
public class AgentRunLauncher {

    private static final Logger log = LoggerFactory.getLogger(AgentRunLauncher.class);

    /**
     * 子进程只继承启动解释器所需的系统变量；网关密钥（JWT_SECRET、DB 口令、模型 Key）
     * 一律不进入编排器，否则短时 JWT 就不再是子进程的唯一边界。
     */
    private static final Set<String> PASS_THROUGH_ENV = Set.of(
            "path", "systemroot", "systemdrive", "windir", "pathext", "comspec",
            "temp", "tmp", "userprofile", "appdata", "localappdata", "programdata",
            "homedrive", "homepath", "home", "lang", "lc_all");

    private final JwtService jwt;
    private final UserStore users;
    private final boolean enabled;
    private final String python;
    private final String script;
    private final String base;
    private final long tokenTtlSeconds;
    private final ExecutorService executor = Executors.newCachedThreadPool(task -> {
        Thread thread = new Thread(task, "agent-run-waiter");
        thread.setDaemon(true);
        return thread;
    });
    private final Map<String, Process> processes = new ConcurrentHashMap<>();
    private volatile boolean closing;

    public AgentRunLauncher(
            JwtService jwt,
            UserStore users,
            @Value("${opspilot.agent.orchestrator-enabled:true}") boolean enabled,
            @Value("${OPSPILOT_AGENT_PYTHON:}") String python,
            @Value("${OPSPILOT_AGENT_SCRIPT:offline/agent_upstream_demo.py}") String script,
            @Value("${OPSPILOT_AGENT_BASE:}") String base,
            @Value("${server.port:8081}") String port,
            @Value("${opspilot.agent.orchestrator-token-ttl-seconds:300}") long tokenTtlSeconds) {
        this.jwt = jwt;
        this.users = users;
        this.enabled = enabled;
        this.python = python == null ? "" : python.trim();
        this.script = script == null ? "" : script.trim();
        String configured = base == null ? "" : base.trim();
        this.base = configured.isEmpty() ? "http://127.0.0.1:" + port : configured;
        this.tokenTtlSeconds = tokenTtlSeconds;
    }

    /**
     * 只读能力探测结果：{@code supported=false} 时 {@code reason} 是
     * {@code disabled} / {@code script-missing} / {@code python-missing} 之一，可用时为空串。
     */
    public record Capability(boolean supported, String reason) {
    }

    /**
     * 探测本机是否具备启动有界排障的三个条件：未被显式关闭、编排器脚本是普通文件、
     * Python 解释器可解析。只读文件系统与 PATH，不拉进程、不写库，也不改变
     * {@link #launch} 的既有语义（enabled=false 仍留给外部接管 running）。
     */
    public Capability capability() {
        if (!enabled) {
            return new Capability(false, "disabled");
        }
        Path scriptPath = Path.of(script).toAbsolutePath().normalize();
        if (!Files.isRegularFile(scriptPath)) {
            return new Capability(false, "script-missing");
        }
        if (!pythonResolvable(resolvePython())) {
            return new Capability(false, "python-missing");
        }
        return new Capability(true, "");
    }

    /**
     * 拉起一次运行。返回 false 表示编排器被显式关闭；启动失败抛 {@link IOException}，
     * 由服务层把运行落 failed，绝不让 UI 留下无主的 running。
     */
    public boolean launch(AgentRun run, UserContext actor, Consumer<String> onExit)
            throws IOException {
        if (!enabled) return false;
        UserStore.User user = users.find(actor.sub());
        if (user == null) throw new IOException("触发账号不存在");
        Path scriptPath = Path.of(script).toAbsolutePath().normalize();
        if (!Files.isRegularFile(scriptPath)) {
            throw new IOException("编排器脚本不存在: " + scriptPath);
        }
        Path logPath = Path.of("logs", "agent-runs", run.runId() + ".log").toAbsolutePath();
        Files.createDirectories(logPath.getParent());
        String token = jwt.issue(actor.sub(), actor.role(), actor.tenantId(), actor.authLevel(),
                user.tokenVer(), tokenTtlSeconds);

        ProcessBuilder builder = new ProcessBuilder(resolvePython(), scriptPath.toString(),
                "--run-id", run.runId(), "--base", base);
        builder.environment().clear();
        builder.environment().putAll(orchestratorEnvironment(System.getenv(), token, base));
        builder.redirectErrorStream(true);
        builder.redirectOutput(logPath.toFile());
        Process process = builder.start();
        processes.put(run.runId(), process);
        executor.submit(() -> waitFor(process, run.runId(), onExit));
        log.info("agent run {} orchestrator started (pid={})", run.runId(), process.pid());
        return true;
    }

    /** 构造编排器子进程的最小环境：系统启动变量 + 本次运行的三项显式变量。 */
    static Map<String, String> orchestratorEnvironment(
            Map<String, String> parent, String token, String base) {
        Map<String, String> env = new LinkedHashMap<>();
        parent.forEach((key, value) -> {
            if (PASS_THROUGH_ENV.contains(key.toLowerCase(Locale.ROOT))) {
                env.put(key, value);
            }
        });
        env.put("OPSPILOT_AGENT_TOKEN", token);
        env.put("OPSPILOT_BASE", base);
        env.put("PYTHONIOENCODING", "utf-8");
        return env;
    }

    private void waitFor(Process process, String runId, Consumer<String> onExit) {
        int code = -1;
        try {
            code = process.waitFor();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            processes.remove(runId);
        }
        if (closing) return;
        String detail = code == 0
                ? "编排器退出但未写终态，运行落 failed"
                : "编排器进程异常退出（exit " + code + "），运行落 failed";
        onExit.accept(detail);
    }

    private String resolvePython() {
        if (!python.isEmpty()) return python;
        Path windows = Path.of("offline", ".venv", "Scripts", "python.exe");
        if (Files.isRegularFile(windows)) return windows.toString();
        Path unix = Path.of("offline", ".venv", "bin", "python");
        if (Files.isRegularFile(unix)) return unix.toString();
        return "python";
    }

    /**
     * 与 {@link #resolvePython()} 同口径的解析判定：绝对/带分隔符的路径按普通文件校验；
     * 裸命令名（如 {@code python}）在 PATH 里按同名可执行文件查找。只看文件系统，不执行。
     */
    private static boolean pythonResolvable(String candidate) {
        if (candidate == null || candidate.isBlank()) return false;
        Path path = Path.of(candidate);
        boolean pathShaped = path.isAbsolute()
                || candidate.indexOf('/') >= 0 || candidate.indexOf('\\') >= 0;
        if (pathShaped) {
            return Files.isRegularFile(path);
        }
        String searchPath = System.getenv("PATH");
        if (searchPath == null || searchPath.isBlank()) return false;
        List<String> names = executableNames(candidate);
        for (String dir : searchPath.split(File.pathSeparator)) {
            if (dir.isBlank()) continue;
            for (String name : names) {
                try {
                    if (Files.isRegularFile(Path.of(dir, name))) return true;
                } catch (RuntimeException ignored) {
                    // 非法 PATH 片段（空字符等）不参与判定，也不影响其余片段。
                }
            }
        }
        return false;
    }

    /** Windows 下 PATH 里的命令带扩展名；PATHEXT 缺失时退回常见三种。 */
    private static List<String> executableNames(String command) {
        List<String> names = new ArrayList<>();
        names.add(command);
        if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) {
            String pathext = System.getenv("PATHEXT");
            String[] exts = pathext == null || pathext.isBlank()
                    ? new String[] {".exe", ".cmd", ".bat"}
                    : pathext.split(";");
            for (String ext : exts) {
                if (!ext.isBlank()) names.add(command + ext.trim().toLowerCase(Locale.ROOT));
            }
        }
        return names;
    }

    @PreDestroy
    void shutdown() {
        closing = true;
        processes.values().forEach(Process::destroy);
        executor.shutdownNow();
    }
}
