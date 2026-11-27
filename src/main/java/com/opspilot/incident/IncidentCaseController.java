package com.opspilot.incident;

import com.opspilot.auth.JwtAuthFilter;
import com.opspilot.auth.UserContext;
import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 复盘报告与案例库端点（JWT 守卫内）。
 *
 * <p>刻意只有 GET / POST：案例 append-only，没有编辑与删除端点（契约 §12）。
 */
@RestController
@RequestMapping("/api/v1/copilot")
public class IncidentCaseController {

    private final IncidentCaseService cases;
    private final ObjectMapper json;

    public IncidentCaseController(IncidentCaseService cases, ObjectMapper json) {
        this.cases = cases;
        this.json = json;
    }

    @GetMapping("/incidents/{id}/report")
    public Map<String, Object> preview(@PathVariable String id, HttpServletRequest http) {
        IncidentCaseService.Preview p = cases.preview(user(http), id);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("incidentId", p.incidentId());
        out.put("title", p.title());
        out.put("markdown", p.markdown());
        out.put("generatedAt", p.generatedAt());
        out.put("sourceClosedAt", p.sourceClosedAt());
        out.put("archivedCaseId", p.archivedCaseId());
        out.put("reportSha256", p.reportSha256());
        return out;
    }

    @PostMapping("/incidents/{id}/case")
    public ResponseEntity<Map<String, Object>> archive(@PathVariable String id,
                                                       @RequestBody(required = false) IncidentCaseRequests.Archive req,
                                                       HttpServletRequest http) {
        String title = req == null ? null : req.title();
        List<String> tags = req == null ? null : req.tags();
        Boolean confirm = req == null ? null : req.confirm();
        IncidentCaseService.Archived a = cases.archive(user(http), id, title, tags, confirm);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("caseId", a.caseId());
        out.put("incidentId", a.incidentId());
        out.put("title", a.title());
        out.put("reportSha256", a.reportSha256());
        out.put("createdAt", a.createdAt());
        return ResponseEntity.status(a.created() ? HttpStatus.CREATED : HttpStatus.OK).body(out);
    }

    @GetMapping("/cases")
    public Map<String, Object> list(@RequestParam(name = "q", required = false) String q,
                                    @RequestParam(name = "service", required = false) String service,
                                    @RequestParam(name = "errorCode", required = false) String errorCode,
                                    @RequestParam(name = "limit", required = false) String limit,
                                    HttpServletRequest http) {
        List<Map<String, Object>> rows = cases.list(user(http), q, service, errorCode, limit).stream()
                .map(this::summaryView).toList();
        return Map.of("cases", rows, "count", rows.size());
    }

    @GetMapping("/cases/{caseId}")
    public Map<String, Object> get(@PathVariable String caseId, HttpServletRequest http) {
        IncidentCase c = cases.getCase(user(http), caseId);
        Map<String, Object> out = new LinkedHashMap<>(summaryView(c.summary()));
        out.put("symptom", c.symptom());
        out.put("reportMd", c.reportMd());
        return out;
    }

    @GetMapping("/incidents/{id}/similar-cases")
    public Map<String, Object> similar(@PathVariable String id,
                                       @RequestParam(name = "limit", required = false) String limit,
                                       HttpServletRequest http) {
        List<Map<String, Object>> rows = cases.similar(user(http), id, limit).stream()
                .map(this::summaryView).toList();
        return Map.of("cases", rows, "count", rows.size());
    }

    private Map<String, Object> summaryView(IncidentCase.Summary s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("caseId", s.caseId());
        m.put("incidentId", s.incidentId());
        m.put("sourceClosedAt", s.sourceClosedAt());
        m.put("title", s.title());
        m.put("service", s.service());
        m.put("errorCode", s.errorCode());
        m.put("env", s.env());
        m.put("rootCause", s.rootCause());
        m.put("resolution", s.resolution());
        m.put("reportSha256", s.reportSha256());
        m.put("tags", tags(s.tagsJson()));
        m.put("createdBy", s.createdBy());
        m.put("createdAt", s.createdAt());
        return m;
    }

    /** tags_json 是存储形态；对外给数组，避免前端再解析一次 JSON 字符串。 */
    private List<String> tags(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        try {
            JsonNode node = json.readTree(raw);
            if (!node.isArray()) return List.of();
            List<String> out = new ArrayList<>();
            node.forEach(t -> out.add(t.asText()));
            return out;
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    private UserContext user(HttpServletRequest http) {
        UserContext u = JwtAuthFilter.from(http);
        if (u == null) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "缺少身份上下文");
        return u;
    }
}
