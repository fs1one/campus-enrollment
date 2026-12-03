package dev.campus.enrollment.common.configuration;

import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import com.github.benmanes.caffeine.cache.Caffeine;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.campus.enrollment.common.web.ErrorResponse;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.cache.caffeine.CaffeineCacheManager;
import org.springframework.cache.support.NoOpCacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration(proxyBeanMethods=false)
@EnableCaching
public class ReadCapacityConfiguration implements WebMvcConfigurer {
    private static final String SLOT=ReadCapacityConfiguration.class.getName()+".slot";
    private static final String STATUS_SLOT=ReadCapacityConfiguration.class.getName()+".statusSlot";
    private final Semaphore permits;
    private final Semaphore statusPermits;
    private final ObjectMapper json;
    private final MeterRegistry metrics;

    public ReadCapacityConfiguration(@Value("${enrollment.read.max-concurrent:10}") int limit,
            @Value("${enrollment.read.status-max-concurrent:8}") int statusLimit,ObjectMapper json,MeterRegistry metrics) {
        if(limit<1 || limit>1024)throw new IllegalArgumentException("Invalid query concurrency");
        if(statusLimit<1 || statusLimit>1024)throw new IllegalArgumentException("Invalid status query concurrency");
        this.permits=new Semaphore(limit);this.statusPermits=new Semaphore(statusLimit);this.json=json;this.metrics=metrics;
        metrics.gauge("enrollment.read.inflight",permits,s->limit-s.availablePermits());
        metrics.gauge("enrollment.read.status.inflight",statusPermits,s->statusLimit-s.availablePermits());
    }

    @Bean CacheManager cacheManager(@Value("${enrollment.read.cache-enabled:false}") boolean enabled,
            @Value("${enrollment.read.cache-ttl-ms:500}") long ttlMs,
            @Value("${enrollment.read.cache-jitter-ratio:0.2}") double jitterRatio) {
        if(!enabled)return new NoOpCacheManager();
        if(ttlMs<1 || ttlMs>3600_000)throw new IllegalArgumentException("Invalid cache TTL");
        if(jitterRatio<0 || jitterRatio>0.9)throw new IllegalArgumentException("Invalid cache jitter ratio");
        var manager=new CaffeineCacheManager("catalog","rounds");
        manager.setCaffeine(Caffeine.newBuilder()
                .maximumSize(1000)
                .recordStats()
                // 统一 TTL 会让同一波写入的 key 在同一毫秒集体失效，请求一起打到 MySQL（缓存雪崩）。
                // 给每个条目加 ±jitter 的随机抖动，把过期时刻摊开。
                .expireAfter(new com.github.benmanes.caffeine.cache.Expiry<Object,Object>() {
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

    @Override public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new HandlerInterceptor() {
            @Override public boolean preHandle(HttpServletRequest request,HttpServletResponse response,Object handler) throws Exception {
                if(!"GET".equals(request.getMethod()))return true;
                boolean statusRead=isStatusRead(request);
                Semaphore selected=statusRead?statusPermits:permits;
                if(!selected.tryAcquire()) {
                    metrics.counter(statusRead?"enrollment.read.status.rejected":"enrollment.read.rejected").increment();
                    response.setStatus(503);response.setHeader("Retry-After","3");response.setHeader("Cache-Control","no-store");
                    response.setContentType("application/json;charset=UTF-8");
                    json.writeValue(response.getOutputStream(),new ErrorResponse("QUERY_BUSY","查询暂忙，已受理的请求仍会继续处理，请稍后查询"));
                    return false;
                }
                request.setAttribute(statusRead?STATUS_SLOT:SLOT,Boolean.TRUE);return true;
            }
            @Override public void afterCompletion(HttpServletRequest request,HttpServletResponse response,Object handler,Exception error) {
                if(Boolean.TRUE.equals(request.getAttribute(SLOT))){request.removeAttribute(SLOT);permits.release();}
                if(Boolean.TRUE.equals(request.getAttribute(STATUS_SLOT))){request.removeAttribute(STATUS_SLOT);statusPermits.release();}
            }
        }).addPathPatterns("/api/**").excludePathPatterns("/api/auth/**","/api/admin/runtime");
    }

    private static boolean isStatusRead(HttpServletRequest request) {
        return request.getRequestURI().matches(".*/api/students/\\d+/requests/status");
    }
}
