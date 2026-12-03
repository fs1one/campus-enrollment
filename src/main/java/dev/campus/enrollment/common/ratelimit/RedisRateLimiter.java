package dev.campus.enrollment.common.ratelimit;

import java.util.List;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;

/**
 * 基于 Redis Lua 的限流器：三种算法共用一套调用入口，脚本内原子执行。
 * <p>
 * 为什么必须是 Lua：读-算-写三步分开执行时，高并发下会超发。Redis 单线程执行脚本，
 * 天然把"判断 + 扣减"合成一个原子操作。
 */
public class RedisRateLimiter {

    /** 固定窗口：INCR 后在首次写入时设过期。边界问题见算法枚举的说明。 */
    private static final RedisScript<Long> FIXED_WINDOW = new DefaultRedisScript<>(
            "local current = redis.call('INCR', KEYS[1]) "
                    + "if current == 1 then redis.call('PEXPIRE', KEYS[1], ARGV[1]) end "
                    + "if current > tonumber(ARGV[2]) then return 0 end "
                    + "return 1",
            Long.class);

    /**
     * 滑动窗口：ZSET 存每次请求的时间戳，先清理窗口外的，再判断数量。
     * <p>
     * 用「毫秒时间戳 + 随机后缀」做 member，避免同一毫秒的并发请求互相覆盖。
     */
    private static final RedisScript<Long> SLIDING_WINDOW = new DefaultRedisScript<>(
            "local now = tonumber(ARGV[1]) "
                    + "local window = tonumber(ARGV[2]) "
                    + "local limit = tonumber(ARGV[3]) "
                    + "redis.call('ZREMRANGEBYSCORE', KEYS[1], 0, now - window) "
                    + "local count = redis.call('ZCARD', KEYS[1]) "
                    + "if count >= limit then return 0 end "
                    + "redis.call('ZADD', KEYS[1], now, ARGV[4]) "
                    + "redis.call('PEXPIRE', KEYS[1], window) "
                    + "return 1",
            Long.class);

    /**
     * 令牌桶：按流逝时间补充令牌，桶满则丢弃多余令牌。
     * <p>
     * 状态用 HASH 存 tokens + 上次刷新时间。补充速率 = capacity / window，
     * 这样 capacity 和「每窗口配额」是同一个数，配置上更直观。
     */
    private static final RedisScript<Long> TOKEN_BUCKET = new DefaultRedisScript<>(
            "local capacity = tonumber(ARGV[1]) "
                    + "local window = tonumber(ARGV[2]) "
                    + "local now = tonumber(ARGV[3]) "
                    + "local state = redis.call('HMGET', KEYS[1], 'tokens', 'ts') "
                    + "local tokens = tonumber(state[1]) "
                    + "local ts = tonumber(state[2]) "
                    + "if tokens == nil then tokens = capacity; ts = now end "
                    + "local refillRate = capacity / window "
                    + "local elapsed = math.max(0, now - ts) "
                    + "tokens = math.min(capacity, tokens + elapsed * refillRate) "
                    + "local allowed = 0 "
                    + "if tokens >= 1 then tokens = tokens - 1; allowed = 1 end "
                    + "redis.call('HSET', KEYS[1], 'tokens', tokens, 'ts', now) "
                    + "redis.call('PEXPIRE', KEYS[1], math.ceil(window * 2)) "
                    + "return allowed",
            Long.class);

    private final StringRedisTemplate redis;

    public RedisRateLimiter(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /**
     * @param key      限流键，含业务前缀
     * @param limit    窗口内允许的请求数
     * @param windowMs 窗口长度（毫秒）
     * @param algorithm 算法
     * @return true 表示放行
     */
    public boolean tryAcquire(String key, int limit, long windowMs, RateLimitAlgorithm algorithm) {
        if (limit <= 0) {
            return true;
        }
        long now = System.currentTimeMillis();
        Long allowed = switch (algorithm) {
            case FIXED_WINDOW -> redis.execute(FIXED_WINDOW, List.of(key),
                    String.valueOf(windowMs), String.valueOf(limit));
            case SLIDING_WINDOW -> redis.execute(SLIDING_WINDOW, List.of(key),
                    String.valueOf(now), String.valueOf(windowMs), String.valueOf(limit),
                    now + "-" + Thread.currentThread().getId() + "-" + System.nanoTime());
            case TOKEN_BUCKET -> redis.execute(TOKEN_BUCKET, List.of(key),
                    String.valueOf(limit), String.valueOf(windowMs), String.valueOf(now));
        };
        return allowed != null && allowed == 1L;
    }
}
