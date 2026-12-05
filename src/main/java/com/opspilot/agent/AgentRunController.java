package com.opspilot.agent;

import com.opspilot.auth.JwtAuthFilter;
import com.opspilot.auth.UserContext;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * 有界排障运行端点（JWT 守卫内）。
 *
 * <p>触发/回调/接管都在这里；网关请求路径没有决策表。案例归档仍走既有
 * {@code POST /incidents/{id}/case}，本控制器不新增写案例入口。
 */
@RestController
@RequestMapping("/api/v1/copilot")
public class AgentRunController {

    private final AgentRunService service;
    private final AgentRunLauncher launcher;

    /**
     * Spring 注入用构造：能力探测要读启动器配置。
     *
     * <p>显式 {@code @Autowired}：本类另有给既有端点测试的单参便捷构造，
     * Spring 无法自行判定该用哪个——不标注时多构造器的 bean 创建会失败。
     */
    @Autowired
    public AgentRunController(AgentRunService service, AgentRunLauncher launcher) {
        this.service = service;
        this.launcher = launcher;
    }

    /** 单测便捷构造：既有端点测试只验证读写路径与身份闸，不探测能力。 */
    public AgentRunController(AgentRunService service) {
        this(service, null);
    }

    @PostMapping("/incidents/{id}/agent-runs")
    public ResponseEntity<AgentRunService.RunView> create(
            @PathVariable String id,
            @RequestBody(required = false) AgentRunRequests.Create req,
            @RequestHeader(name = "X-Trace-Id", required = false) String traceId,
            HttpServletRequest http) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(service.create(user(http), id, req, traceId));
    }

    /** 只读能力探测：界面据此决定是否露出「启动有界排障」，不拉进程、不写库。 */
    @GetMapping("/agent-runs/capability")
    public AgentRunLauncher.Capability capability(HttpServletRequest http) {
        user(http);
        if (launcher == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "能力探测未装配");
        }
        return launcher.capability();
    }

    @GetMapping("/incidents/{id}/agent-runs")
    public Map<String, Object> list(@PathVariable String id,
                                    @RequestParam(name = "limit", required = false) String limit,
                                    HttpServletRequest http) {
        List<AgentRunService.RunSummary> rows = service.list(user(http), id, limit);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("runs", rows);
        out.put("count", rows.size());
        return out;
    }

    @GetMapping("/agent-runs/{runId}")
    public AgentRunService.RunView get(@PathVariable String runId, HttpServletRequest http) {
        return service.get(user(http), runId);
    }

    @PostMapping("/agent-runs/{runId}/steps")
    public AgentRunService.RunView step(@PathVariable String runId,
                                        @RequestBody(required = false) AgentRunRequests.Step req,
                                        HttpServletRequest http) {
        return service.appendStep(user(http), runId, req);
    }

    @PostMapping("/agent-runs/{runId}/finish")
    public AgentRunService.RunView finish(@PathVariable String runId,
                                          @RequestBody(required = false) AgentRunRequests.Finish req,
                                          HttpServletRequest http) {
        return service.finish(user(http), runId, req);
    }

    @PostMapping("/agent-runs/{runId}/handoff")
    public AgentRunService.RunView handoff(@PathVariable String runId,
                                           @RequestBody(required = false) AgentRunRequests.Handoff req,
                                           HttpServletRequest http) {
        return service.handoff(user(http), runId, req);
    }

    private UserContext user(HttpServletRequest http) {
        UserContext u = JwtAuthFilter.from(http);
        if (u == null) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "缺少身份上下文");
        return u;
    }
}
