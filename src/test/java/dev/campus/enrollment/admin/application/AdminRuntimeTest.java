package dev.campus.enrollment.admin.application;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class AdminRuntimeTest {
    @Test
    void absentConnectionInstrumentationIsReportedAsUnavailable() {
        var registry=new SimpleMeterRegistry();
        try {
            var db=mock(JdbcTemplate.class);
            var result=new AdminQueries(db,registry).instanceRuntime();
            assertThat(result).containsEntry("connectionPoolMetricsAvailable",false).containsEntry("connectionPools",List.of());
            assertThat(result).containsEntry("tomcatMetricsAvailable",false).containsEntry("tomcatConnectors",List.of());
            assertThat(result).containsEntry("redisCommandLatencyAvailable",false).containsEntry("redisCommandLatencies",List.of());
            verifyNoInteractions(db);
        } finally {registry.close();}
    }

    @Test
    @SuppressWarnings("unchecked")
    void redisCommandLatencySummaryHidesAddressesAndAvoidsMergingPercentilesAcrossTargets() {
        var registry=new SimpleMeterRegistry();
        try {
            var db=mock(JdbcTemplate.class);
            Timer.builder("lettuce.command.firstresponse").tags("command","HGETALL","local","local:any","remote","redis.internal:6379")
                    .publishPercentiles(0.50,0.95,0.99).register(registry).record(10,TimeUnit.MILLISECONDS);
            Timer.builder("lettuce.command.firstresponse").tags("command","HGETALL","local","local:any","remote","redis-backup.internal:6379")
                    .publishPercentiles(0.50,0.95,0.99).register(registry).record(30,TimeUnit.MILLISECONDS);
            Timer.builder("lettuce.command.completion").tags("command","HGETALL","local","local:any","remote","redis.internal:6379")
                    .publishPercentiles(0.50,0.95,0.99).register(registry).record(12,TimeUnit.MILLISECONDS);

            var result=new AdminQueries(db,registry).instanceRuntime();
            var commands=(List<Map<String,Object>>)result.get("redisCommandLatencies");
            assertThat(result).containsEntry("redisCommandLatencyAvailable",true);
            assertThat(commands).hasSize(2);
            var first=commands.stream().filter(row->row.get("phase").equals("first-response")).findFirst().orElseThrow();
            assertThat(first).containsEntry("command","HGETALL").containsEntry("count",2L)
                    .containsEntry("totalMs",40.0).containsEntry("series",2).containsEntry("windowP99Ms",null);
            assertThat(commands.stream().filter(row->row.get("phase").equals("completion")).findFirst().orElseThrow())
                    .containsEntry("series",1).containsEntry("count",1L);
            assertThat(result.toString()).doesNotContain("redis.internal").doesNotContain("redis-backup.internal");
            verifyNoInteractions(db);
        } finally {registry.close();}
    }

    @Test
    @SuppressWarnings("unchecked")
    void connectorAndRuntimeLoadMetricsAreKeptInstanceLocal() {
        var registry=new SimpleMeterRegistry();
        try {
            var db=mock(JdbcTemplate.class);
            var tags=List.of(Tag.of("name","http-nio-test"));
            registry.gauge("tomcat.threads.config.max",tags,160);
            registry.gauge("tomcat.threads.busy",tags,120);
            registry.gauge("tomcat.threads.current",tags,150);
            registry.gauge("tomcat.connections.current",tags,700);
            registry.gauge("tomcat.connections.config.max",tags,8192);
            registry.gauge("tomcat.connections.keepalive.current",tags,650);
            registry.gauge("process.cpu.usage",0.7);
            registry.gauge("system.cpu.usage",0.8);
            registry.gauge("jvm.threads.live",85);
            registry.gauge("jvm.memory.used",List.of(Tag.of("area","heap"),Tag.of("id","heap-a")),1000);
            registry.gauge("jvm.memory.used",List.of(Tag.of("area","heap"),Tag.of("id","heap-b")),2000);
            registry.gauge("jvm.memory.max",List.of(Tag.of("area","heap"),Tag.of("id","heap-a")),4000);
            registry.gauge("jvm.memory.max",List.of(Tag.of("area","heap"),Tag.of("id","heap-b")),6000);

            var result=new AdminQueries(db,registry).instanceRuntime();
            var connectors=(List<Map<String,Object>>)result.get("tomcatConnectors");
            assertThat(result).containsEntry("tomcatMetricsAvailable",true);
            assertThat(connectors).singleElement().satisfies(connector->assertThat(connector)
                    .containsEntry("name","http-nio-test").containsEntry("busyThreads",120.0)
                    .containsEntry("maxThreads",160.0).containsEntry("currentConnections",700.0)
                    .containsEntry("maxConnections",8192.0).containsEntry("keepAliveConnections",650.0));
            var load=(Map<String,Object>)result.get("runtimeLoad");
            assertThat(load).containsEntry("processCpuUsage",0.7).containsEntry("systemCpuUsage",0.8)
                    .containsEntry("jvmLiveThreads",85.0).containsEntry("jvmHeapUsedBytes",3000.0)
                    .containsEntry("jvmHeapMaxBytes",10000.0);
            verifyNoInteractions(db);
        } finally {registry.close();}
    }

    @Test
    @SuppressWarnings("unchecked")
    void runtimeReportsOnlyTemplatedStudentRoutesAndTheirRollingPercentiles() {
        var registry=new SimpleMeterRegistry();
        try {
            var db=mock(JdbcTemplate.class);
            var route=Timer.builder("http.server.requests")
                    .tags(List.of(Tag.of("uri","/api/students/{studentId}/requests/status"),
                            Tag.of("method","GET"),Tag.of("status","200")))
                    .publishPercentiles(0.50,0.95,0.99)
                    .register(registry);
            route.record(40,TimeUnit.MILLISECONDS);
            route.record(60,TimeUnit.MILLISECONDS);
            Timer.builder("http.server.requests")
                    .tags(List.of(Tag.of("uri","/api/students/123/requests/status"),
                            Tag.of("method","GET"),Tag.of("status","200")))
                    .publishPercentiles(0.50,0.95,0.99)
                    .register(registry)
                    .record(10,TimeUnit.MILLISECONDS);

            var result=new AdminQueries(db,registry).instanceRuntime();
            var requests=(List<Map<String,Object>>)result.get("studentHttpRequests");
            assertThat(requests).hasSize(1);
            assertThat(requests.get(0)).containsEntry("uri","/api/students/{studentId}/requests/status")
                    .containsEntry("method","GET").containsEntry("status","200").containsEntry("count",2L)
                    .containsEntry("percentileSource","rolling-meter-percentile; not a per-wave percentile");
            assertThat((Double)requests.get(0).get("windowP99Ms")).isPositive();
            verifyNoInteractions(db);
        } finally {registry.close();}
    }

    @Test
    @SuppressWarnings("unchecked")
    void poolsKeepTheirOwnMeasurementsAndMissingFieldsAreNotReportedAsZero() {
        var registry=new SimpleMeterRegistry();
        try {
            var db=mock(JdbcTemplate.class);
            registry.gauge("hikaricp.connections.max",List.of(io.micrometer.core.instrument.Tag.of("pool","second")),7);
            registry.gauge("hikaricp.connections.max",List.of(io.micrometer.core.instrument.Tag.of("pool","first")),2);
            registry.gauge("hikaricp.connections.active",List.of(io.micrometer.core.instrument.Tag.of("pool","first")),1);
            registry.gauge("hikaricp.connections.idle",List.of(io.micrometer.core.instrument.Tag.of("pool","first")),Double.NaN);
            registry.timer("hikaricp.connections.acquire","pool","first").record(150,TimeUnit.MILLISECONDS);
            registry.timer("hikaricp.connections.acquire","pool","second").record(20,TimeUnit.MILLISECONDS);
            registry.counter("hikaricp.connections.timeout","pool","second").increment(3);
            var result=new AdminQueries(db,registry).instanceRuntime();
            assertThat(result).containsEntry("connectionPoolMetricsAvailable",true);
            var pools=(List<Map<String,Object>>)result.get("connectionPools");
            assertThat(pools).hasSize(2);
            assertThat(pools.get(0)).containsEntry("pool","first").containsEntry("max",2.0).containsEntry("active",1.0)
                    .containsEntry("idle",null).containsEntry("usage",null).containsEntry("timeouts",null);
            assertThat((Map<String,Object>)pools.get(0).get("acquire")).containsEntry("count",1L).containsEntry("totalMs",150.0);
            assertThat(pools.get(1)).containsEntry("pool","second").containsEntry("max",7.0).containsEntry("timeouts",3.0);
            assertThat((Map<String,Object>)pools.get(1).get("acquire")).containsEntry("count",1L).containsEntry("totalMs",20.0);
            verifyNoInteractions(db);
        } finally {registry.close();}
    }
}
