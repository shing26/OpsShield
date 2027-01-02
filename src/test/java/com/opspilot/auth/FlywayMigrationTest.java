package com.opspilot.auth;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

/**
 * G1 存储迁移锁（2026-10-22）：Flyway 必须在**空库**建表，在**已有库**幂等执行 V1
 * （CREATE TABLE IF NOT EXISTS，不丢数据）并留下版本记录。
 *
 * <p>第二种形态是升级安全的关键：现网库已经由旧 schema.sql 建过 users；V1 重放不能破坏数据，
 * 且 flyway_schema_history 必须记录版本 1，后续 V2 加列/回滚才有可预期基线。
 */
class FlywayMigrationTest {

    @TempDir
    Path tmp;

    private DataSource ds(String name) {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:file:" + tmp.resolve(name).toAbsolutePath().toString().replace('\\', '/'));
        ds.setUser("opspilot");
        ds.setPassword("test-pass");
        return ds;
    }

    private static Flyway flyway(DataSource ds) {
        return Flyway.configure()
                .dataSource(ds)
                .locations("classpath:db/migration")
                .baselineOnMigrate(true)
                .baselineVersion("1")
                .load();
    }

    /** 读 incident_comments.body 的声明长度：不用 INFORMATION_SCHEMA，免踩 H2/PG 大小写与 schema 差异。 */
    private static int bodyColumnWidth(DataSource ds) throws Exception {
        try (Connection c = ds.getConnection();
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT body FROM incident_comments WHERE 1 = 0")) {
            ResultSetMetaData md = rs.getMetaData();
            return md.getPrecision(1);
        }
    }

