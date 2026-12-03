package dev.campus.enrollment.common.configuration;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.github.benmanes.caffeine.cache.Caffeine;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.cache.caffeine.CaffeineCacheManager;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 缓存雪崩防护：统一 TTL 会让同一波写入的 key 在同一毫秒集体失效。
 * <p>
 * 这里验证随机抖动确实把过期时刻摊开了——统一 TTL 时，跨越过期点后应该 100% 未命中；
 * 加了抖动后，同一个时间点上必然有一部分还活着。
 */
class CacheJitterTest {

    private CaffeineCacheManager manager(long ttlMs, double jitterRatio) {
        var manager = new CaffeineCacheManager("probe");
        manager.setCaffeine(Caffeine.newBuilder()
                .maximumSize(10_000)
                .recordStats()
                .expireAfter(new com.github.benmanes.caffeine.cache.Expiry<Object, Object>() {
                    private long ttlWithJitter() {
                        double factor = 1 + (java.util.concurrent.ThreadLocalRandom.current().nextDouble() * 2 - 1) * jitterRatio;
                        return Math.max(1, (long) (TimeUnit.MILLISECONDS.toNanos(ttlMs) * factor));
                    }
                    @Override public long expireAfterCreate(Object key, Object value, long currentTime) {
                        return ttlWithJitter();
                    }
                    @Override public long expireAfterUpdate(Object key, Object value, long currentTime, long currentDuration) {
                        return ttlWithJitter();
                    }
                    @Override public long expireAfterRead(Object key, Object value, long currentTime, long currentDuration) {
                        return currentDuration;
                    }
                }));
        return manager;
    }

    private int survivors(CaffeineCacheManager manager, int keys, long sleepMs) throws Exception {
        var cache = manager.getCache("probe");
        for (int i = 0; i < keys; i++) {
            cache.put("k" + i, "v" + i);
        }
        Thread.sleep(sleepMs);
        var alive = new AtomicInteger();
        for (int i = 0; i < keys; i++) {
            if (cache.get("k" + i) != null) {
                alive.incrementAndGet();
            }
        }
        return alive.get();
    }

    @Test
    @DisplayName("统一 TTL：跨越过期点后全部失效，请求会同时打到数据库")
    void uniformTtlExpiresEverythingAtOnce() throws Exception {
        int survivors = survivors(manager(500, 0.0), 400, 520);
        System.out.printf("统一 TTL 存活 %d / 400%n", survivors);
        assertThat(survivors).isZero();
    }

    @Test
    @DisplayName("随机 TTL：同一时间点仍有部分存活，过期被摊开")
    void jitteredTtlSpreadsExpiry() throws Exception {
        int survivors = survivors(manager(500, 0.2), 400, 520);
        System.out.printf("抖动 TTL（±20%%）存活 %d / 400%n", survivors);
        // TTL 落在 400–600ms；睡 520ms 后，TTL 小于 520 的已失效，大于的还活着
        assertThat(survivors).isGreaterThan(20).isLessThan(400);
    }
}
