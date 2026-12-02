package dev.campus.enrollment;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CountDownLatch;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import dev.campus.enrollment.catalog.application.CatalogService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/** Run only with pool_runtime_lab.mjs: real Redis authentication and isolated MySQL. */
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
        "enrollment.queue.worker-enabled=false", "enrollment.session.store=redis",
        "spring.datasource.hikari.maximum-pool-size=2", "spring.datasource.hikari.minimum-idle=2",
        "spring.datasource.hikari.connection-timeout=3000", "spring.datasource.hikari.pool-name=diagnostic-test-pool",
        "enrollment.read.max-concurrent=1"})
@DirtiesContext(classMode=DirtiesContext.ClassMode.AFTER_CLASS)
@Timeout(30)
@EnabledIfEnvironmentVariable(named="ENROLLMENT_POOL_DB_URL",matches=".+")
class PoolRuntimeTest {
    @Autowired HikariDataSource pool;
    @Autowired TestRestTemplate transport;
    @Autowired ObjectMapper json;
    @MockitoSpyBean JdbcTemplate db;
    @MockitoSpyBean CatalogService catalog;
    @Autowired org.springframework.security.crypto.password.PasswordEncoder passwords;
    TestBrowser admin,student;
    String hash;

    @DynamicPropertySource
    static void isolatedServices(DynamicPropertyRegistry props) {
        String url=required("ENROLLMENT_POOL_DB_URL");
        if(!url.matches("jdbc:mysql://127\\.0\\.0\\.1:[0-9]+/enrollment_pool_test"))
            throw new IllegalArgumentException("Use the dedicated local schema enrollment_pool_test");
        props.add("spring.datasource.url",()->url);
        props.add("spring.datasource.username",()->required("ENROLLMENT_POOL_DB_USER"));
        props.add("spring.datasource.password",()->required("ENROLLMENT_POOL_DB_PASSWORD"));
        props.add("spring.data.redis.host",()->"127.0.0.1");
        props.add("spring.data.redis.port",()->Integer.parseInt(required("ENROLLMENT_POOL_REDIS_PORT")));
        props.add("spring.data.redis.password",()->"");
    }

    static String required(String name) {
        String value=System.getenv(name);if(value==null||value.isBlank())throw new IllegalArgumentException("Missing "+name);return value;
    }

    @BeforeEach
    void accounts() {
        reset(catalog); clearInvocations(db);
        db.update("DELETE FROM user_accounts");db.update("DELETE FROM students");
        db.update("INSERT INTO students(id,name) VALUES(1,'Pool diagnostic synthetic student')");
        if(hash==null)hash=passwords.encode("PoolFixture123!");
        db.update("INSERT INTO user_accounts(username,password_hash,display_name,role,student_id) VALUES"
                +"('pool-admin',?,'Pool admin','ADMIN',NULL),('pool-student',?,'Pool student','STUDENT',1)",hash,hash);
        admin=new TestBrowser(transport);admin.login("pool-admin","PoolFixture123!");
        student=new TestBrowser(transport);student.login("pool-student","PoolFixture123!");
    }

