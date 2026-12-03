package com.opspilot.store;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.redisson.api.RKeys;
import org.redisson.api.RedissonClient;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * live 后端的 TTL 接缝（G1-W1.3）：{@code expire} 必须落到 Redis 的过期命令上，
 * 且用**毫秒精度**——秒级精度会让短 TTL 用例与内存后端产生可观测差异。
 *
 * <p>同时锁一条安全语义：非正 TTL 不能变成"永不过期"（Redis EXPIRE 0 的实际语义是立即删除，
 * 而在这个接缝里"想删就删"必须显式），否则 SOP 键会在一次配置错误后永久驻留。
 */
class RedisKvStoreTest {

    private final RedissonClient redisson = mock(RedissonClient.class);
    private final RKeys keys = mock(RKeys.class);
    private final RedisKvStore kv = new RedisKvStore(redisson);

    @Test
    void expireDelegatesWithMillisPrecision() {
        when(redisson.getKeys()).thenReturn(keys);
        when(keys.expire("sop:t1:steps", Duration.ofDays(7).toMillis(), TimeUnit.MILLISECONDS))
                .thenReturn(true);

        assertTrue(kv.expire("sop:t1:steps", Duration.ofDays(7)));
        verify(keys).expire("sop:t1:steps", 604_800_000L, TimeUnit.MILLISECONDS);
    }

    /** Retry-After 用：毫秒向上取整到秒；Redis 的 -1（无 TTL）/ -2（不存在）一律归一成 0。 */
    @Test
    void ttlSecondsNormalisesRedisSentinelValues() {
        when(redisson.getKeys()).thenReturn(keys);
        when(keys.remainTimeToLive("k")).thenReturn(1_500L);
        assertEquals(2L, kv.ttlSeconds("k"));
        when(keys.remainTimeToLive("none")).thenReturn(-2L);
        assertEquals(0L, kv.ttlSeconds("none"));
        when(keys.remainTimeToLive("forever")).thenReturn(-1L);
        assertEquals(0L, kv.ttlSeconds("forever"));
    }

    @Test
    void missingKeyReportsFalseWithoutCreatingIt() {
        when(redisson.getKeys()).thenReturn(keys);
        when(keys.expire("nope", 60_000L, TimeUnit.MILLISECONDS)).thenReturn(false);

        assertFalse(kv.expire("nope", Duration.ofMinutes(1)));
    }

    /**
     * 前缀删除是**字面前缀**语义（与 {@link MemoryKvStore} 一致），落到 Redis 必须变成
     * {@code prefix + "*"}：原样传 {@code cache:l1:} 给 deleteByPattern 会按 glob 解释、
     * 一条都匹配不到，L1 flush 与 reingest 前的 SOP 清理都会静默删 0 条。
     */
    @Test
    void deleteByPrefixAppendsGlobStarForLiteralPrefix() {
        when(redisson.getKeys()).thenReturn(keys);
        when(keys.deleteByPattern("cache:l1:*")).thenReturn(3L);

        assertEquals(3L, kv.deleteByPrefix("cache:l1:"));
        verify(keys).deleteByPattern("cache:l1:*");
    }

    /**
     * prefix 自带的 glob 元字符必须先转义，否则 {@code a*b} 会删到前缀以外的键。
     * 反斜杠自身也是元字符，故 {@code \e} 变成 {@code \\e}——只留一个反斜杠会被 Redis
     * 当成对 {@code e} 的转义，从而匹配不到以字面反斜杠开头的键。
     */
    @Test
    void deleteByPrefixEscapesGlobMetacharacters() {
        when(redisson.getKeys()).thenReturn(keys);
        when(keys.deleteByPattern("a\\*b\\?c\\[d\\]\\\\e:*")).thenReturn(1L);

        assertEquals(1L, kv.deleteByPrefix("a*b?c[d]\\e:"));
        verify(keys).deleteByPattern("a\\*b\\?c\\[d\\]\\\\e:*");
    }

    /** 删除条数原样透传，调用方（L1 flush）据此回报。 */
    @Test
    void deleteByPrefixPassesThroughDeletedCount() {
        when(redisson.getKeys()).thenReturn(keys);
        when(keys.deleteByPattern("sop:t1:*")).thenReturn(42L);

        assertEquals(42L, kv.deleteByPrefix("sop:t1:"));
        verify(keys).deleteByPattern("sop:t1:*");
    }

    @Test
    void nonPositiveTtlMeansDeleteNotNeverExpire() {
        when(redisson.getKeys()).thenReturn(keys);
        when(keys.delete("k")).thenReturn(1L);

        assertTrue(kv.expire("k", Duration.ZERO), "0 TTL 等价于立即删除（返回是否删到了键）");
        verify(keys).delete("k");

        when(keys.delete("gone")).thenReturn(0L);
        assertFalse(kv.expire("gone", Duration.ofSeconds(-1)));
    }
}
