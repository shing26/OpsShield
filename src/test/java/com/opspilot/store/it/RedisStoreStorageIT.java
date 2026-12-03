package com.opspilot.store.it;

import com.opspilot.cache.L1CacheService;
import com.opspilot.config.OpsPilotProperties;
import com.opspilot.store.KvStore;
import com.opspilot.store.RedisKvStore;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * OS-B：{@link RedisKvStore} / {@link L1CacheService} 在**真实 redis:7-alpine** 上的契约测试。
 *
 * <p>现有的 {@code RedisKvStoreTest} 全部基于 Mockito，能证明「调用了哪个 Redisson 方法」，
 * 但证明不了「Redis 真的按这个语义执行」——例如 TTL 是否真的到期、键在 Redis 里长什么样、
 * maxmemory 策略下哪些键会被淘汰。本类只补这一层，不重复单测已经钉住的分支。
 *
 * <p>容器固定 {@code redis:7-alpine}，并按 docker-compose.yml 的 live 形态启动
 * {@code --maxmemory-policy volatile-lru}：那条策略是「L1 与 SOP 清单键都有 TTL、
 * 无 TTL 的键永不被淘汰」这一生产约定的执行点，必须可观测。
 *
 * <p>TTL 用例等待**真实时间**（短 TTL，不 mock 时钟）；容器起不来时 Testcontainers 会直接
 * 抛错并使整类失败，不会静默跳过（本类没有 assumeTrue / @Disabled）。
 */
@Testcontainers
class RedisStoreStorageIT {

    private static final int REDIS_PORT = 6379;
    private static final String TENANT = "tenant-a";
    private static final String FINGERPRINT = "c817f438192dbb63f17859b36e149f81";

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(REDIS_PORT)
            .withCommand("redis-server", "--maxmemory", "4mb", "--maxmemory-policy", "volatile-lru")
            .waitingFor(Wait.forLogMessage(".*Ready to accept connections.*", 1));

    private static RedissonClient redisson;
    private static KvStore kv;
    private static L1CacheService l1;

    @BeforeAll
    static void connect() {
        Config cfg = new Config();
        cfg.useSingleServer()
                .setAddress("redis://" + REDIS.getHost() + ":" + REDIS.getMappedPort(REDIS_PORT));
        redisson = Redisson.create(cfg);
        kv = new RedisKvStore(redisson);
        l1 = new L1CacheService(kv, props());
    }

    @AfterAll
    static void disconnect() {
        if (redisson != null) {
            redisson.shutdown();
        }
    }

    /** 每个用例从空库开始：上一个用例的键（尤其无 TTL 的键）不得影响淘汰断言。 */
    @BeforeEach
    void flush() {
        redisson.getKeys().flushall();
    }

    private static OpsPilotProperties props() {
        // 与 L1CacheServiceTest 同一构造口径：l1-ttl-hours=2（application.yml 的默认值）。
        return new OpsPilotProperties(null, null, null, null,
                new OpsPilotProperties.Cache(2, 0.95), null, null, null);
    }

    @Test
    void setGetDeleteRoundTripOnRealRedis() {
        String key = "cache:l1:" + TENANT + ":3:roundtrip";

        kv.setString(key, "{\"answer\":1}", Duration.ofMinutes(10));
        assertEquals("{\"answer\":1}", kv.getString(key));
        assertTrue(kv.exists(key), "写入后 exists 必须为 true");
        long ttl = kv.ttlSeconds(key);
        assertTrue(ttl > 0 && ttl <= 600, "ttlSeconds 必须反映真实剩余 TTL（秒），实际 " + ttl);

        kv.delete(key);
        assertNull(kv.getString(key), "delete 后不得再读到值");
        assertFalse(kv.exists(key), "delete 后 exists 必须为 false");
        assertEquals(0L, kv.ttlSeconds(key), "键不存在时 ttlSeconds 必须归一成 0");
    }

