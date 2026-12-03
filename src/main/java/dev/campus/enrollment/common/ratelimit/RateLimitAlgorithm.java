package dev.campus.enrollment.common.ratelimit;

/**
 * 限流算法。
 * <p>
 * 三种实现对应三种真实取舍，不是随便选一个：
 * <ul>
 *   <li>{@link #FIXED_WINDOW}：实现最简单，但窗口边界允许 2 倍突发（前 1 秒打满 + 后 1 秒打满）；</li>
 *   <li>{@link #SLIDING_WINDOW}：任意窗口内严格不超限，代价是每次请求都要清理过期计数；</li>
 *   <li>{@link #TOKEN_BUCKET}：允许配置突发容量，长期平均速率受控，最贴近真实网关行为。</li>
 * </ul>
 * 生产默认用令牌桶：突发是真实存在的（学生课间集中提交），一刀切平滑反而误伤。
 */
public enum RateLimitAlgorithm {
    FIXED_WINDOW,
    SLIDING_WINDOW,
    TOKEN_BUCKET;

    public static RateLimitAlgorithm parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return TOKEN_BUCKET;
        }
        try {
            return valueOf(raw.trim().toUpperCase().replace('-', '_'));
        } catch (IllegalArgumentException unknown) {
            throw new IllegalArgumentException("Unknown rate limit algorithm: " + raw);
        }
    }
}
