package dev.campus.enrollment.common.configuration;

import java.time.Duration;

import java.util.concurrent.atomic.AtomicInteger;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import dev.campus.enrollment.common.web.ErrorResponse;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;


import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 选课提交的写入限流：同一名学生每分钟的提交配额。
 * <p>
 * 计数优先走 Redis（{@code INCR + EXPIRE} 的 Lua 脚本，跨实例共享），Redis 不可用时退回本地
 * Caffeine 计数并打 {@code enrollment.rate.redis.fallback} 指标。
 * <p>
 * <b>IP 维度默认关闭</b>：压测证明学校场景下几万学生共享同一 NAT 出口，按 IP 限流会误杀
 * 80% 的正常请求（见 MULTI-INSTANCE.md）。按来源限速是网关/反向代理的职责，不放在应用层。
 */
@Configuration(proxyBeanMethods = false)
public class WriteRateLimitConfiguration implements WebMvcConfigurer {
    private static final String ENROLL_PATH = "^/api/students/\\d+/enrollments/\\d+$";
    private static final String CHECKED = WriteRateLimitConfiguration.class.getName() + ".checked";


    private final boolean enabled;
    private final int studentPerMinute;
    private final int ipPerMinute;
    private final int windowSeconds;
    private final dev.campus.enrollment.common.ratelimit.RateLimitAlgorithm algorithm;
    private final Cache<String, AtomicInteger> fallbackCounters;
    private final ObjectProvider<StringRedisTemplate> redisProvider;
    private final ObjectMapper json;
    private final MeterRegistry metrics;

    public WriteRateLimitConfiguration(
            @Value("${enrollment.rate-limit.enabled:true}") boolean enabled,
            @Value("${enrollment.rate-limit.student-per-minute:30}") int studentPerMinute,
            @Value("${enrollment.rate-limit.ip-per-minute:0}") int ipPerMinute,
            @Value("${enrollment.rate-limit.window-seconds:60}") int windowSeconds,
            @Value("${enrollment.rate-limit.algorithm:token-bucket}") String algorithm,
            ObjectProvider<StringRedisTemplate> redisProvider,
            ObjectMapper json, MeterRegistry metrics) {
        if (studentPerMinute < 1 || studentPerMinute > 10000) throw new IllegalArgumentException("Invalid student rate limit");
        if (ipPerMinute < 0 || ipPerMinute > 100000) throw new IllegalArgumentException("Invalid ip rate limit");
        if (windowSeconds < 1 || windowSeconds > 3600) throw new IllegalArgumentException("Invalid rate limit window");
        this.enabled = enabled;
        this.studentPerMinute = studentPerMinute;
        this.ipPerMinute = ipPerMinute;
        this.windowSeconds = windowSeconds;
        this.algorithm = dev.campus.enrollment.common.ratelimit.RateLimitAlgorithm.parse(algorithm);
        this.redisProvider = redisProvider;
        this.json = json;
        this.metrics = metrics;
        this.fallbackCounters = Caffeine.newBuilder()
                .maximumSize(200_000)
                .expireAfterWrite(Duration.ofSeconds(windowSeconds))
                .build();
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        if (!enabled) {
            return;
        }
        registry.addInterceptor(new HandlerInterceptor() {
            @Override
            public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
                    throws Exception {
                if (!isEnrollmentWrite(request)) {
                    return true;
                }
                // 同一个请求可能被多个匹配路径的拦截器链命中，用请求属性保证只计一次。
                if (request.getAttribute(CHECKED) != null) {
                    return true;
                }
                request.setAttribute(CHECKED, Boolean.TRUE);

                String student = studentOf(request.getRequestURI());
                if (student != null && !allow("enroll:rate:student:" + student, studentPerMinute)) {
                    metrics.counter("enrollment.rate.limited", "scope", "student").increment();
                    reject(response, "STUDENT_RATE_LIMITED", "选课提交过于频繁，请稍后再试",
                            "scope", "student", "limitPerMinute", studentPerMinute);
                    return false;
                }
                if (ipPerMinute > 0 && !allow("enroll:rate:ip:" + clientIp(request), ipPerMinute)) {
                    metrics.counter("enrollment.rate.limited", "scope", "ip").increment();
                    reject(response, "IP_RATE_LIMITED", "该来源提交过于频繁，请稍后再试",
                            "scope", "ip", "limitPerMinute", ipPerMinute);
                    return false;
                }
                return true;
            }
        }).addPathPatterns("/api/students/**");
    }

    /**
     * 优先用 Redis 保证跨实例一致；Redis 不可用时退回本地计数。
     * 本地计数在多实例下会放宽配额，但比"Redis 挂了就完全放开"更安全，且会打指标告警。
     */
    private boolean allow(String key, int limit) {
        if (limit <= 0) {
            return true;
        }
        StringRedisTemplate redis = redisProvider.getIfAvailable();
        if (redis != null) {
            try {
                return new dev.campus.enrollment.common.ratelimit.RedisRateLimiter(redis)
                        .tryAcquire(key, limit, windowSeconds * 1000L, algorithm);
            } catch (RuntimeException unavailable) {
                metrics.counter("enrollment.rate.redis.fallback").increment();
            }
        }
        // Redis 不可用时退回本地固定窗口：多实例下配额会放宽，但比完全放开安全。
        return fallbackCounters.get(key, ignored -> new AtomicInteger()).incrementAndGet() <= limit;
    }

    private void reject(HttpServletResponse response, String code, String message, Object... detail)
            throws java.io.IOException {
        response.setStatus(429);
        response.setHeader("Retry-After", String.valueOf(windowSeconds));
        response.setHeader("Cache-Control", "no-store");
        response.setContentType("application/json;charset=UTF-8");
        var body = new ErrorResponse(code, message, java.util.Map.of(
                String.valueOf(detail[0]), detail[1], String.valueOf(detail[2]), detail[3]));
        json.writeValue(response.getOutputStream(), body);
    }

    private static boolean isEnrollmentWrite(HttpServletRequest request) {
        String method = request.getMethod();
        if (!"PUT".equals(method) && !"DELETE".equals(method)) {
            return false;
        }
        return request.getRequestURI().matches(ENROLL_PATH);
    }

    private static String studentOf(String uri) {
        var matcher = java.util.regex.Pattern.compile("^/api/students/(\\d+)/enrollments/\\d+$").matcher(uri);
        return matcher.matches() ? matcher.group(1) : null;
    }

    private static String clientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return forwarded.split(",")[0].trim();
        }
        return request.getRemoteAddr();
    }
}