    /** AC5：等待真实过期，不 mock 时钟。 */
    @Test
    void shortTtlExpiresForReal() throws Exception {
        String key = "cache:l1:" + TENANT + ":3:expires";
        kv.setString(key, "v", Duration.ofMillis(400));
        assertEquals("v", kv.getString(key));

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (kv.exists(key) && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        assertFalse(kv.exists(key), "400ms TTL 必须在真实 Redis 上过期；10s 内仍存在说明 TTL 没落到键上");
        assertNull(kv.getString(key));
    }

    /** KvStore.expire 的契约：给已有键打 TTL；键不存在返回 false 且不创建。 */
    @Test
    void expireAppliesToExistingKeyAndNeverCreatesOne() throws Exception {
        String key = "sop:" + TENANT + ":steps";
        kv.setString(key, "[]", Duration.ofDays(7));
        assertTrue(kv.expire(key, Duration.ofMillis(400)), "已有键必须能被打上 TTL");

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (kv.exists(key) && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        assertFalse(kv.exists(key), "expire 设置的 400ms TTL 必须在真实 Redis 上生效");

        String missing = "sop:" + TENANT + ":missing";
        assertFalse(kv.expire(missing, Duration.ofMinutes(1)), "不存在的键不得被 expire 凭空创建");
        assertFalse(kv.exists(missing));
    }

    /** 键形状：{@code cache:l1:<tenant>:<authLevel>:<fingerprint>}，租户段原样落库、不串租户。 */
    @Test
    void l1KeyShapeKeepsTenantSegmentVerbatim() {
        String fpA = "fingerprint-a";
        l1.put(TENANT, 3, fpA, "{\"a\":1}");
        l1.put("tenant-b", 3, fpA, "{\"b\":2}");

        Set<String> raw = new LinkedHashSet<>();
        for (String key : redisson.getKeys().getKeysByPattern("cache:l1:*")) {
            raw.add(key);
        }

        assertEquals(Set.of("cache:l1:" + TENANT + ":3:" + fpA,
                        "cache:l1:tenant-b:3:" + fpA), raw,
                "L1 键必须由 tenant/authLevel/fingerprint 原样组成，且不同租户各占一键");
    }

    /** L1 的 TTL 来自 opspilot.cache.l1-ttl-hours（默认 2h），必须真的落到 Redis 键上。 */
    @Test
    void l1TtlMatchesConfiguredHours() {
        l1.put(TENANT, 3, FINGERPRINT, "{}");

        long ttl = kv.ttlSeconds(l1.key(TENANT, 3, FINGERPRINT));
        assertTrue(ttl > 7000 && ttl <= 7200,
                "l1-ttl-hours=2 应留下约 7200s 的剩余 TTL，实际 " + ttl);
    }

    /**
     * L1 flush 的契约是「按前缀删」；memory 后端与既有单测都按前缀语义断言。
     *
     * <p>这一条在 Redis 上必须同样成立：flush 只清 L1，不碰 SOP 等其它前缀。
     */
    @Test
    void l1FlushDeletesOnlyKeysUnderItsPrefix() {
        String l1Key = l1.key(TENANT, 3, FINGERPRINT);
        String sopKey = "sop:" + TENANT + ":steps";
        l1.put(TENANT, 3, FINGERPRINT, "{}");
        kv.setString(sopKey, "[]", Duration.ofDays(7));

        assertEquals(1L, l1.flush(),
                "flush 必须按 'cache:l1:' 前缀删掉 1 条 L1 键（0 表示前缀语义没落到 Redis 上）");
        assertFalse(kv.exists(l1Key), "flush 后 L1 键必须不存在");
        assertTrue(kv.exists(sopKey), "flush 不得误删 L1 前缀之外的键");
    }

    /**
     * docker-compose 的 live 形态用 {@code volatile-lru}：内存压力下只淘汰带 TTL 的键，
     * 无 TTL 的 SOP 兜底键必须留下。这里直接写 L1 条目制造压力，观察策略的真实行为。
     */
    @Test
    void volatileLruEvictsTtlEntriesButKeepsNoTtlFallback() {
        String fallback = "sop:" + TENANT + ":steps";
        // mapPut 不设 TTL：正是 compose 注释里「无 TTL 的 SOP 兜底键」的形态。
        kv.mapPut(fallback, "sop-1", "fallback-body");

        String payload = "x".repeat(16 * 1024);
        int written = 700;
        for (int i = 0; i < written; i++) {
            l1.put(TENANT, 3, "evict-%04d".formatted(i), payload);
        }

        assertTrue(kv.exists(fallback),
                "volatile-lru 不得淘汰无 TTL 的 SOP 兜底键（否则 SOP 兜底会随内存压力消失）");

        long live = 0;
        for (String ignored : redisson.getKeys().getKeysByPattern("*")) {
            live++;
        }
        assertTrue(live < written,
                "4mb maxmemory + 约 11MB 写入必须观察到淘汰；实际存活 " + live + " 条（写入 " + written + "）");
    }
}
