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
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 选课提交的写入限流：同一名学生、同一来源 IP 各有一个每分钟配额。
 * <p>
 * 为什么只拦写：读接口已经有 {@link ReadCapacityConfiguration} 的并发上限保护；
 * 真正会造成不公平和资源占用的是「高频提交选课」，这也是外挂脚本的特征。
 * <p>
 * 计数用 Caffeine 本地缓存做一分钟窗口，进程内有效。多实例部署时需要换成 Redis 计数，
 * 这一点写在 ADMISSION.md 的已知限制里，不在这一版里假装解决。
 */
@Configuration(proxyBeanMethods = false)
public class WriteRateLimitConfiguration implements WebMvcConfigurer {
    private static final String ENROLL_PATH = "^/api/students/\\d+/enrollments/\\d+$";
    private static final String CHECKED = WriteRateLimitConfiguration.class.getName() + ".checked";

    private final boolean enabled;
    private final int studentPerMinute;
    private final int ipPerMinute;
    private final Cache<String, AtomicInteger> counters;
    private final ObjectMapper json;
    private final MeterRegistry metrics;

    public WriteRateLimitConfiguration(
            @Value("${enrollment.rate-limit.enabled:true}") boolean enabled,
            @Value("${enrollment.rate-limit.student-per-minute:30}") int studentPerMinute,
            @Value("${enrollment.rate-limit.ip-per-minute:300}") int ipPerMinute,
            ObjectMapper json, MeterRegistry metrics) {
        if (studentPerMinute < 1 || studentPerMinute > 10000) throw new IllegalArgumentException("Invalid student rate limit");
        if (ipPerMinute < 1 || ipPerMinute > 100000) throw new IllegalArgumentException("Invalid ip rate limit");
        this.enabled = enabled;
        this.studentPerMinute = studentPerMinute;
        this.ipPerMinute = ipPerMinute;
        this.json = json;
        this.metrics = metrics;
        this.counters = Caffeine.newBuilder()
                .maximumSize(200_000)
                .expireAfterWrite(Duration.ofMinutes(1))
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
                if (student != null && exceeds("student:" + student, studentPerMinute)) {
                    metrics.counter("enrollment.rate.limited", "scope", "student").increment();
                    reject(response, "STUDENT_RATE_LIMITED", "选课提交过于频繁，请稍后再试",
                            "scope", "student", "limitPerMinute", studentPerMinute);
                    return false;
                }
                String ip = clientIp(request);
                if (exceeds("ip:" + ip, ipPerMinute)) {
                    metrics.counter("enrollment.rate.limited", "scope", "ip").increment();
                    reject(response, "IP_RATE_LIMITED", "该来源提交过于频繁，请稍后再试",
                            "scope", "ip", "limitPerMinute", ipPerMinute);
                    return false;
                }
                return true;
            }
        }).addPathPatterns("/api/students/**");
    }

    private boolean exceeds(String key, int limit) {
        return counters.get(key, ignored -> new AtomicInteger()).incrementAndGet() > limit;
    }

    private void reject(HttpServletResponse response, String code, String message, Object... detail)
            throws java.io.IOException {
        response.setStatus(429);
        response.setHeader("Retry-After", "60");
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
