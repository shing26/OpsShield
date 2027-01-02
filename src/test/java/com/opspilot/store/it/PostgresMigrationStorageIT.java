package com.opspilot.store.it;

import java.util.List;
import java.util.stream.IntStream;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * OS-B：全部 Flyway 迁移在**真实 PostgreSQL 16** 上可执行，且 schema 与契约一致。
 *
 * <p>这条证据此前只在 H2 的 PostgreSQL 兼容模式上成立；H2 接受 {@code CLOB}，PostgreSQL 不接受，
 * 于是 V5/V7/V14/V15 会在真实 PG 上从 V5 起直接失败。2026-12-04 的 ADR-0052 把历史迁移改成
 * {@code TEXT} 并给出 repair 升级路径后，本用例才第一次把「15 个迁移真的能在 PG16 上跑完」
 * 变成可复跑的事实。
 *
 * <p>失败信息刻意分两层：容器起不来由 Testcontainers 直接抛（端口/日志可见）；
 * 迁移不成立则包一层 {@link FlywayException} 文案，明确是哪个版本/哪条 SQL 在 PG 上不成立。
 */
@Testcontainers
class PostgresMigrationStorageIT {

    /** AC3：契约冻结时的仓库迁移数。新增迁移必须同步本断言，否则本类失败。 */
    private static final int CONTRACT_MIGRATIONS = 17;

    /** V1/V2/V4/V5/V6/V7/V9/V10/V12/V14/V15 各建一张，共 11 张业务表（V3/V8/V11/V13/V16/V17 只加列/索引）。 */
    private static final List<String> EXPECTED_TABLES = List.of(
            "action_ops", "agent_runs", "alert_intake", "dispatch_nonces", "incident_assignments",
            "incident_cases", "incident_comments", "incident_notifications",
            "incident_push_outbox", "incidents", "users");

    @Container
    static final PostgreSQLContainer PG = new PostgreSQLContainer(DockerImageName.parse("postgres:16"))
            .withDatabaseName("opspilot")
            .withUsername("opspilot")
            .withPassword("opspilot");

