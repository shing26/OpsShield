package com.opspilot.incident;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/**
 * 案例库存储（V14）。所有读写都带 tenant；没有 update/delete 方法——
 * append-only 不是纪律，是这一层没有那个入口。
 */
@Repository
public class IncidentCaseStore {

    private static final RowMapper<IncidentCase> MAPPER = (ResultSet rs, int i) -> new IncidentCase(
            rs.getString("case_id"),
            rs.getString("tenant"),
            rs.getString("incident_id"),
            instant(rs, "source_closed_at"),
            rs.getString("title"),
            rs.getString("service"),
            rs.getString("error_code"),
            rs.getString("env"),
            rs.getString("symptom"),
            rs.getString("root_cause"),
            rs.getString("resolution"),
            rs.getString("report_md"),
            rs.getString("report_sha256"),
            rs.getString("tags_json"),
            rs.getString("created_by"),
            instant(rs, "created_at"));

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp ts = rs.getTimestamp(column);
        return ts == null ? null : ts.toInstant();
    }

    private static String like(String raw) {
        String escaped = raw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
        return "%" + escaped.toLowerCase(java.util.Locale.ROOT) + "%";
    }

    private final JdbcTemplate jdbc;

    public IncidentCaseStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<IncidentCase> find(String tenant, String caseId) {
        List<IncidentCase> rows = jdbc.query(
                "SELECT * FROM incident_cases WHERE tenant = ? AND case_id = ?", MAPPER, tenant, caseId);
        return rows.stream().findFirst();
    }

    public Optional<IncidentCase> findByPeriod(String tenant, String incidentId, Instant sourceClosedAt) {
        List<IncidentCase> rows = jdbc.query(
                "SELECT * FROM incident_cases WHERE tenant = ? AND incident_id = ? AND source_closed_at = ?",
                MAPPER, tenant, incidentId, Timestamp.from(sourceClosedAt));
        return rows.stream().findFirst();
    }

    public void insert(IncidentCase c) {
        jdbc.update("INSERT INTO incident_cases (case_id, tenant, incident_id, source_closed_at, title,"
                        + " service, error_code, env, symptom, root_cause, resolution, report_md,"
                        + " report_sha256, tags_json, created_by, created_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                c.caseId(), c.tenant(), c.incidentId(), Timestamp.from(c.sourceClosedAt()),
                c.title(), c.service(), c.errorCode(), c.env(), c.symptom(), c.rootCause(),
                c.resolution(), c.reportMd(), c.reportSha256(), c.tagsJson(), c.createdBy(),
                Timestamp.from(c.createdAt()));
    }

    /** 案例库检索：q 只匹配 title/symptom，service/errorCode 精确匹配，全部可叠加。 */
    public List<IncidentCase.Summary> search(String tenant, String q, String service, String errorCode, int limit) {
        StringBuilder sql = new StringBuilder("SELECT * FROM incident_cases WHERE tenant = ?");
        List<Object> args = new ArrayList<>();
        args.add(tenant);
        if (q != null && !q.isBlank()) {
            String pattern = like(q.trim());
            sql.append(" AND (LOWER(title) LIKE ? ESCAPE '\\' OR LOWER(symptom) LIKE ? ESCAPE '\\')");
            args.add(pattern);
            args.add(pattern);
        }
        if (service != null && !service.isBlank()) {
            sql.append(" AND service = ?");
            args.add(service.trim());
        }
        if (errorCode != null && !errorCode.isBlank()) {
            sql.append(" AND error_code = ?");
            args.add(errorCode.trim());
        }
        sql.append(" ORDER BY created_at DESC, case_id DESC LIMIT ?");
        args.add(limit);
        return jdbc.query(sql.toString(), MAPPER, args.toArray()).stream()
                .map(IncidentCase::summary).toList();
    }

    /**
     * 相似案例：service / errorCode 逐项精确匹配并 AND 组合；两者都为空时由调用方直接返回空列表，
     * 这里不再做一次全租户扫描。排除来源事故自身。
     */
    public List<IncidentCase.Summary> similar(String tenant, String service, String errorCode,
                                              String excludeIncidentId, int limit) {
        StringBuilder sql = new StringBuilder(
                "SELECT * FROM incident_cases WHERE tenant = ? AND incident_id <> ?");
        List<Object> args = new ArrayList<>();
        args.add(tenant);
        args.add(excludeIncidentId);
        if (service != null && !service.isBlank()) {
            sql.append(" AND service = ?");
            args.add(service.trim());
        }
        if (errorCode != null && !errorCode.isBlank()) {
            sql.append(" AND error_code = ?");
            args.add(errorCode.trim());
        }
        sql.append(" ORDER BY created_at DESC, case_id DESC LIMIT ?");
        args.add(limit);
        return jdbc.query(sql.toString(), MAPPER, args.toArray()).stream()
                .map(IncidentCase::summary).toList();
    }
}