    /** V11 只加索引：名字存在，且列顺序必须是 (tenant, updated_at, incident_id)。 */
    private static void assertHistoryCursorIndex(DataSource ds) throws Exception {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM INFORMATION_SCHEMA.INDEXES"
                    + " WHERE TABLE_NAME = 'INCIDENTS'"
                    + " AND INDEX_NAME = 'IDX_INCIDENTS_TENANT_UPDATED_ID'")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1), "V11 必须建出事故历史游标索引");
            }
            try (ResultSet rs = st.executeQuery("SELECT COLUMN_NAME FROM INFORMATION_SCHEMA.INDEX_COLUMNS"
                    + " WHERE INDEX_NAME = 'IDX_INCIDENTS_TENANT_UPDATED_ID'"
                    + " ORDER BY ORDINAL_POSITION")) {
                java.util.List<String> columns = new java.util.ArrayList<>();
                while (rs.next()) columns.add(rs.getString(1));
                assertEquals(java.util.List.of("TENANT", "UPDATED_AT", "INCIDENT_ID"), columns,
                        "游标索引列顺序必须是 (tenant, updated_at, incident_id)");
            }
        }
    }

    /** V12 只新增 outbox 表：列、唯一键与两个索引必须齐全。 */
    private static void assertPushOutbox(DataSource ds) throws Exception {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM incident_push_outbox")) {
                assertTrue(rs.next());
                assertEquals(0, rs.getInt(1), "V12 必须建出空的推送 outbox 表");
            }
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS"
                    + " WHERE TABLE_NAME = 'INCIDENT_PUSH_OUTBOX'")) {
                assertTrue(rs.next());
                assertEquals(18, rs.getInt(1), "V12 outbox 列数必须与契约一致");
            }
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM INFORMATION_SCHEMA.INDEXES"
                    + " WHERE TABLE_NAME = 'INCIDENT_PUSH_OUTBOX'"
                    + " AND INDEX_NAME = 'UQ_INCIDENT_PUSH_OUTBOX_EVENT_CHANNEL'")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1), "V12 必须有 (tenant, event_key, channel_id) 唯一键");
            }
            try (ResultSet rs = st.executeQuery("SELECT COLUMN_NAME FROM INFORMATION_SCHEMA.INDEX_COLUMNS"
                    + " WHERE INDEX_NAME = 'UQ_INCIDENT_PUSH_OUTBOX_EVENT_CHANNEL'"
                    + " ORDER BY ORDINAL_POSITION")) {
                java.util.List<String> columns = new java.util.ArrayList<>();
                while (rs.next()) columns.add(rs.getString(1));
                assertEquals(java.util.List.of("TENANT", "EVENT_KEY", "CHANNEL_ID"), columns,
                        "唯一键列顺序必须是 (tenant, event_key, channel_id)");
            }
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM INFORMATION_SCHEMA.INDEXES"
                    + " WHERE TABLE_NAME = 'INCIDENT_PUSH_OUTBOX'"
                    + " AND INDEX_NAME IN ('IDX_INCIDENT_PUSH_OUTBOX_DUE',"
                    + " 'IDX_INCIDENT_PUSH_OUTBOX_TENANT_CREATED')")) {
                assertTrue(rs.next());
                assertEquals(2, rs.getInt(1), "V12 必须有 pending 到期与租户+时间两个索引");
            }
            // 唯一键必须真的生效：同 (tenant, event_key, channel_id) 第二次插入被拒。
            st.execute("INSERT INTO incident_push_outbox (tenant, event_key, incident_id, kind, title,"
                    + " channel_id) VALUES ('tenant-1', 'c:INC-V12-1', 'INC-V12-1', 'created', 'V12', 'default')");
            boolean rejected = false;
            try {
                st.execute("INSERT INTO incident_push_outbox (tenant, event_key, incident_id, kind, title,"
                        + " channel_id) VALUES ('tenant-1', 'c:INC-V12-1', 'INC-V12-1', 'created', 'V12', 'default')");
            } catch (java.sql.SQLException e) {
                rejected = true;
            }
            assertTrue(rejected, "V12 必须有 (tenant, event_key, channel_id) 唯一索引");
        }
    }

    /** V13 只加索引：名字存在，且列顺序必须是 (last_seen, tenant, alert_id)。 */
    private static void assertAlertHistoryIndex(DataSource ds) throws Exception {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM INFORMATION_SCHEMA.INDEXES"
                    + " WHERE TABLE_NAME = 'ALERT_INTAKE'"
                    + " AND INDEX_NAME = 'IDX_ALERT_INTAKE_HISTORY'")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1), "V13 必须建出告警历史游标索引");
            }
            try (ResultSet rs = st.executeQuery("SELECT COLUMN_NAME FROM INFORMATION_SCHEMA.INDEX_COLUMNS"
                    + " WHERE INDEX_NAME = 'IDX_ALERT_INTAKE_HISTORY'"
                    + " ORDER BY ORDINAL_POSITION")) {
                java.util.List<String> columns = new java.util.ArrayList<>();
                while (rs.next()) columns.add(rs.getString(1));
                assertEquals(java.util.List.of("LAST_SEEN", "TENANT", "ALERT_ID"), columns,
                        "告警历史游标索引列顺序必须是 (last_seen, tenant, alert_id)");
            }
        }
    }

    /** V14 新增独立案例库：16 列、结单周期唯一键、匹配索引，且 append-only 表真的在。 */
    private static void assertIncidentCases(DataSource ds) throws Exception {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM incident_cases")) {
                assertTrue(rs.next());
                assertEquals(0, rs.getInt(1), "V14 必须建出空的案例库表");
            }
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS"
                    + " WHERE TABLE_NAME = 'INCIDENT_CASES'")) {
                assertTrue(rs.next());
                assertEquals(16, rs.getInt(1), "V14 案例列数必须与契约一致");
            }
            try (ResultSet rs = st.executeQuery("SELECT COLUMN_NAME FROM INFORMATION_SCHEMA.INDEX_COLUMNS"
                    + " WHERE INDEX_NAME = 'UQ_INCIDENT_CASES_PERIOD' ORDER BY ORDINAL_POSITION")) {
                java.util.List<String> columns = new java.util.ArrayList<>();
                while (rs.next()) columns.add(rs.getString(1));
                assertEquals(java.util.List.of("TENANT", "INCIDENT_ID", "SOURCE_CLOSED_AT"), columns,
                        "一个结单周期一个案例的唯一键列顺序必须是 (tenant, incident_id, source_closed_at)");
            }
            st.execute("INSERT INTO incident_cases (case_id, tenant, incident_id, source_closed_at,"
                    + " title, symptom, report_md, report_sha256, created_by)"
                    + " VALUES ('case_v14', 'tenant-1', 'INC-V14-1', TIMESTAMP '2026-11-20 09:30:00',"
                    + " 'V14', '症状', '# 报告', 'abc', 't1-alice')");
            boolean rejected = false;
            try {
                st.execute("INSERT INTO incident_cases (case_id, tenant, incident_id, source_closed_at,"
                        + " title, symptom, report_md, report_sha256, created_by)"
                        + " VALUES ('case_v14b', 'tenant-1', 'INC-V14-1', TIMESTAMP '2026-11-20 09:30:00',"
                        + " 'V14', '症状', '# 报告', 'abc', 't1-alice')");
            } catch (java.sql.SQLException e) {
                rejected = true;
            }
            assertTrue(rejected, "同一 (tenant, incident_id, source_closed_at) 第二次归档必须被拒");
        }
    }

    /** V15 账本 + V16 结果列：15 列、running_key 唯一、预算固定 2、旧行 result_json 为 NULL。 */
    private static void assertAgentRuns(DataSource ds) throws Exception {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM agent_runs")) {
                assertTrue(rs.next());
                assertEquals(0, rs.getInt(1), "V15 必须建出空的运行账本表");
            }
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS"
                    + " WHERE TABLE_NAME = 'AGENT_RUNS'")) {
                assertTrue(rs.next());
                assertEquals(15, rs.getInt(1), "V15+V16 运行账本列数必须与契约一致");
            }
            try (ResultSet rs = st.executeQuery("SELECT DATA_TYPE, IS_NULLABLE FROM INFORMATION_SCHEMA.COLUMNS"
                    + " WHERE TABLE_NAME = 'AGENT_RUNS' AND COLUMN_NAME = 'RESULT_JSON'")) {
                assertTrue(rs.next(), "V16 必须新增 result_json 列");
                // H2 的 PostgreSQL 兼容模式把 TEXT 报成 CHARACTER VARYING；PG16 侧由
                // PostgresMigrationStorageIT 断言真实 TEXT 类型。
                assertTrue(rs.getString(1).toUpperCase(java.util.Locale.ROOT)
                                .startsWith("CHARACTER VARYING"),
                        "result_json 必须是文本列");
                assertEquals("YES", rs.getString(2), "result_json 必须可空（旧行无结论 = NULL）");
            }
            try (ResultSet rs = st.executeQuery("SELECT COLUMN_NAME FROM INFORMATION_SCHEMA.INDEX_COLUMNS"
                    + " WHERE INDEX_NAME = 'UQ_AGENT_RUNS_RUNNING' ORDER BY ORDINAL_POSITION")) {
                java.util.List<String> columns = new java.util.ArrayList<>();
                while (rs.next()) columns.add(rs.getString(1));
                assertEquals(java.util.List.of("RUNNING_KEY"), columns,
                        "running_key 唯一索引必须存在");
            }
            st.execute("INSERT INTO agent_runs (run_id, tenant, incident_id, status, budget, used,"
                    + " steps_json, trace_id, running_key, created_by, created_at)"
                    + " VALUES ('run_v15', 'tenant-1', 'INC-V15-1', 'running', 2, 0,"
                    + " '[]', 'agent-v15trace', 'tenant-1#INC-V15-1', 't1-alice', CURRENT_TIMESTAMP)");
            boolean duplicateRejected = false;
            try {
                st.execute("INSERT INTO agent_runs (run_id, tenant, incident_id, status, budget, used,"
                        + " steps_json, trace_id, running_key, created_by, created_at)"
                        + " VALUES ('run_v15b', 'tenant-1', 'INC-V15-1', 'running', 2, 0,"
                        + " '[]', 'agent-v15trace2', 'tenant-1#INC-V15-1', 't1-alice', CURRENT_TIMESTAMP)");
            } catch (java.sql.SQLException e) {
                duplicateRejected = true;
            }
            assertTrue(duplicateRejected, "同一事故第二个 running 必须被 running_key 唯一索引拒绝");
            st.execute("UPDATE agent_runs SET running_key = NULL, status = 'done',"
                    + " outcome = 'diagnosed', finished_at = CURRENT_TIMESTAMP WHERE run_id = 'run_v15'");
            try (ResultSet rs = st.executeQuery(
                    "SELECT result_json FROM agent_runs WHERE run_id = 'run_v15'")) {
                assertTrue(rs.next(), "V15 旧行必须保留");
                assertNull(rs.getString(1), "V16 只加列：旧行 result_json 必须为 NULL（无结论）");
            }
            boolean budgetRejected = false;
            try {
                st.execute("INSERT INTO agent_runs (run_id, tenant, incident_id, status, budget, used,"
                        + " steps_json, trace_id, created_by, created_at)"
                        + " VALUES ('run_v15c', 'tenant-1', 'INC-V15-2', 'running', 3, 0,"
                        + " '[]', 'agent-v15trace3', 't1-alice', CURRENT_TIMESTAMP)");
            } catch (java.sql.SQLException e) {
                budgetRejected = true;
            }
            assertTrue(budgetRejected, "V15 必须把预算固定为 2");
        }
    }

    /** V17 只新增诊断状态列：VARCHAR(16) NOT NULL DEFAULT 'undiagnosed'，旧行获得缺省值。 */
    private static void assertAlertDiagnosisStatus(DataSource ds) throws Exception {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            try (ResultSet rs = st.executeQuery("SELECT DATA_TYPE, IS_NULLABLE, COLUMN_DEFAULT,"
                    + " CHARACTER_MAXIMUM_LENGTH FROM INFORMATION_SCHEMA.COLUMNS"
                    + " WHERE TABLE_NAME = 'ALERT_INTAKE' AND COLUMN_NAME = 'DIAGNOSIS_STATUS'")) {
                assertTrue(rs.next(), "V17 必须新增 alert_intake.diagnosis_status 列");
                assertTrue(rs.getString(1).toUpperCase(java.util.Locale.ROOT)
                                .startsWith("CHARACTER VARYING"),
                        "diagnosis_status 必须是 VARCHAR");
                assertEquals(16, rs.getInt(4), "diagnosis_status 列宽必须为 16");
                assertEquals("NO", rs.getString(2), "diagnosis_status 必须 NOT NULL");
                String def = rs.getString(3);
                assertTrue(def != null && def.toLowerCase(java.util.Locale.ROOT).contains("undiagnosed"),
                        "diagnosis_status 默认值必须是 undiagnosed");
            }
        }
    }

    @Test
    void v6UpgradesExistingV5DataAndAddsAssignmentTable() throws Exception {
        DataSource ds = ds("v5-to-v6");
        Flyway.configure()
                .dataSource(ds)
                .locations("classpath:db/migration")
                .baselineOnMigrate(true)
                .baselineVersion("1")
                .target("5")
                .load()
                .migrate();

        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("INSERT INTO incidents (incident_id, tenant, client_id, title, query, source, status,"
                    + " created_by) VALUES ('INC-V5-1', 'tenant-1', 'cid-v5', '旧单', '排查', 'manual',"
                    + " 'open', 't1-alice')");
        }

        flyway(ds).migrate();

        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            // V6 只新增表与可空/有默认值的列：旧行必须保留且自动获得 sla_state='ok'。
            try (ResultSet rs = st.executeQuery(
                    "SELECT due_at, sla_state FROM incidents WHERE incident_id = 'INC-V5-1'")) {
                assertTrue(rs.next(), "V6 升级不得丢已有事故行");
                assertNull(rs.getTimestamp("due_at"));
                assertEquals("ok", rs.getString("sla_state"));
            }
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM incident_assignments")) {
                assertTrue(rs.next());
                assertEquals(0, rs.getInt(1), "V6 必须建出 append-only 转交表");
            }
            try (ResultSet rs = st.executeQuery(
                    "SELECT COUNT(*) FROM \"flyway_schema_history\" WHERE \"version\" = '6' AND \"success\"")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1), "已有 V5 库升级后必须留下 V6 版本记录");
            }
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM incident_comments")) {
                assertTrue(rs.next());
                assertEquals(0, rs.getInt(1), "V7 必须建出 append-only 评论表");
            }
            try (ResultSet rs = st.executeQuery(
                    "SELECT COUNT(*) FROM \"flyway_schema_history\" WHERE \"version\" = '7' AND \"success\"")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1), "已有库升级后必须留下 V7 版本记录");
            }
        }
    }

    @Test
    void emptyDatabaseGetsUsersTableAndHistory() throws Exception {
        DataSource ds = ds("empty");
        flyway(ds).migrate();

        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM users")) {
                assertTrue(rs.next());
                assertEquals(0, rs.getInt(1));
            }
            try (ResultSet rs = st.executeQuery(
                    "SELECT \"version\", \"success\" FROM \"flyway_schema_history\" WHERE \"version\" = '1'")) {
                assertTrue(rs.next(), "空库必须由 V1 建表并留下版本记录");
                assertEquals(1, rs.getInt("success"));
            }
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM incident_comments")) {
                assertTrue(rs.next());
                assertEquals(0, rs.getInt(1), "空库必须由 V7 建出评论表");
            }
            try (ResultSet rs = st.executeQuery(
                    "SELECT COUNT(*) FROM \"flyway_schema_history\" WHERE \"version\" = '7' AND \"success\"")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1), "空库必须留下 V7 版本记录");
            }
            try (ResultSet rs = st.executeQuery(
                    "SELECT COUNT(*) FROM \"flyway_schema_history\" WHERE \"version\" = '8' AND \"success\"")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1), "空库一次跑完必须留下 V8 版本记录");
            }
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM alert_intake")) {
                assertTrue(rs.next());
                assertEquals(0, rs.getInt(1), "空库必须由 V9 建出告警台账表");
            }
            try (ResultSet rs = st.executeQuery(
                    "SELECT COUNT(*) FROM \"flyway_schema_history\" WHERE \"version\" = '9' AND \"success\"")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1), "空库一次跑完必须留下 V9 版本记录");
            }
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM incident_notifications")) {
                assertTrue(rs.next());
                assertEquals(0, rs.getInt(1), "空库必须由 V10 建出通知表");
            }
            try (ResultSet rs = st.executeQuery(
                    "SELECT COUNT(*) FROM \"flyway_schema_history\" WHERE \"version\" = '10' AND \"success\"")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1), "空库一次跑完必须留下 V10 版本记录");
            }
            try (ResultSet rs = st.executeQuery(
                    "SELECT COUNT(*) FROM \"flyway_schema_history\" WHERE \"version\" = '11' AND \"success\"")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1), "空库一次跑完必须留下 V11 版本记录");
            }
            try (ResultSet rs = st.executeQuery(
                    "SELECT COUNT(*) FROM \"flyway_schema_history\" WHERE \"version\" = '12' AND \"success\"")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1), "空库一次跑完必须留下 V12 版本记录");
            }
            try (ResultSet rs = st.executeQuery(
                    "SELECT COUNT(*) FROM \"flyway_schema_history\" WHERE \"version\" = '13' AND \"success\"")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1), "空库一次跑完必须留下 V13 版本记录");
            }
            try (ResultSet rs = st.executeQuery(
                    "SELECT COUNT(*) FROM \"flyway_schema_history\" WHERE \"version\" = '14' AND \"success\"")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1), "空库一次跑完必须留下 V14 版本记录");
            }
            try (ResultSet rs = st.executeQuery(
                    "SELECT COUNT(*) FROM \"flyway_schema_history\" WHERE \"version\" = '15' AND \"success\"")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1), "空库一次跑完必须留下 V15 版本记录");
            }
            try (ResultSet rs = st.executeQuery(
                    "SELECT COUNT(*) FROM \"flyway_schema_history\" WHERE \"version\" = '17' AND \"success\"")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1), "空库一次跑完必须留下 V17 版本记录");
            }
        }
        assertEquals(4000, bodyColumnWidth(ds), "空库跑完 V1..V9 后 body 应为 VARCHAR(4000)");
        assertHistoryCursorIndex(ds);
        assertPushOutbox(ds);
        assertAlertHistoryIndex(ds);
        assertIncidentCases(ds);
        assertAgentRuns(ds);
        assertAlertDiagnosisStatus(ds);
    }

    /** V16 库升级到 V17：只加诊断状态列，既有告警行必须保留并默认 undiagnosed。 */
    @Test
    void v17AddsDiagnosisStatusOnExistingV16Database() throws Exception {
        DataSource ds = ds("v16-to-v17");
        Flyway.configure()
                .dataSource(ds)
                .locations("classpath:db/migration")
                .baselineOnMigrate(true)
                .baselineVersion("1")
                .target("16")
                .load()
                .migrate();

        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("INSERT INTO alert_intake (tenant, alert_id, trace_id, service, env,"
                    + " error_code, summary, alert_status, first_seen, last_seen, seen_count)"
                    + " VALUES ('tenant-1', 'am-old', 'am-trace', 'svc', 'prod', 'E1', 'V16 old',"
                    + " 'firing', TIMESTAMP '2026-12-01 10:00:00', TIMESTAMP '2026-12-01 10:00:00', 1)");
        }

        flyway(ds).migrate();

        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            try (ResultSet rs = st.executeQuery("SELECT alert_status, diagnosis_status FROM alert_intake"
                    + " WHERE tenant = 'tenant-1' AND alert_id = 'am-old'")) {
                assertTrue(rs.next(), "V17 升级不得丢已有告警行");
                assertEquals("firing", rs.getString(1));
                assertEquals("undiagnosed", rs.getString(2),
                        "旧行必须获得默认 undiagnosed，不得假装已诊断");
            }
            try (ResultSet rs = st.executeQuery(
                    "SELECT COUNT(*) FROM \"flyway_schema_history\" WHERE \"version\" = '17' AND \"success\"")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1), "已有 V16 库升级后必须留下 V17 版本记录");
            }
            // 新行省略 diagnosis_status 时也必须默认 undiagnosed，而不是 NULL 或 diagnosed。
            st.execute("INSERT INTO alert_intake (tenant, alert_id, service, env, error_code, summary,"
                    + " alert_status, first_seen, last_seen, seen_count) VALUES ('tenant-1', 'am-new',"
                    + " '', '', '', 'new', 'firing', TIMESTAMP '2026-12-02 10:00:00',"
                    + " TIMESTAMP '2026-12-02 10:00:00', 1)");
            try (ResultSet rs = st.executeQuery("SELECT diagnosis_status FROM alert_intake"
                    + " WHERE tenant = 'tenant-1' AND alert_id = 'am-new'")) {
                assertTrue(rs.next());
                assertEquals("undiagnosed", rs.getString(1));
            }
        }
        assertAlertDiagnosisStatus(ds);
    }

    /** V11 库升级到 V12：只新增 outbox 表，既有事故/通知数据必须原样保留。 */
    @Test
    void v12AddsPushOutboxOnExistingV11Database() throws Exception {
        DataSource ds = ds("v11-to-v12");
        Flyway.configure()
                .dataSource(ds)
                .locations("classpath:db/migration")
                .baselineOnMigrate(true)
                .baselineVersion("1")
                .target("11")
                .load()
                .migrate();

        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("INSERT INTO incidents (incident_id, tenant, client_id, title, query, source, status,"
                    + " created_by) VALUES ('INC-V11-1', 'tenant-1', 'cid-v11', 'V11 旧单', '排查', 'manual',"
                    + " 'open', 't1-alice')");
            st.execute("INSERT INTO incident_notifications (tenant, recipient, incident_id, kind, title,"
                    + " dedupe_key) VALUES ('tenant-1', 't1-alice', 'INC-V11-1', 'assigned', 'V11 旧单', 'k-v11')");
        }

        flyway(ds).migrate();

        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            try (ResultSet rs = st.executeQuery(
                    "SELECT title FROM incidents WHERE incident_id = 'INC-V11-1'")) {
                assertTrue(rs.next(), "V12 升级不得丢已有事故行");
                assertEquals("V11 旧单", rs.getString("title"));
            }
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM incident_notifications")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1), "V12 升级不得丢已有通知");
            }
            try (ResultSet rs = st.executeQuery(
                    "SELECT COUNT(*) FROM \"flyway_schema_history\" WHERE \"version\" = '12' AND \"success\"")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1), "已有 V11 库升级后必须留下 V12 版本记录");
            }
            try (ResultSet rs = st.executeQuery(
                    "SELECT COUNT(*) FROM \"flyway_schema_history\" WHERE \"version\" = '13' AND \"success\"")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1), "已有库升级后必须留下 V13 版本记录");
            }
        }
        assertPushOutbox(ds);
        assertAlertHistoryIndex(ds);
    }

    /** V9 库升级到 V10：只新增通知表，既有事故/评论/台账数据必须原样保留。 */
    @Test
    void v10AddsNotificationsOnExistingV9Database() throws Exception {
        DataSource ds = ds("v9-to-v10");
        Flyway.configure()
                .dataSource(ds)
                .locations("classpath:db/migration")
                .baselineOnMigrate(true)
                .baselineVersion("1")
                .target("9")
                .load()
                .migrate();

        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("INSERT INTO incidents (incident_id, tenant, client_id, title, query, source, status,"
                    + " created_by) VALUES ('INC-V9-1', 'tenant-1', 'cid-v9', 'V9 旧单', '排查', 'manual',"
                    + " 'open', 't1-alice')");
        }

        flyway(ds).migrate();

        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            try (ResultSet rs = st.executeQuery(
                    "SELECT title FROM incidents WHERE incident_id = 'INC-V9-1'")) {
                assertTrue(rs.next(), "V10 升级不得丢已有事故行");
                assertEquals("V9 旧单", rs.getString("title"));
            }
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM incident_notifications")) {
                assertTrue(rs.next());
                assertEquals(0, rs.getInt(1), "V10 必须建出空的通知表");
            }
            try (ResultSet rs = st.executeQuery(
                    "SELECT COUNT(*) FROM \"flyway_schema_history\" WHERE \"version\" = '10' AND \"success\"")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1), "已有 V9 库升级后必须留下 V10 版本记录");
            }
            try (ResultSet rs = st.executeQuery(
                    "SELECT COUNT(*) FROM \"flyway_schema_history\" WHERE \"version\" = '11' AND \"success\"")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1), "已有 V10 库升级后必须留下 V11 版本记录");
            }
            assertHistoryCursorIndex(ds);
            // 唯一索引必须真的存在：同一 (tenant, recipient, dedupe_key) 第二次插入应被拒。
            st.execute("INSERT INTO incident_notifications (tenant, recipient, incident_id, kind, title,"
                    + " dedupe_key) VALUES ('tenant-1', 't1-alice', 'INC-V9-1', 'assigned', 'V9 旧单', 'k-1')");
            boolean rejected = false;
            try {
                st.execute("INSERT INTO incident_notifications (tenant, recipient, incident_id, kind, title,"
                        + " dedupe_key) VALUES ('tenant-1', 't1-alice', 'INC-V9-1', 'assigned', 'V9 旧单', 'k-1')");
            } catch (java.sql.SQLException e) {
                rejected = true;
            }
            assertTrue(rejected, "V10 必须有 (tenant, recipient, dedupe_key) 唯一索引");
        }
    }

    /** V8 库升级到 V9：只新增告警台账表，既有事故/评论/转交数据必须原样保留。 */
    @Test
    void v9AddsAlertIntakeOnExistingV8Database() throws Exception {
        DataSource ds = ds("v8-to-v9");
        Flyway.configure()
                .dataSource(ds)
                .locations("classpath:db/migration")
                .baselineOnMigrate(true)
                .baselineVersion("1")
                .target("8")
                .load()
                .migrate();

        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("INSERT INTO incidents (incident_id, tenant, client_id, title, query, source, status,"
                    + " created_by) VALUES ('INC-V8-1', 'tenant-1', 'cid-v8', 'V8 旧单', '排查', 'manual',"
                    + " 'open', 't1-alice')");
            st.execute("INSERT INTO incident_comments (tenant, incident_id, author, body)"
                    + " VALUES ('tenant-1', 'INC-V8-1', 't1-alice', 'V8 评论')");
        }

        flyway(ds).migrate();

        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            try (ResultSet rs = st.executeQuery(
                    "SELECT title FROM incidents WHERE incident_id = 'INC-V8-1'")) {
                assertTrue(rs.next(), "V9 升级不得丢已有事故行");
                assertEquals("V8 旧单", rs.getString("title"));
            }
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM incident_comments")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1), "V9 升级不得丢已有评论");
            }
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM alert_intake")) {
                assertTrue(rs.next());
                assertEquals(0, rs.getInt(1), "V9 必须建出空的告警台账表");
            }
            try (ResultSet rs = st.executeQuery(
                    "SELECT COUNT(*) FROM \"flyway_schema_history\" WHERE \"version\" = '9' AND \"success\"")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1), "已有 V8 库升级后必须留下 V9 版本记录");
            }
        }
    }

    /**
     * 升级路径（Verifier 复现的那条）：库已由 0cc2ab6 跑到 V1..V7（body VARCHAR(2000)），
     * 新 HEAD 再启动时只能补 V8——不得因 V7 checksum 变化抛 mismatch，且列宽要从 2000 变 4000。
     */
    @Test
    void v8WidensBodyOnDatabaseAlreadyMigratedToOldV7() throws Exception {
        DataSource ds = ds("v7-old-width-to-v8");
        Flyway.configure()
                .dataSource(ds)
                .locations("classpath:db/migration")
                .baselineOnMigrate(true)
                .baselineVersion("1")
                .target("7")
                .load()
                .migrate();

        assertEquals(2000, bodyColumnWidth(ds), "旧版 V7 建出的 body 应为 VARCHAR(2000)");

        // V7 文件与 0cc2ab6 逐字一致，所以这里不会撞 checksum；只应多应用 V8。
        flyway(ds).migrate();

        assertEquals(4000, bodyColumnWidth(ds), "V8 必须把 body 加宽到 4000");
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            try (ResultSet rs = st.executeQuery(
                    "SELECT COUNT(*) FROM \"flyway_schema_history\" WHERE \"version\" = '7' AND \"success\"")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1), "升级后 V7 历史必须保留并通过校验");
            }
            try (ResultSet rs = st.executeQuery(
                    "SELECT COUNT(*) FROM \"flyway_schema_history\" WHERE \"version\" = '8' AND \"success\"")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1), "升级路径必须留下 V8 版本记录");
            }
            // 真正写一条最坏情况正文：2000 个表情 = 4000 个 UTF-16 码元。
            String body = "😀".repeat(2000);
            assertEquals(4000, body.length(), "构造的正文应为 4000 个 UTF-16 码元");
            st.execute("INSERT INTO incident_comments (tenant, incident_id, author, body)"
                    + " VALUES ('tenant-1', 'INC-V7-1', 't1-alice', '" + body + "')");
            try (ResultSet rs = st.executeQuery("SELECT body FROM incident_comments"
                    + " WHERE tenant = 'tenant-1' AND incident_id = 'INC-V7-1'")) {
                assertTrue(rs.next(), "加宽后必须能写入 2000 个表情的正文");
                assertEquals(body, rs.getString(1));
            }
        }
    }

    /** V6 库升级到 V7：只新增一张表，既有事故与转交数据必须原样保留。 */
    @Test
    void v7UpgradesExistingV6DatabaseWithoutDataLoss() throws Exception {
        DataSource ds = ds("v6-to-v7");
        Flyway.configure()
                .dataSource(ds)
                .locations("classpath:db/migration")
                .baselineOnMigrate(true)
                .baselineVersion("1")
                .target("6")
                .load()
                .migrate();

        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("INSERT INTO incidents (incident_id, tenant, client_id, title, query, source, status,"
                    + " created_by) VALUES ('INC-V6-1', 'tenant-1', 'cid-v6', 'V6 旧单', '排查', 'manual',"
                    + " 'open', 't1-alice')");
            st.execute("INSERT INTO incident_assignments (tenant, incident_id, from_owner, to_owner, reason,"
                    + " assigned_by) VALUES ('tenant-1', 'INC-V6-1', 't1-alice', 't1-bob', '交接', 't1-alice')");
        }

        flyway(ds).migrate();

        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            try (ResultSet rs = st.executeQuery(
                    "SELECT title FROM incidents WHERE incident_id = 'INC-V6-1'")) {
                assertTrue(rs.next(), "V7 升级不得丢已有事故行");
                assertEquals("V6 旧单", rs.getString("title"));
            }
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM incident_assignments")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1), "V7 升级不得丢已有转交事实");
            }
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM incident_comments")) {
                assertTrue(rs.next());
                assertEquals(0, rs.getInt(1), "V7 必须建出空的评论表");
            }
            try (ResultSet rs = st.executeQuery(
                    "SELECT COUNT(*) FROM \"flyway_schema_history\" WHERE \"version\" = '7' AND \"success\"")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1), "已有 V6 库升级后必须留下 V7 版本记录");
            }
        }
    }

    @Test
    void existingDatabaseKeepsDataAndRecordsVersion() throws Exception {
        DataSource ds = ds("legacy");
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE users ("
                    + "sub VARCHAR(64) PRIMARY KEY, pass_bcrypt VARCHAR(100) NOT NULL,"
                    + " tenant VARCHAR(64) NOT NULL, auth_level INT NOT NULL,"
                    + " role VARCHAR(32) NOT NULL, disabled BOOLEAN NOT NULL DEFAULT FALSE,"
                    + " token_ver INT NOT NULL DEFAULT 1,"
                    + " updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP)");
        }

        flyway(ds).migrate();

        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            // V1 是 CREATE TABLE IF NOT EXISTS：已有库上重放也必须是 no-op（不丢数据），
            // 且版本记录必须留下——这是后续 V2 加列/回滚可预期性的前提。
            try (ResultSet rs = st.executeQuery(
                    "SELECT COUNT(*) FROM \"flyway_schema_history\" WHERE \"version\" = '1'")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1), "已有库必须留下 V1 版本记录");
            }
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM users")) {
                assertTrue(rs.next());
                assertEquals(0, rs.getInt(1));
            }
        }
    }
}
