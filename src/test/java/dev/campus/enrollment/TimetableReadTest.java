package dev.campus.enrollment;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.campus.enrollment.catalog.application.CatalogService;
import dev.campus.enrollment.queue.application.SelectionQueueService;
import dev.campus.enrollment.queue.model.QueueHead;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.*;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.containers.MySQLContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mockingDetails;

/** Dedicated local database only; inspect complete SELECT results and session reads, not just TREE loops. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "enrollment.queue.worker-enabled=false")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Timeout(45)
class TimetableReadTest {
    @MockitoSpyBean JdbcTemplate db;
    @Autowired CatalogService catalog;
    @Autowired SelectionQueueService queue;
    @Autowired TestRestTemplate transport;
    @Autowired ObjectMapper json;
    @Autowired org.springframework.security.crypto.password.PasswordEncoder passwords;
    private TestBrowser reader, secondSession, other, admin;
    private String hash;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry props) {
        String url = System.getenv("ENROLLMENT_TIMETABLE_DB_URL");
        if (url == null) {
            var mysql = new MySQLContainer<>("mysql:8.4").withDatabaseName("enrollment_timetable_test");
            mysql.start();
            props.add("spring.datasource.url", mysql::getJdbcUrl);
            props.add("spring.datasource.username", mysql::getUsername);
            props.add("spring.datasource.password", mysql::getPassword);
        } else {
            if (!url.matches("jdbc:mysql://127\\.0\\.0\\.1:[0-9]+/enrollment_timetable_test"))
                throw new IllegalArgumentException("Use the dedicated local schema enrollment_timetable_test");
            props.add("spring.datasource.url", () -> url);
            props.add("spring.datasource.username", () -> System.getenv("ENROLLMENT_TIMETABLE_DB_USER"));
            props.add("spring.datasource.password", () -> System.getenv("ENROLLMENT_TIMETABLE_DB_PASSWORD"));
        }
    }

    @BeforeEach
    void fixtures() {
        for (String table : List.of("SPRING_SESSION", "user_accounts", "admin_audit", "selection_rounds",
                "selection_requests", "selection_sequences", "enrollments", "section_allowed_majors",
                "section_allowed_admission_years", "term_credit_limits", "section_meetings", "sections", "courses", "students"))
            db.update("DELETE FROM " + table);
        db.update("INSERT INTO students(id,name,major_code,admission_year) VALUES " + IntStream.rangeClosed(1, 1001)
                .mapToObj(i -> "(" + i + ",'Timetable synthetic " + i + "','CS',2026)").collect(java.util.stream.Collectors.joining(",")));
        db.update("INSERT INTO courses(id,code,title,credits) VALUES(1,'TT1','First course',2),(2,'TT2','Second course',0.5),"
                + "(3,'TT3','Third course',2),(4,'TT4','Fourth course',2),(5,'TT5','Legacy unscheduled course',2)");
        db.update("INSERT INTO sections(id,course_id,label,capacity,term_code,teacher,location) VALUES "
                + "(101,1,'A',1000,'2026-FALL','Teacher 1','Room 1'),(102,2,'A',1000,'2026-FALL','Teacher 2','Room 2'),"
                + "(103,3,'A',1000,'2027-SPRING','Teacher 3','Room 3'),(104,4,'A',1000,'2027-SPRING','Teacher 4','Room 4'),"
                + "(105,5,'Legacy',1000,'2026-FALL','Teacher 5','Room 5')");
        db.update("INSERT INTO section_meetings(section_id,day_of_week,start_period,end_period) VALUES "
                + "(101,3,4,6),(101,1,1,3),(102,2,1,3),(103,3,1,3),(104,4,1,3)");
        // Four distinct courses, legal class sizes and non-overlapping times. 1001 has an empty timetable.
        db.update("INSERT INTO enrollments(student_id,section_id) SELECT st.id,s.id FROM students st CROSS JOIN sections s "
                + "WHERE st.id<=1000 AND s.id IN (101,102,103,104)");
        db.update("INSERT INTO term_credit_limits(term_code,max_credits) VALUES('2026-FALL',24),('2027-SPRING',24)");
        db.update("INSERT INTO selection_rounds(name,term_code,starts_at,ends_at,drop_until,enabled) "
                + "VALUES('Timetable test','2026-FALL',CURRENT_TIMESTAMP-INTERVAL 1 DAY,CURRENT_TIMESTAMP+INTERVAL 1 DAY,CURRENT_TIMESTAMP+INTERVAL 2 DAY,TRUE)");
        if (hash == null) hash = passwords.encode("TimetableFixture123!");
        db.update("INSERT INTO user_accounts(username,password_hash,display_name,role,student_id) VALUES"
                + "('timetable-one',?,'One','STUDENT',1),('timetable-two',?,'Two','STUDENT',2),('timetable-empty',?,'Empty','STUDENT',1001)", hash, hash, hash);
        db.update("INSERT INTO user_accounts(username,password_hash,display_name,role) VALUES('timetable-admin',?,'Admin','ADMIN')", hash);
        reader = login("timetable-one"); secondSession = login("timetable-one"); other = login("timetable-two"); admin = login("timetable-admin");
    }

    @Test
    void personalReadAvoidsScanningClassmatesAndKeepsTheOldResponseContract() throws Exception {
        clearInvocations(db);
        JsonNode oldRows = json.readTree(json.writeValueAsBytes(catalog.schedule(1)));
        var legacy = measuredSelection();
        emit("legacy", legacy);
        assertThat(((Number)((Map<?,?>)legacy.get("sessionReads")).get("Handler_read_next")).longValue()).isGreaterThanOrEqualTo(4000);
        clearInvocations(db);
        var response = reader.getForEntity("/api/students/1/timetable", JsonNode.class);
        emit("endpoint", Map.of("status", response.getStatusCode().value()));
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        // Exactly one row query and one batched meeting query; no per-course round trips.
        var captured = mockingDetails(db).getInvocations().stream().filter(call -> call.getMethod().getName().equals("query")
                && call.getRawArguments().length == 3 && call.getRawArguments()[1] instanceof org.springframework.jdbc.core.RowMapper
                && call.getRawArguments()[0] instanceof String sql && (sql.contains("JOIN enrollments mine") || sql.contains("FROM section_meetings"))).toList();
        assertThat(captured).hasSize(2);
        var slim = measuredSelection();
        emit("timetable", slim);
        var reads = (Map<?,?>)slim.get("sessionReads");
        assertThat(((Number)reads.get("resultRows")).intValue()).isEqualTo(4);
        assertThat(((Number)reads.get("Handler_read_next")).longValue()).isLessThanOrEqualTo(8);
        for (JsonNode row : oldRows) ((ObjectNode)row).remove(List.of("capacity", "remainingSeats"));
        assertThat(response.getBody()).isEqualTo(oldRows);
        assertThat(oldRows.get(0).path("meetings").get(0).path("dayOfWeek").asInt()).isEqualTo(1);
        assertThat(oldRows.get(0).path("meetings").get(1).path("dayOfWeek").asInt()).isEqualTo(3);
    }

    @Test
    void ownershipAdminEmptyTimetableAndLegacySeatsKeepTheirContracts() throws Exception {
        assertThat(reader.getForEntity("/api/students/2/timetable", JsonNode.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(new TestBrowser(transport).getForEntity("/api/students/1/timetable", JsonNode.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(admin.getForEntity("/api/students/1/timetable", JsonNode.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(login("timetable-empty").getForObject("/api/students/1001/timetable", JsonNode.class)).isEmpty();
        JsonNode legacy = reader.getForObject("/api/students/1/schedule", JsonNode.class);
        assertThat(legacy.size()).isEqualTo(4);
        assertThat(legacy.get(0).path("capacity").asInt()).isEqualTo(1000);
        assertThat(legacy.get(0).path("remainingSeats").asInt()).isZero();
        assertThat(reader.getForEntity("/api/students/2/schedule", JsonNode.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        emit("contracts", Map.of("owner", true, "admin", true, "anonymous401", true, "otherStudent403", true, "emptyArray", true, "legacySeats", true));
    }

    @Test
    void committedEnrollDropAndReplayAreImmediatelyVisibleAcrossSessions() throws Exception {
        JsonNode enrolled = complete(reader, 1, HttpMethod.PUT, 105, "timetable-enroll");
        assertThat(enrolled.path("resultCode").asText()).isEqualTo("ENROLLED");
        JsonNode current = secondSession.getForObject("/api/students/1/timetable", JsonNode.class);
        assertThat(current.size()).isEqualTo(5);
        JsonNode added = java.util.stream.StreamSupport.stream(current.spliterator(), false).filter(row -> row.path("sectionId").asInt()==105).findFirst().orElseThrow();
        assertThat(added.path("meetings")).isEmpty(); // Legacy data without slots remains readable.
        var replayHeaders = new HttpHeaders(); replayHeaders.set("Idempotency-Key", "timetable-enroll");
        var replay = secondSession.exchange("/api/students/1/enrollments/105", HttpMethod.PUT, new HttpEntity<>(replayHeaders), JsonNode.class);
        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(replay.getBody().path("id")).isEqualTo(enrolled.path("id"));
        assertThat(db.queryForObject("SELECT COUNT(*) FROM enrollments WHERE student_id=1 AND section_id=105", Long.class)).isEqualTo(1);
        assertThat(complete(secondSession, 1, HttpMethod.DELETE, 105, "timetable-drop").path("resultCode").asText()).isEqualTo("DROPPED");
        assertThat(reader.getForObject("/api/students/1/timetable", JsonNode.class).size()).isEqualTo(4);
        assertThat(complete(other, 2, HttpMethod.DELETE, 101, "classmate-drop").path("resultCode").asText()).isEqualTo("DROPPED");
        assertThat(reader.getForObject("/api/students/1/schedule", JsonNode.class).get(0).path("remainingSeats").asInt()).isEqualTo(1);
        assertThat(reader.getForObject("/api/students/1/timetable", JsonNode.class).size()).isEqualTo(4);
        emit("writes", Map.of("enrollVisibleToOtherSession", true, "dropVisibleToOtherSession", true,
                "replaySameReceipt", true, "legacySeatsAfterClassmateDrop", 1, "legacyEmptyMeetings", true));
    }

    private TestBrowser login(String username) {
        var browser = new TestBrowser(transport); browser.login(username, "TimetableFixture123!"); return browser;
    }

    private JsonNode complete(TestBrowser browser, int student, HttpMethod method, int section, String key) {
        var headers = new HttpHeaders(); headers.set("Idempotency-Key", key);
        var receipt = browser.exchange("/api/students/" + student + "/enrollments/" + section, method, new HttpEntity<>(headers), JsonNode.class);
        assertThat(receipt.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(queue.process(new QueueHead(section, receipt.getBody().path("ticketNo").asLong()))).isTrue();
        return browser.getForObject(receipt.getHeaders().getLocation().toString(), JsonNode.class);
    }

    private Map<String,Object> measuredSelection() {
        var call = mockingDetails(db).getInvocations().stream().filter(invocation -> invocation.getMethod().getName().equals("query")
                && invocation.getRawArguments().length == 3 && invocation.getRawArguments()[1] instanceof org.springframework.jdbc.core.RowMapper
                && invocation.getRawArguments()[0] instanceof String sql && sql.contains("JOIN enrollments mine")).findFirst().orElseThrow();
        String sql = (String)call.getRawArguments()[0]; Object[] parameters = (Object[])call.getRawArguments()[2];
        var reads = db.execute((ConnectionCallback<Map<String,Long>>)connection -> {
            var before = sessionReads(connection); long count=0;
            try (var statement = connection.prepareStatement(sql)) {
                for(int i=0;i<parameters.length;i++) statement.setObject(i+1,parameters[i]);
                try(var rows=statement.executeQuery()) {
                    while(rows.next()) {for(int i=1;i<=rows.getMetaData().getColumnCount();i++) rows.getObject(i); count++;}
                }
            }
            var delta=sessionReads(connection); delta.replaceAll((key,value)->value-before.get(key)); delta.put("resultRows",count); return delta;
        });
        return Map.of("sql", sql, "parameters", parameters, "sessionReads", reads,
                "tree", db.queryForList("EXPLAIN ANALYZE " + sql, String.class, parameters),
                "jsonPlan", db.queryForList("EXPLAIN FORMAT=JSON " + sql, String.class, parameters));
    }

    private static Map<String,Long> sessionReads(Connection connection) throws SQLException {
        var values=new HashMap<String,Long>();
        try(var statement=connection.createStatement();var rows=statement.executeQuery(
                "SHOW SESSION STATUS WHERE Variable_name IN ('Handler_read_key','Handler_read_next','Handler_read_rnd_next')")) {
            while(rows.next()) values.put(rows.getString(1),rows.getLong(2));
        }
        return values;
    }

    private void emit(String name, Object value) throws Exception {
        String directory=System.getenv("ENROLLMENT_TIMETABLE_EVIDENCE_DIR");
        if(directory!=null) Files.writeString(Path.of(directory,name+".json"),json.writerWithDefaultPrettyPrinter().writeValueAsString(value));
    }
}