    @Test
    void migrateAndValidateEveryMigrationOnRealPostgres16() {
        DataSource ds = PostgresItSupport.dataSource(PG);
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        Flyway flyway = PostgresItSupport.flyway(ds);

        String pgVersion = jdbc.queryForObject("SELECT version()", String.class);
        assertFalse(pgVersion == null || !pgVersion.startsWith("PostgreSQL 16"),
                "必须跑在真实 PostgreSQL 16 上，实际：" + pgVersion);

        // 迁移数先与契约对齐：新增/删除迁移而不改本断言时，这里直接红（AC3）。
        int discovered = flyway.info().all().length;
        assertEquals(CONTRACT_MIGRATIONS, discovered,
                "Flyway 发现的迁移数（" + discovered + "）与契约断言（" + CONTRACT_MIGRATIONS
                        + "）不一致：新增迁移必须同步本用例的 CONTRACT_MIGRATIONS 与表清单");

        MigrateResult first;
        try {
            first = flyway.migrate();
        } catch (FlywayException e) {
            fail("Flyway 在真实 PostgreSQL 16 上迁移失败（不是容器问题）：" + e.getMessage(), e);
            return;
        }
        assertEquals(CONTRACT_MIGRATIONS, first.migrationsExecuted,
                "空库一次 migrate 必须执行全部 " + CONTRACT_MIGRATIONS + " 个迁移");

        // validate-on-migrate 与 application.yml 同口径：跑完后显式再校验一遍 checksum/版本。
        flyway.validate();

        assertEquals(0, flyway.migrate().migrationsExecuted,
                "重复 migrate 必须是 no-op（0 个新迁移）");

        List<String> applied = jdbc.queryForList(
                "SELECT version FROM \"flyway_schema_history\" WHERE success ORDER BY installed_rank",
                String.class);
        assertEquals(IntStream.rangeClosed(1, CONTRACT_MIGRATIONS)
                        .mapToObj(String::valueOf).toList(), applied,
                "flyway_schema_history 必须按序记录 V1..V17 且全部 success");
        assertEquals(0, count(jdbc, "SELECT COUNT(*) FROM \"flyway_schema_history\" WHERE NOT success"),
                "不得有失败的历史行");

        // 11 张业务表 + flyway_schema_history；多一张/少一张都说明契约与迁移漂移。
        List<String> tables = jdbc.queryForList(
                "SELECT table_name FROM information_schema.tables "
                        + "WHERE table_schema = current_schema() AND table_type = 'BASE TABLE' "
                        + "ORDER BY table_name", String.class);
        List<String> businessTables = tables.stream()
                .filter(name -> !"flyway_schema_history".equals(name))
                .toList();
        assertEquals(EXPECTED_TABLES, businessTables,
                "迁移后的业务表清单必须与契约一致（当前 11 张）");

        // 锁住 CLOB→TEXT 修复：PG 的 information_schema 里不得再出现 clob 列。
        List<String> clobColumns = jdbc.queryForList(
                "SELECT table_name || '.' || column_name FROM information_schema.columns "
                        + "WHERE table_schema = current_schema() AND data_type = 'clob' "
                        + "ORDER BY 1", String.class);
        assertEquals(List.of(), clobColumns, "PostgreSQL 16 不接受 CLOB；历史迁移必须已改成 TEXT");
        assertEquals("text", jdbc.queryForObject(
                "SELECT data_type FROM information_schema.columns "
                        + "WHERE table_schema = current_schema() AND table_name = 'incidents' "
                        + "AND column_name = 'diagnosis_json'", String.class),
                "V5 的 diagnosis_json 在 PG16 上必须是 TEXT");

        // B14-OS AC1：V16 只加列，真实 PG 上必须是可空 TEXT（旧行即 NULL）。
        assertEquals("text", jdbc.queryForObject(
                "SELECT data_type FROM information_schema.columns "
                        + "WHERE table_schema = current_schema() AND table_name = 'agent_runs' "
                        + "AND column_name = 'result_json'", String.class),
                "V16 的 result_json 在 PG16 上必须是 TEXT");
        assertEquals("YES", jdbc.queryForObject(
                "SELECT is_nullable FROM information_schema.columns "
                        + "WHERE table_schema = current_schema() AND table_name = 'agent_runs' "
                        + "AND column_name = 'result_json'", String.class),
                "V16 的 result_json 必须可空（旧行无结论 = NULL）");

        // OS-ALERT-1 AC-8：V17 只加诊断状态列，真实 PG 上必须是 VARCHAR(16) NOT NULL DEFAULT 'undiagnosed'。
        assertEquals("character varying", jdbc.queryForObject(
                "SELECT data_type FROM information_schema.columns "
                        + "WHERE table_schema = current_schema() AND table_name = 'alert_intake' "
                        + "AND column_name = 'diagnosis_status'", String.class),
                "V17 的 diagnosis_status 在 PG16 上必须是 VARCHAR");
        assertEquals(16, jdbc.queryForObject(
                "SELECT character_maximum_length FROM information_schema.columns "
                        + "WHERE table_schema = current_schema() AND table_name = 'alert_intake' "
                        + "AND column_name = 'diagnosis_status'", Integer.class),
                "V17 的 diagnosis_status 列宽必须为 16");
        assertEquals("NO", jdbc.queryForObject(
                "SELECT is_nullable FROM information_schema.columns "
                        + "WHERE table_schema = current_schema() AND table_name = 'alert_intake' "
                        + "AND column_name = 'diagnosis_status'", String.class),
                "V17 的 diagnosis_status 必须 NOT NULL");
        String diagnosisDefault = jdbc.queryForObject(
                "SELECT column_default FROM information_schema.columns "
                        + "WHERE table_schema = current_schema() AND table_name = 'alert_intake' "
                        + "AND column_name = 'diagnosis_status'", String.class);
        assertTrue(diagnosisDefault != null && diagnosisDefault.contains("undiagnosed"),
                "V17 的 diagnosis_status 默认值必须是 undiagnosed，实际：" + diagnosisDefault);
    }

    private static int count(JdbcTemplate jdbc, String sql) {
        Integer n = jdbc.queryForObject(sql, Integer.class);
        return n == null ? 0 : n;
    }
}
