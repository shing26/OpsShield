package com.opspilot.agent;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/**
 * 运行账本存储（V15）。所有用户面读写都带 tenant；调度器维护方法按时间跨租户。
 *
 * <p>没有删除端点；{@link #purgeTerminalBefore} 只供 90 天保留期清扫调用。
 */
@Repository
public class AgentRunStore {

    private static final RowMapper<AgentRun> MAPPER = (ResultSet rs, int i) -> new AgentRun(
            rs.getString("run_id"),
            rs.getString("tenant"),
            rs.getString("incident_id"),
            rs.getString("status"),
            rs.getInt("budget"),
            rs.getInt("used"),
            rs.getString("outcome"),
            rs.getString("case_id"),
            rs.getString("steps_json"),
            rs.getString("result_json"),
            rs.getString("trace_id"),
            rs.getString("running_key"),
            rs.getString("created_by"),
            instant(rs, "created_at"),
            instant(rs, "finished_at"));

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp ts = rs.getTimestamp(column);
        return ts == null ? null : ts.toInstant();
    }

    private final JdbcTemplate jdbc;

    public AgentRunStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<AgentRun> find(String tenant, String runId) {
        List<AgentRun> rows = jdbc.query(
                "SELECT * FROM agent_runs WHERE tenant = ? AND run_id = ?", MAPPER, tenant, runId);
        return rows.stream().findFirst();
    }

    /**
     * 事务内锁运行行，调用方必须已开启事务。
     *
     * <p>预算判定与步骤追加必须是「锁内重读 → 判定 → 写回」；否则两个并发回调
     * 都基于旧 {@code used} 放行，第三个网关调用会被静默记成 200。
     */
    public Optional<AgentRun> lock(String tenant, String runId) {
        List<AgentRun> rows = jdbc.query(
                "SELECT * FROM agent_runs WHERE tenant = ? AND run_id = ? FOR UPDATE",
                MAPPER, tenant, runId);
        return rows.stream().findFirst();
    }

    public List<AgentRun> list(String tenant, String incidentId, int limit) {
        return jdbc.query("SELECT * FROM agent_runs WHERE tenant = ? AND incident_id = ?"
                        + " ORDER BY created_at DESC, run_id DESC LIMIT ?",
                MAPPER, tenant, incidentId, limit);
    }

    /** B14-OS：回退报告用——按 tenant 找该事故最近的、带结果的 done/diagnosed 运行。 */
    public List<AgentRun> listWithResult(String tenant, String incidentId, int limit) {
        return jdbc.query("SELECT * FROM agent_runs WHERE tenant = ? AND incident_id = ?"
                        + " AND status = 'done' AND outcome = 'diagnosed' AND result_json IS NOT NULL"
                        + " ORDER BY finished_at DESC, run_id DESC LIMIT ?",
                MAPPER, tenant, incidentId, limit);
    }

    public void insert(AgentRun run) {
        jdbc.update("INSERT INTO agent_runs (run_id, tenant, incident_id, status, budget, used,"
                        + " outcome, case_id, steps_json, result_json, trace_id, running_key, created_by,"
                        + " created_at, finished_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                run.runId(), run.tenant(), run.incidentId(), run.status(), run.budget(), run.used(),
                run.outcome(), run.caseId(), run.stepsJson(), run.resultJson(), run.traceId(),
                run.runningKey(), run.createdBy(), Timestamp.from(run.createdAt()),
                run.finishedAt() == null ? null : Timestamp.from(run.finishedAt()));
    }

    /** 只在 running 上推进预算与步骤；返回 0 表示已被并发终结。 */
    public int updateProgress(String tenant, String runId, int used, String stepsJson) {
        return jdbc.update("UPDATE agent_runs SET used = ?, steps_json = ?"
                        + " WHERE tenant = ? AND run_id = ? AND status = 'running'",
                used, stepsJson, tenant, runId);
    }

    /** 终态后只追加 handoff 步骤，不再改预算。 */
    public int updateSteps(String tenant, String runId, String stepsJson) {
        return jdbc.update("UPDATE agent_runs SET steps_json = ?"
                        + " WHERE tenant = ? AND run_id = ? AND status <> 'running'",
                stepsJson, tenant, runId);
    }

    /** 终态与结果在同一 UPDATE 内落账（B14-OS / ADR-0056）；返回 0 表示已被并发终结。 */
    public int finish(String tenant, String runId, String status, String outcome,
                      String stepsJson, String resultJson, Instant finishedAt) {
        return jdbc.update("UPDATE agent_runs SET status = ?, outcome = ?, steps_json = ?,"
                        + " result_json = ?, finished_at = ?, running_key = NULL"
                        + " WHERE tenant = ? AND run_id = ? AND status = 'running'",
                status, outcome, stepsJson, resultJson, Timestamp.from(finishedAt), tenant, runId);
    }

    public List<AgentRun> listRunningBefore(Instant cutoff, int limit) {
        return jdbc.query("SELECT * FROM agent_runs WHERE status = 'running' AND created_at < ?"
                        + " ORDER BY created_at ASC, run_id ASC LIMIT ?",
                MAPPER, Timestamp.from(cutoff), limit);
    }

    public int purgeTerminalBefore(Instant cutoff) {
        return jdbc.update("DELETE FROM agent_runs WHERE status <> 'running' AND created_at < ?",
                Timestamp.from(cutoff));
    }

    /** 归档成功后单向回填案例；只填空值，不覆盖已有案例。 */
    public int linkCase(String tenant, String incidentId, String caseId) {
        return jdbc.update("UPDATE agent_runs SET case_id = ?"
                        + " WHERE tenant = ? AND incident_id = ? AND case_id IS NULL",
                caseId, tenant, incidentId);
    }
}
