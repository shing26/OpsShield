package com.opspilot.store.it;

import com.opspilot.alert.AlertIntake;
import com.opspilot.alert.AlertIntakeStore;
import com.opspilot.incident.IncidentComment;
import com.opspilot.incident.IncidentStore;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * OS-B：关键存储 SQL 在**真实 PostgreSQL 16** 上的行为契约。
 *
 * <p>覆盖两处只有真库才能证明的东西：
 * <ul>
 *   <li>{@link AlertIntakeStore#touch} 的条件 UPDATE + {@code COALESCE}：缺省字段必须保留旧值
 *       （trace_id 是告警与审计的关联键）；</li>
 *   <li>{@link IncidentStore#lockIncident} 的 {@code SELECT ... FOR UPDATE}：同一事故的两个并发
 *       追加必须串行化，第二个事务真的阻塞，且最终两条评论都在、顺序确定。</li>
 * </ul>
 *
 * <p>H2 的 PostgreSQL 兼容模式与 Mockito 都证明不了这两件事：前者不实现 PostgreSQL 的行锁
 * 等待语义细节，后者只会验证「调用了哪个方法」。容器起不来时 Testcontainers 直接失败，
 * 迁移不成立时错误里带 Flyway 的版本/SQL，不会与本类的断言混淆。
 */
@Testcontainers
class PostgresStoreStorageIT {

    private static final String TENANT = "tenant-a";
    private static final String ALERT = "alertname|job|E500|firing";
    private static final String INCIDENT = "INC-PG-1";

    @Container
    static final PostgreSQLContainer PG = new PostgreSQLContainer(DockerImageName.parse("postgres:16"))
            .withDatabaseName("opspilot")
            .withUsername("opspilot")
            .withPassword("opspilot");

    private static DataSource ds;
    private static JdbcTemplate jdbc;
    private static AlertIntakeStore alertStore;
    private static IncidentStore incidentStore;
    private static TransactionTemplate tx;

    @BeforeAll
    static void migrateAndWire() {
        ds = PostgresItSupport.dataSource(PG);
        try {
            PostgresItSupport.flyway(ds).migrate();
        } catch (RuntimeException e) {
            fail("Flyway 在真实 PostgreSQL 16 上迁移失败（不是容器问题）：" + e.getMessage(), e);
        }
        jdbc = new JdbcTemplate(ds);
        alertStore = new AlertIntakeStore(jdbc);
        incidentStore = new IncidentStore(jdbc);
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
    }

    @BeforeEach
    void resetRows() {
        jdbc.execute("TRUNCATE TABLE alert_intake, incident_comments, incidents RESTART IDENTITY");
    }

    @Test
    void alertIntakeTouchRefreshesOnlyProvidedFieldsAndKeepsOthers() {
        Instant firstSeen = Instant.parse("2026-12-01T10:00:00.500Z");
        alertStore.insert(new AlertIntake(TENANT, ALERT, "trace-1", "svc-a", "prod", "E500",
                "first summary", "firing", firstSeen, firstSeen, 1, null));

        AlertIntake inserted = alertStore.find(TENANT, ALERT).orElseThrow();
        assertEquals("trace-1", inserted.traceId());
        assertEquals(1, inserted.seenCount());

        // 只给 last_seen：其余字段全传 null，COALESCE 必须保留旧值而不是刷成空串。
        Instant touchedAt = Instant.parse("2026-12-01T10:05:00.500Z");
        assertEquals(1, alertStore.touch(TENANT, ALERT, null, null, null, null, null, null, touchedAt),
                "已存在的告警 touch 必须命中 1 行");

        AlertIntake coalesced = alertStore.find(TENANT, ALERT).orElseThrow();
        assertEquals(2, coalesced.seenCount(), "touch 必须把 seen_count +1");
        assertEquals(touchedAt, coalesced.lastSeen(), "touch 必须刷新 last_seen");
        assertEquals(firstSeen, coalesced.firstSeen(), "first_seen 不得被 touch 改写");
        assertEquals("trace-1", coalesced.traceId(), "COALESCE 必须保留旧 trace_id");
        assertEquals("first summary", coalesced.summary(), "COALESCE 必须保留旧 summary");
        assertEquals("svc-a", coalesced.service(), "COALESCE 必须保留旧 service");
        assertEquals("prod", coalesced.env(), "COALESCE 必须保留旧 env");
        assertEquals("E500", coalesced.errorCode(), "COALESCE 必须保留旧 error_code");
        assertEquals("firing", coalesced.alertStatus(), "COALESCE 必须保留旧 alert_status");

        // 提供新值时照常覆盖，证明显式值没有被 COALESCE 也挡掉。
        Instant updatedAt = Instant.parse("2026-12-01T10:10:00.500Z");
        assertEquals(1, alertStore.touch(TENANT, ALERT, "trace-2", "new summary", "svc-b",
                "staging", "E502", "resolved", updatedAt));
        AlertIntake updated = alertStore.find(TENANT, ALERT).orElseThrow();
        assertEquals(3, updated.seenCount());
        assertEquals("trace-2", updated.traceId());
        assertEquals("new summary", updated.summary());
        assertEquals("svc-b", updated.service());
        assertEquals("staging", updated.env());
        assertEquals("E502", updated.errorCode());
        assertEquals("resolved", updated.alertStatus());
        assertEquals(updatedAt, updated.lastSeen());

        assertEquals(0, alertStore.touch(TENANT, "alert-missing", null, null, null, null, null, null,
                        updatedAt),
                "不存在的告警 touch 必须返回 0，由调用方回退 insert");
        assertTrue(alertStore.find(TENANT, "alert-missing").isEmpty(),
                "touch 不得凭空插入一行");

        assertEquals(1, alertStore.markIncident(TENANT, ALERT, INCIDENT));
        assertEquals(INCIDENT, alertStore.find(TENANT, ALERT).orElseThrow().incidentId());
    }

    /** 主键是 (tenant, alert_id)：同一 alertId 在两个租户必须是两行，不能互相覆盖。 */
    @Test
    void alertIdentityIsScopedByTenant() {
        Instant at = Instant.parse("2026-12-01T11:00:00.500Z");
        alertStore.insert(new AlertIntake(TENANT, ALERT, "trace-a", "svc-a", "prod", "E500",
                "tenant-a summary", "firing", at, at, 1, null));
        alertStore.insert(new AlertIntake("tenant-b", ALERT, "trace-b", "svc-b", "prod", "E500",
                "tenant-b summary", "firing", at, at, 1, null));

        assertEquals("tenant-a summary", alertStore.find(TENANT, ALERT).orElseThrow().summary());
        assertEquals("tenant-b summary",
                alertStore.find("tenant-b", ALERT).orElseThrow().summary());
        assertEquals(2, alertStore.recent(0, 10).size(), "面板跨租户读取必须看到两行");
    }

    /**
     * OS-ALERT-1：V17 diagnosis_status 在真实 PostgreSQL 上的生命周期契约——
     * firing 先落 undiagnosed；诊断成功置 diagnosed（失败不回退已诊断）；resolved 幂等；
     * resolved 后重开同一行时重置为 undiagnosed。
     */
    @Test
    void alertDiagnosisLifecycleUsesV17Column() {
        String alert = "am-0123456789abcdef";
        Instant at = Instant.parse("2026-12-01T12:00:00.500Z");
        alertStore.insert(new AlertIntake(TENANT, alert, "am-trace-1", "svc", "prod", "E1",
                "first", "firing", at, at, 1, null));
        AlertIntake inserted = alertStore.find(TENANT, alert).orElseThrow();
        assertEquals("undiagnosed", inserted.diagnosisStatus(), "新行默认必须是未诊断");

        Instant t2 = at.plusSeconds(30);
        assertEquals(1, alertStore.touchFiring(TENANT, alert, "am-trace-2", "second", "svc",
                "prod", "E1", t2));
        AlertIntake refired = alertStore.find(TENANT, alert).orElseThrow();
        assertEquals(2, refired.seenCount());
        assertEquals("firing", refired.alertStatus());
        assertEquals("undiagnosed", refired.diagnosisStatus());

        assertEquals(1, alertStore.markDiagnosed(TENANT, alert));
        assertEquals("diagnosed", alertStore.find(TENANT, alert).orElseThrow().diagnosisStatus());
        // 失败/拒答/SOP 的 markUndiagnosed 不得把已诊断行退回未诊断。
        assertEquals(0, alertStore.markUndiagnosed(TENANT, alert));
        assertEquals("diagnosed", alertStore.find(TENANT, alert).orElseThrow().diagnosisStatus());

        Instant t3 = at.plusSeconds(60);
        assertEquals(1, alertStore.markResolved(TENANT, alert, t3));
        AlertIntake resolved = alertStore.find(TENANT, alert).orElseThrow();
        assertEquals("resolved", resolved.alertStatus());
        assertEquals(0, alertStore.markResolved(TENANT, alert, at.plusSeconds(90)),
                "重复 resolved 必须幂等返回 0");
        assertEquals(t3, alertStore.find(TENANT, alert).orElseThrow().lastSeen());
        assertEquals(0, alertStore.markDiagnosed(TENANT, alert),
                "已 resolved 的行不得再被诊断回填改写");

        Instant t4 = at.plusSeconds(120);
        assertEquals(1, alertStore.touchFiring(TENANT, alert, "am-trace-3", "reopened", "svc",
                "prod", "E1", t4));
        AlertIntake reopened = alertStore.find(TENANT, alert).orElseThrow();
        assertEquals(3, reopened.seenCount());
        assertEquals("firing", reopened.alertStatus());
        assertEquals("undiagnosed", reopened.diagnosisStatus(),
                "resolved 后再次 firing 必须重置为未诊断（上一轮结论不能冒充本轮）");
    }

    /**
     * AC4：同一事故的并发评论追加。第一个事务持 {@code FOR UPDATE} 行锁不提交时，
     * 第二个事务必须阻塞在 lockIncident 上；第一个提交后两条评论都在，且顺序确定。
     */
    @Test
    void forUpdateSerialisesConcurrentCommentAppends() throws Exception {
        jdbc.update("INSERT INTO incidents (incident_id, tenant, client_id, title, query, source,"
                        + " status, created_by) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                INCIDENT, TENANT, "cid-pg-lock", "PG FOR UPDATE 用例", "排查", "manual", "open", "alice");

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch firstLocked = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        CountDownLatch secondAttempting = new CountDownLatch(1);
        try {
            Future<Long> first = pool.submit(() -> tx.execute(status -> {
                assertTrue(incidentStore.lockIncident(TENANT, INCIDENT),
                        "已存在的事故必须能加行锁");
                firstLocked.countDown();
                await(releaseFirst);
                return incidentStore.insertComment(TENANT, INCIDENT, "alice", "first", null, Instant.now());
            }));

            assertTrue(firstLocked.await(10, TimeUnit.SECONDS),
                    "第一个事务 10s 内未拿到 FOR UPDATE 行锁");

            Future<Long> second = pool.submit(() -> {
                secondAttempting.countDown();
                long start = System.nanoTime();
                tx.executeWithoutResult(status -> {
                    assertTrue(incidentStore.lockIncident(TENANT, INCIDENT),
                            "另一个事务最终也必须能拿到行锁");
                    incidentStore.insertComment(TENANT, INCIDENT, "bob", "second", null, Instant.now());
                });
                return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            });

            assertTrue(secondAttempting.await(10, TimeUnit.SECONDS),
                    "第二个事务 10s 内未开始");
            Thread.sleep(300);
            assertFalse(second.isDone(),
                    "第一个事务仍持有 FOR UPDATE 时，第二个事务不得完成（否则行锁没有生效）");

            releaseFirst.countDown();

            long secondWaitedMs = second.get(10, TimeUnit.SECONDS);
            long firstCommentId = first.get(10, TimeUnit.SECONDS);
            assertTrue(secondWaitedMs >= 200,
                    "第二个事务必须阻塞到第一个事务提交，实测仅等待 " + secondWaitedMs + "ms");

            assertEquals(2, incidentStore.countComments(TENANT, INCIDENT),
                    "串行化后两条评论都必须落库，不能丢更新");

            List<IncidentComment> comments = incidentStore.listComments(TENANT, INCIDENT, 0, 10);
            assertEquals(List.of("first", "second"),
                    comments.stream().map(IncidentComment::body).toList(),
                    "评论顺序必须由串行化后的 comment_id 决定");
            assertEquals(firstCommentId, comments.get(0).commentId());
            assertTrue(comments.get(1).commentId() > firstCommentId,
                    "第二条评论必须拿到更大的自增 id");
        } finally {
            releaseFirst.countDown();
            pool.shutdownNow();
            pool.awaitTermination(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void lockIncidentReturnsFalseForMissingOrForeignIncident() {
        jdbc.update("INSERT INTO incidents (incident_id, tenant, client_id, title, query, source,"
                        + " status, created_by) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                INCIDENT, TENANT, "cid-pg-lock", "PG FOR UPDATE 用例", "排查", "manual", "open", "alice");

        assertFalse(incidentStore.lockIncident(TENANT, "INC-MISSING"),
                "不存在的事故必须返回 false（调用方按 404，不泄漏存在性）");
        assertFalse(incidentStore.lockIncident("tenant-b", INCIDENT),
                "跨租户不得锁到别人的事故");
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("等待第一个事务释放行锁超时");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待行锁被中断", e);
        }
    }
}
