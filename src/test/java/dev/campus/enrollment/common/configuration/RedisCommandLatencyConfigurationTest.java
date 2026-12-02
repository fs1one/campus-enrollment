package dev.campus.enrollment.common.configuration;

import io.lettuce.core.metrics.CommandLatencyRecorder;
import io.lettuce.core.resource.ClientResources;
import io.lettuce.core.protocol.CommandType;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.data.redis.ClientResourcesBuilderCustomizer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class RedisCommandLatencyConfigurationTest {
    @Test
    void recorderIsNotRegisteredUnlessExplicitlyEnabled() {
        new ApplicationContextRunner().withUserConfiguration(RedisCommandLatencyConfiguration.class)
                .run(context->assertThat(context).doesNotHaveBean(ClientResourcesBuilderCustomizer.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void enabledRecorderPublishesFirstResponseAndCompletionTimers() throws Exception {
        var registry=new SimpleMeterRegistry();
        var resourcesToClose=new ClientResources[1];
        try {
            new ApplicationContextRunner().withUserConfiguration(RedisCommandLatencyConfiguration.class)
                    .withBean(MeterRegistry.class,()->registry)
                    .withPropertyValues("enrollment.redis.command-latency.enabled=true")
                    .run(context->{
                        var builder=ClientResources.builder();
                        context.getBean(ClientResourcesBuilderCustomizer.class).customize(builder);
                        var resources=builder.build();resourcesToClose[0]=resources;
                        CommandLatencyRecorder recorder=resources.commandLatencyRecorder();
                        assertThat(recorder.isEnabled()).isTrue();
                        recorder.recordCommandLatency(null,InetSocketAddress.createUnresolved("redis.internal",6379),
                                CommandType.HGETALL,500_000,1_000_000);

                        Timer first=registry.find("lettuce.command.firstresponse").tag("command","HGETALL").timer();
                        Timer complete=registry.find("lettuce.command.completion").tag("command","HGETALL").timer();
                        assertThat(first).isNotNull();assertThat(complete).isNotNull();
                        assertThat(first.count()).isEqualTo(1);assertThat(first.totalTime(TimeUnit.MICROSECONDS)).isEqualTo(500);
                        assertThat(complete.count()).isEqualTo(1);assertThat(complete.totalTime(TimeUnit.MILLISECONDS)).isEqualTo(1);
                        assertThat(first.takeSnapshot().percentileValues()).extracting(value->value.percentile())
                                .containsExactly(0.50,0.95,0.99);
                        var summary=(List<Map<String,Object>>)new dev.campus.enrollment.admin.application.AdminQueries(
                                org.mockito.Mockito.mock(org.springframework.jdbc.core.JdbcTemplate.class),registry)
                                .instanceRuntime().get("redisCommandLatencies");
                        assertThat(summary).filteredOn(row->row.get("phase").equals("first-response"))
                                .singleElement().satisfies(row->assertThat((Double)row.get("windowP99Ms")).isPositive());
                    });
        } finally {
            if(resourcesToClose[0]!=null)resourcesToClose[0].shutdown(0,1,TimeUnit.SECONDS).get(5,TimeUnit.SECONDS);
            registry.close();
        }
    }
}
