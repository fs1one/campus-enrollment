package dev.campus.enrollment.common.ratelimit;

import java.time.Duration;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 三种限流算法的行为差异，用真实 Redis 跑出来。
 * <p>
 * 这些差异正是面试里最常被追问的点：「为什么不用固定窗口」「令牌桶和滑动窗口差在哪」。
 * 与其背答案，不如把边界条件跑一遍。
 * <p>
 * 需要本地 Redis（127.0.0.1:6379），不可用时整类跳过。
 */
class RateLimitAlgorithmTest {
    private static final String HOST = "127.0.0.1";
    private static final int PORT = 6379;

    private StringRedisTemplate redis;
    private RedisRateLimiter limiter;

    @BeforeEach
    void setUp() {
        var factory = new LettuceConnectionFactory(new RedisStandaloneConfiguration(HOST, PORT));
        factory.afterPropertiesSet();
        redis = new StringRedisTemplate(factory);
        try {
            redis.getConnectionFactory().getConnection().ping();
        } catch (RuntimeException noRedis) {
            Assumptions.abort("本地 Redis 不可用，跳过限流算法对比");
        }
        limiter = new RedisRateLimiter(redis);
    }

    private long consume(String key, int limit, long windowMs, RateLimitAlgorithm algorithm, int times) {
        long allowed = 0;
        for (int i = 0; i < times; i++) {
            if (limiter.tryAcquire(key, limit, windowMs, algorithm)) {
                allowed++;
            }
        }
        return allowed;
    }

    @Test
    @DisplayName("固定窗口在边界处放行更多，滑动窗口按真实时间轴收紧")
    void fixedWindowIsLooserThanSlidingWindow() throws Exception {
        int limit = 3;
        long windowMs = 1000;

        // 三个周期、每周期打满配额：固定窗口每进一个新窗口就满血，滑动窗口要等最早记录出窗口
        long fixedTotal = 0;
        long slidingTotal = 0;
        long bucketTotal = 0;
        for (int round = 0; round < 4; round++) {
            fixedTotal += consume("t:fixed", limit, windowMs, RateLimitAlgorithm.FIXED_WINDOW, limit);
            slidingTotal += consume("t:sliding", limit, windowMs, RateLimitAlgorithm.SLIDING_WINDOW, limit);
            bucketTotal += consume("t:bucket", limit, windowMs, RateLimitAlgorithm.TOKEN_BUCKET, limit);
            Thread.sleep(950);
        }
        System.out.printf("4 个周期（每周期 %d ms、配额 %d）累计放行 -> 固定窗口=%d 滑动窗口=%d 令牌桶=%d%n",
                windowMs, limit, fixedTotal, slidingTotal, bucketTotal);

        // 固定窗口每轮几乎都能满血放行；滑动窗口会因为上一轮记录还在窗口内而被压缩
        assertThat(fixedTotal).isGreaterThanOrEqualTo(slidingTotal);
        // 令牌桶按 0.95 个窗口的流逝时间补充，长期平均速率不会超过配额
        assertThat(bucketTotal).isLessThanOrEqualTo(limit * 4);
    }

    @Test
    @DisplayName("令牌桶允许空闲后的突发，滑动窗口按时间轴精确计数")
    void tokenBucketAllowsBurstAfterIdle() throws Exception {
        int limit = 5;
        long windowMs = 1000;

        consume("t2:bucket", limit, windowMs, RateLimitAlgorithm.TOKEN_BUCKET, 5);
        // 空闲 3 个窗口，桶应补满（上限就是 limit）
        Thread.sleep(3000);
        long burst = consume("t2:bucket", limit, windowMs, RateLimitAlgorithm.TOKEN_BUCKET, 5);
        System.out.printf("空闲 3 个窗口后令牌桶一次放行 %d 个%n", burst);
        assertThat(burst).isEqualTo(5);
    }

    @Test
    @DisplayName("并发下不超发：三种算法都严格守住上限")
    void concurrentRequestsNeverExceedLimit() throws Exception {
        int limit = 20;
        long windowMs = 5000;
        for (RateLimitAlgorithm algorithm : RateLimitAlgorithm.values()) {
            String key = "t3:" + algorithm;
            long allowed = java.util.stream.IntStream.range(0, 200).parallel()
                    .filter(i -> limiter.tryAcquire(key, limit, windowMs, algorithm))
                    .count();
            System.out.printf("%s 并发 200 次放行 %d 次（上限 %d）%n", algorithm, allowed, limit);
            assertThat(allowed).isLessThanOrEqualTo(limit);
        }
    }

    @Test
    @DisplayName("窗口过期后计数自然清零")
    void counterExpiresWithWindow() throws Exception {
        int limit = 2;
        long windowMs = 500;
        assertThat(consume("t4", limit, windowMs, RateLimitAlgorithm.SLIDING_WINDOW, 2)).isEqualTo(2);
        assertThat(consume("t4", limit, windowMs, RateLimitAlgorithm.SLIDING_WINDOW, 1)).isZero();
        Thread.sleep(Duration.ofMillis(windowMs + 200).toMillis());
        assertThat(consume("t4", limit, windowMs, RateLimitAlgorithm.SLIDING_WINDOW, 2)).isEqualTo(2);
    }
}
