package dev.campus.enrollment.common.configuration;

import io.lettuce.core.metrics.MicrometerCommandLatencyRecorder;
import io.lettuce.core.metrics.MicrometerOptions;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.data.redis.ClientResourcesBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

@Configuration(proxyBeanMethods=false)
@ConditionalOnProperty(name="enrollment.redis.command-latency.enabled",havingValue="true")
public class RedisCommandLatencyConfiguration {
    @Bean
    ClientResourcesBuilderCustomizer redisCommandLatencyRecorderCustomizer(MeterRegistry registry) {
        var options=MicrometerOptions.builder().enable().histogram(true).localDistinction(false)
                .minLatency(Duration.ofNanos(1)).maxLatency(Duration.ofSeconds(30))
                .targetPercentiles(new double[]{0.50,0.95,0.99}).build();
        return builder->builder.commandLatencyRecorder(new MicrometerCommandLatencyRecorder(registry,options));
    }
}
