package dev.campus.enrollment;

import java.sql.Connection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import javax.sql.DataSource;

import com.fasterxml.jackson.databind.JsonNode;
import dev.campus.enrollment.policy.infrastructure.PolicyRepository;
import dev.campus.enrollment.queue.application.SelectionQueueService;
import dev.campus.enrollment.queue.model.QueueHead;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.containers.MySQLContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.reset;

/** Run through scripts/eligibility_snapshot_lab.mjs, never against the demo schema. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "enrollment.queue.worker-enabled=false",
        "spring.datasource.hikari.transaction-isolation=TRANSACTION_READ_COMMITTED",
        "spring.datasource.hikari.maximum-pool-size=4",
        "spring.datasource.hikari.minimum-idle=1"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Timeout(35)
class EligibilitySnapshotTest {
    @Autowired TestRestTemplate transport;
    @Autowired JdbcTemplate db;
    @Autowired DataSource connections;
    @Autowired SelectionQueueService queue;
    @Autowired org.springframework.security.crypto.password.PasswordEncoder passwords;
    @MockitoSpyBean PolicyRepository policies;
    private TestBrowser reader, writer, admin;
    private String passwordHash;
    private String previewSections;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry props) {
        String url = System.getenv("ENROLLMENT_SNAPSHOT_DB_URL");
        if (url == null) {
            var mysql = new MySQLContainer<>("mysql:8.4").withDatabaseName("enrollment_snapshot_test");
            mysql.start();
            props.add("spring.datasource.url", mysql::getJdbcUrl);
            props.add("spring.datasource.username", mysql::getUsername);
            props.add("spring.datasource.password", mysql::getPassword);
            return;
        }
        if (!url.matches("jdbc:mysql://127\\.0\\.0\\.1:[0-9]+/enrollment_snapshot_test")) {
            throw new IllegalArgumentException("Use the dedicated local schema enrollment_snapshot_test");
        }
        props.add("spring.datasource.url", () -> url);
        props.add("spring.datasource.username", () -> requiredEnv("ENROLLMENT_SNAPSHOT_DB_USER"));
        props.add("spring.datasource.password", () -> requiredEnv("ENROLLMENT_SNAPSHOT_DB_PASSWORD"));
    }

    private static String requiredEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing isolated test configuration: " + name);
        return value;
    }

    @BeforeEach
    void fixtures() {
        previewSections = "202";
        reset(policies);
        for (String table : List.of("SPRING_SESSION", "user_accounts", "admin_audit", "selection_rounds",
                "selection_requests", "selection_sequences", "enrollments", "section_allowed_majors",
                "section_allowed_admission_years", "term_credit_limits", "section_meetings", "sections", "courses", "students")) {
            db.update("DELETE FROM " + table);
        }
        db.update("INSERT INTO students(id,name,major_code,admission_year) VALUES(1,'Snapshot student','CS',2026)");
        db.update("INSERT INTO courses(id,code,title,credits) VALUES(10,'SNAP10','First course',2),(20,'SNAP20','Second course',2)");
        db.update("INSERT INTO sections(id,course_id,label,capacity) VALUES(101,10,'A',10),(202,20,'A',10)");
        db.update("INSERT INTO term_credit_limits(term_code,max_credits) VALUES('2026-FALL',2)");
        db.update("INSERT INTO section_allowed_majors(section_id,major_code) VALUES(202,'CS')");
        db.update("INSERT INTO selection_rounds(name,term_code,starts_at,ends_at,drop_until,enabled) "
                + "VALUES('Snapshot round','2026-FALL',CURRENT_TIMESTAMP-INTERVAL 1 DAY,CURRENT_TIMESTAMP+INTERVAL 1 DAY,CURRENT_TIMESTAMP+INTERVAL 2 DAY,TRUE)");
        if (passwordHash == null) passwordHash = passwords.encode("SnapshotFixture123!");
        db.update("INSERT INTO user_accounts(username,password_hash,display_name,role,student_id) VALUES('snapshot-student',?,'Snapshot student','STUDENT',1)", passwordHash);
        db.update("INSERT INTO user_accounts(username,password_hash,display_name,role) VALUES('snapshot-admin',?,'Snapshot admin','ADMIN')", passwordHash);
        reader = new TestBrowser(transport); reader.login("snapshot-student", "SnapshotFixture123!");
        writer = new TestBrowser(transport); writer.login("snapshot-student", "SnapshotFixture123!");
        admin = new TestBrowser(transport); admin.login("snapshot-admin", "SnapshotFixture123!");
    }

    @Test
    void enrollmentCommittedDuringPreviewDoesNotMixOldCreditsWithNewEligibility() throws Exception {
        assertEnrollmentInterleaving();
    }

    @Test
    void batchCreditAggregationUsesTheSameSnapshotAsTheOverviewSummary() throws Exception {
        previewSections = "101,202";
        assertEnrollmentInterleaving();
    }

    private void assertEnrollmentInterleaving() throws Exception {
        JsonNode snapshot = pauseAfterCredits(() -> complete(HttpMethod.PUT, 101, "concurrent-enroll"));
        JsonNode current = overview(reader);
        observation("enroll", snapshot, current);
        assertCredits(snapshot, "0", true, null);
        assertCredits(current, "2", false, "CREDIT_LIMIT_EXCEEDED");
        assertThat(complete(HttpMethod.PUT, 202, "stale-preview-must-not-bypass-limit").path("resultCode").asText())
                .isEqualTo("CREDIT_LIMIT_EXCEEDED");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM enrollments WHERE student_id=1", Long.class)).isEqualTo(1);
        assertConnectionDefaults();
    }

    @Test
    void dropCommittedDuringPreviewDoesNotMixOldCreditsWithReleasedBudget() throws Exception {
        assertThat(complete(HttpMethod.PUT, 101, "enroll-before-drop").path("resultCode").asText()).isEqualTo("ENROLLED");
        JsonNode snapshot = pauseAfterCredits(() -> complete(HttpMethod.DELETE, 101, "concurrent-drop"));
        JsonNode current = overview(reader);
        observation("drop", snapshot, current);
        assertCredits(snapshot, "2", false, "CREDIT_LIMIT_EXCEEDED");
        assertCredits(current, "0", true, null);
        assertThat(complete(HttpMethod.PUT, 202, "released-budget").path("resultCode").asText()).isEqualTo("ENROLLED");
        assertConnectionDefaults();
    }

    @Test
    void profileChangedDuringPreviewUsesOneProfileAndFailureReturnsTheConnection() throws Exception {
        var captured = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(invocation -> {
            Object profile = invocation.callRealMethod();
            captured.countDown();
            if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("Profile snapshot was not released");
            return profile;
        }).when(policies).profile(1);
        JsonNode snapshot = interleave(captured, release, () -> {
            var response = admin.exchange("/api/admin/students/1/academic-profile", HttpMethod.PUT,
                    new HttpEntity<>(Map.of("majorCode", "EE", "admissionYear", 2026)), JsonNode.class);
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            return response.getBody();
        });
        JsonNode current = overview(reader);
        observation("profile", snapshot, current);
        assertThat(snapshot.path("profile").path("majorCode").asText()).isEqualTo("CS");
        assertCredits(snapshot, "0", true, null);
        assertThat(current.path("profile").path("majorCode").asText()).isEqualTo("EE");
        assertCredits(current, "0", false, "MAJOR_NOT_ALLOWED");
        assertThat(admin.getForEntity("/api/students/999/eligibility", JsonNode.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(reader.getForEntity("/api/students/2/eligibility", JsonNode.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertConnectionDefaults();
    }

    private JsonNode pauseAfterCredits(Supplier<JsonNode> mutation) throws Exception {
        var captured = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(invocation -> {
            Object credits = invocation.callRealMethod();
            captured.countDown();
            if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("Credit snapshot was not released");
            return credits;
        }).when(policies).selectedCredits(1);
        return interleave(captured, release, mutation);
    }

    private JsonNode interleave(CountDownLatch captured, CountDownLatch release, Supplier<JsonNode> mutation) throws Exception {
        var executor = Executors.newSingleThreadExecutor();
        var preview = executor.submit(() -> overview(reader));
        try {
            assertThat(captured.await(10, TimeUnit.SECONDS)).as("Preview reached its read barrier").isTrue();
            mutation.get(); // Must commit while the preview is still paused, without waiting for a reader lock.
            release.countDown();
            return preview.get(10, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
            reset(policies);
        }
    }

    private JsonNode complete(HttpMethod method, int sectionId, String key) {
        var headers = new HttpHeaders(); headers.set("Idempotency-Key", key);
        var receipt = writer.exchange("/api/students/1/enrollments/" + sectionId, method, new HttpEntity<>(headers), JsonNode.class);
        assertThat(receipt.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        JsonNode ticket = receipt.getBody();
        assertThat(queue.process(new QueueHead(sectionId, ticket.path("ticketNo").asLong()))).isTrue();
        JsonNode terminal = writer.getForObject(receipt.getHeaders().getLocation().toString(), JsonNode.class);
        assertThat(terminal.path("state").asText()).isNotEqualTo("PENDING");
        return terminal;
    }

    private JsonNode overview(TestBrowser browser) {
        var response = browser.getForEntity("/api/students/1/eligibility?sectionIds=" + previewSections, JsonNode.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return response.getBody();
    }

    private static void assertCredits(JsonNode overview, String selected, boolean eligible, String reason) {
        assertThat(overview.path("terms").get(0).path("selectedCredits").decimalValue()).isEqualByComparingTo(selected);
        JsonNode decision = java.util.stream.StreamSupport.stream(overview.path("sections").spliterator(), false)
                .filter(item -> item.path("sectionId").asLong() == 202).findFirst().orElseThrow();
        assertThat(decision.path("eligible").asBoolean()).isEqualTo(eligible);
        if (reason == null) assertThat(decision.path("reason").isNull()).isTrue();
        else assertThat(decision.path("reason").asText()).isEqualTo(reason);
    }

    private void assertConnectionDefaults() throws Exception {
        var borrowed = new java.util.ArrayList<Connection>();
        try {
            // Check every physical connection, including the one used by the HTTP reader.
            for (int index = 0; index < 4; index++) borrowed.add(connections.getConnection());
            for (var connection : borrowed) {
                assertThat(connection.getTransactionIsolation()).isEqualTo(Connection.TRANSACTION_READ_COMMITTED);
                assertThat(connection.getAutoCommit()).isTrue();
                assertThat(connection.isReadOnly()).isFalse();
            }
        } finally {
            for (var connection : borrowed) connection.close();
        }
    }

    private static void observation(String operation, JsonNode snapshot, JsonNode current) {
        System.out.println("ELIGIBILITY_SNAPSHOT_OBSERVATION " + new com.fasterxml.jackson.databind.ObjectMapper()
                .valueToTree(Map.of("operation", operation, "pausedResponse", snapshot, "freshResponse", current)));
    }
}
