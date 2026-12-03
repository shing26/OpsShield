package com.opspilot.store;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.redisson.api.RAtomicLong;
import org.redisson.api.RBucket;
import org.redisson.api.RMap;
import org.redisson.api.RScoredSortedSet;
import org.redisson.api.RSet;
import org.redisson.api.RedissonClient;

/**
 * live 后端：把 {@link KvStore} 的语义落到 Redisson。**只有存储，没有领域判断**——
 * key 由调用方拼好、TTL 由调用方给、fail-closed 校验留在原服务里（ADR-0022 决策 4）。
 *
 * <p>唯一带语义的一处是 {@link #windowRegister}：它把"修剪 → 计数 → 登记"钉在一个方法里，
 * 因为那是**调用方要的语义**而不是三步 Redis 操作；拆开暴露出去，内存实现就得重新拼一遍，
 * 两边的顺序迟早会漂。行为与重构前的 {@code SlidingWindowService} 逐行等价。
 */
public class RedisKvStore implements KvStore {

    private final RedissonClient redisson;

    public RedisKvStore(RedissonClient redisson) {
        this.redisson = redisson;
    }

    @Override
    public String getString(String key) {
        RBucket<String> bucket = redisson.getBucket(key);
        return bucket.get();
    }

    @Override
    public void setString(String key, String value, Duration ttl) {
        redisson.<String>getBucket(key).set(value, ttl);
    }

    /**
     * {@link KvStore#deleteByPrefix} 是**字面前缀**语义，而 Redisson 的 {@code deleteByPattern}
     * 吃的是 Redis glob：prefix 里的 {@code \ * ? [ ]} 会被当成通配符（无通配符的
     * {@code cache:l1:} 甚至一条都匹配不到）。这里把元字符逐个转义后再补 {@code *}，
     * 让 pattern 层完成删除——不改成 SCAN 后客户端过滤，避免键多时把 Redis 拖住。
     */
    @Override
    public long deleteByPrefix(String prefix) {
        StringBuilder pattern = new StringBuilder(prefix.length() + 8);
        for (int i = 0; i < prefix.length(); i++) {
            char c = prefix.charAt(i);
            if (c == '\\' || c == '*' || c == '?' || c == '[' || c == ']') pattern.append('\\');
            pattern.append(c);
        }
        pattern.append('*');
        return redisson.getKeys().deleteByPattern(pattern.toString());
    }

    @Override
    public long increment(String key, Duration ttlOnCreate) {
        RAtomicLong counter = redisson.getAtomicLong(key);
        long n = counter.incrementAndGet();
        if (n == 1) counter.expire(ttlOnCreate);
        return n;
    }

    @Override
    public long readLong(String key) {
        return redisson.getAtomicLong(key).get();
    }

    /**
     * Redisson 的 {@code remainTimeToLive}：毫秒；-1 = 无 TTL，-2 = 键不存在。
     * 两者都归一成 0——见 {@link KvStore#ttlSeconds(String)} 的契约。
     */
    @Override
    public long ttlSeconds(String key) {
        long ms = redisson.getKeys().remainTimeToLive(key);
        return ms <= 0 ? 0L : (ms + 999L) / 1000L;
    }

    @Override
    public void delete(String key) {
        redisson.getKeys().delete(key);
    }

    /**
     * TTL 交给 Redis 的 {@code PEXPIRE}（毫秒精度，与内存侧同口径；秒级精度会让短 TTL 用例失真）。
     * 键不存在时 Redisson 返回 false 且不创建键，与 {@link KvStore#expire} 的契约一致。
     */
    @Override
    public boolean expire(String key, Duration ttl) {
        long ms = ttl == null ? 0L : ttl.toMillis();
        if (ms <= 0) {
            // 0/负 TTL 在 Redis 语义里等价于立即删除：显式转成 delete，避免"永不过期"的静默歧义
            return redisson.getKeys().delete(key) > 0;
        }
        return redisson.getKeys().expire(key, ms, TimeUnit.MILLISECONDS);
    }

    @Override
    public long windowRegister(String key, long nowMs, long windowMs, String member, Duration ttl) {
        RScoredSortedSet<String> zset = redisson.getScoredSortedSet(key);
        // 清理窗口外成员（本源窗口；不再误删别源成员——key 已掺 source）
        zset.removeRangeByScore(0, true, nowMs - windowMs, true);
        long size = zset.size();
        zset.add(nowMs, member);
        zset.expire(ttl);
        return size;
    }

    @Override
    public void mapPut(String key, String field, String value) {
        redisson.<String, String>getMap(key).put(field, value);
    }

    @Override
    public String mapGet(String key, String field) {
        RMap<String, String> map = redisson.getMap(key);
        return map.get(field);
    }

    @Override
    public boolean mapIsEmpty(String key) {
        return redisson.<String, String>getMap(key).isEmpty();
    }

    @Override
    public List<String> mapValues(String key) {
        RMap<String, String> map = redisson.getMap(key);
        List<String> out = new ArrayList<>();
        for (String v : map.readAllValues()) {
            if (v != null) out.add(String.valueOf(v));
        }
        return out;
    }

    @Override
    public void setAdd(String key, String member) {
        redisson.<String>getSet(key).add(member);
    }

    @Override
    public Set<String> setMembers(String key) {
        RSet<String> set = redisson.getSet(key);
        return new LinkedHashSet<>(set.readAll());
    }

    @Override
    public boolean exists(String key) {
        return redisson.<String>getBucket(key).isExists();
    }

    @Override
    public String backend() {
        return "redis";
    }
}