    @Test
    void runtimeRemainsObservableWhileAllDatabaseConnectionsAreBorrowed() throws Exception {
        var executor=Executors.newSingleThreadExecutor();
        try(var first=pool.getConnection();var second=pool.getConnection()) {
            clearInvocations(db);
            var waiting=executor.submit(()->{
                try(var connection=pool.getConnection()){return "unexpected-success";}
                catch(SQLException expected){return expected.getClass().getSimpleName();}
            });
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
            while(pool.getHikariPoolMXBean().getThreadsAwaitingConnection()!=1&&System.nanoTime()<deadline)Thread.sleep(10);
            assertThat(pool.getHikariPoolMXBean().getThreadsAwaitingConnection()).isEqualTo(1);
            var response=admin.getForEntity("/api/admin/runtime",JsonNode.class);
            emit("saturated-runtime",Map.of("status",response.getStatusCode().value(),"body",response.getBody()));
            // Capture the old endpoint too: this SQL-dependent diagnostic fails under the same held pool.
            if(response.getStatusCode()!=HttpStatus.OK) {
                var old=admin.getForEntity("/api/admin/metrics",JsonNode.class);
                emit("legacy-saturated",Map.of("status",old.getStatusCode().value(),"body",old.getBody()));
            }
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
            verifyNoInteractions(db);
            JsonNode stats=onlyPool(response.getBody());
            assertThat(stats.path("max").asInt()).isEqualTo(2);
            // Hikari's pool gauges refresh on their own interval; await a fresh pending sample.
            for(int attempt=0;stats.path("pending").asInt()==0&&attempt<15&&!waiting.isDone();attempt++) {
                Thread.sleep(100);stats=onlyPool(admin.getForObject("/api/admin/runtime",JsonNode.class));
            }
            assertThat(stats.path("active").asInt()).isEqualTo(2);
            assertThat(stats.path("idle").asInt()).isZero();
            assertThat(stats.path("pending").asInt()).isEqualTo(1);
            emit("saturated-pool",stats);
            assertThat(waiting.get(5,TimeUnit.SECONDS)).isEqualTo("SQLTransientConnectionException");
            var old=admin.getForEntity("/api/admin/metrics",JsonNode.class);
            emit("legacy-saturated",Map.of("status",old.getStatusCode().value(),"body",old.getBody()));
            assertThat(old.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            assertThat(old.getBody().path("code").asText()).isEqualTo("DATABASE_BUSY");
            var after=onlyPool(admin.getForObject("/api/admin/runtime",JsonNode.class));
            assertThat(after.path("timeouts").asDouble()).isGreaterThanOrEqualTo(2);
            emit("timeouts",after);
        } finally {executor.shutdownNow();assertThat(executor.awaitTermination(5,TimeUnit.SECONDS)).isTrue();}
        assertThat(admin.getForEntity("/api/admin/metrics",JsonNode.class).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void runtimeDoesNotCompeteWithAnOccupiedPageReadPermitAndRemainsAdminOnly() throws Exception {
        assertThat(student.getForEntity("/api/admin/runtime",JsonNode.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(new TestBrowser(transport).getForEntity("/api/admin/runtime",JsonNode.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
        doAnswer(call->{entered.countDown();if(!release.await(8,TimeUnit.SECONDS))throw new AssertionError("Page barrier not released");return List.of();})
                .when(catalog).timetable(1);
        var executor=Executors.newSingleThreadExecutor();
        try {
            var page=executor.submit(()->student.getForEntity("/api/students/1/timetable",JsonNode.class));
            assertThat(entered.await(5,TimeUnit.SECONDS)).isTrue();
            var runtime=admin.getForEntity("/api/admin/runtime",JsonNode.class);
            assertThat(runtime.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(runtime.getBody().path("enrollment.read.inflight").asInt()).isEqualTo(1);
            var blocked=admin.getForEntity("/api/admin/metrics",JsonNode.class);
            assertThat(blocked.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            assertThat(blocked.getBody().path("code").asText()).isEqualTo("QUERY_BUSY");
            release.countDown();assertThat(page.get(5,TimeUnit.SECONDS).getStatusCode()).isEqualTo(HttpStatus.OK);
            emit("access-and-read-permit",Map.of("anonymous",401,"student",403,"runtime",200,"businessQuery",503));
        } finally {release.countDown();executor.shutdownNow();assertThat(executor.awaitTermination(5,TimeUnit.SECONDS)).isTrue();}
    }

    @Test
    void successfulConnectionWaitAndUsageAreRecordedSeparatelyFromTimeouts() throws Exception {
        var before=onlyPool(admin.getForObject("/api/admin/runtime",JsonNode.class));
        var held=new ArrayList<Connection>();var executor=Executors.newSingleThreadExecutor();
        try {
            held.add(pool.getConnection());held.add(pool.getConnection());
            var waiter=executor.submit(()->{try(var connection=pool.getConnection()){return connection.isValid(1);}});
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
            while(pool.getHikariPoolMXBean().getThreadsAwaitingConnection()!=1&&System.nanoTime()<deadline)Thread.sleep(10);
            assertThat(pool.getHikariPoolMXBean().getThreadsAwaitingConnection()).isEqualTo(1);
            Thread.sleep(150);held.remove(0).close();assertThat(waiter.get(3,TimeUnit.SECONDS)).isTrue();
        } finally {for(var connection:held)connection.close();executor.shutdownNow();assertThat(executor.awaitTermination(5,TimeUnit.SECONDS)).isTrue();}
        var after=onlyPool(admin.getForObject("/api/admin/runtime",JsonNode.class));
        assertThat(after.path("acquire").path("count").asLong()-before.path("acquire").path("count").asLong()).isEqualTo(3);
        assertThat(after.path("acquire").path("totalMs").asDouble()-before.path("acquire").path("totalMs").asDouble()).isGreaterThanOrEqualTo(100);
        assertThat(after.path("usage").path("count").asLong()-before.path("usage").path("count").asLong()).isEqualTo(3);
        assertThat(after.path("timeouts")).isEqualTo(before.path("timeouts"));
        emit("successful-wait",Map.of("before",before,"after",after));
    }

    JsonNode onlyPool(JsonNode body) {
        assertThat(body.path("connectionPoolMetricsAvailable").asBoolean()).isTrue();
        assertThat(body.path("connectionPools")).hasSize(1);
        JsonNode stats=body.path("connectionPools").get(0);
        assertThat(stats.path("pool").asText()).isEqualTo("diagnostic-test-pool");return stats;
    }

    void emit(String name,Object value) throws Exception {
        String directory=System.getenv("ENROLLMENT_POOL_EVIDENCE_DIR");
        if(directory!=null)Files.writeString(Path.of(directory,name+".json"),json.writerWithDefaultPrettyPrinter().writeValueAsString(value));
    }
}
