package dev.campus.enrollment;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;
import java.util.stream.IntStream;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import javax.sql.DataSource;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.MySQLContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import dev.campus.enrollment.queue.application.BatchAdmissionService;
import dev.campus.enrollment.queue.dto.AdmissionCommand;
import dev.campus.enrollment.queue.model.SelectionOperation;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"enrollment.queue.max-pending-per-section=12","enrollment.queue.full-section-batch-enabled=true"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Timeout(35)
class EnrollmentHttpTest {
    private static final int STUDENT_COUNT = 12;

    @Autowired TestRestTemplate transport;
    TestBrowser http;
    @Autowired org.springframework.security.crypto.password.PasswordEncoder passwords;
    private String testPasswordHash;
    @Autowired JdbcTemplate db;
    @Autowired DataSource dataSource;
    @Autowired BatchAdmissionService batchAdmission;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactions;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry props) {
        String url = System.getenv("ENROLLMENT_TEST_DB_URL");
        if (url != null) {
            if (!url.matches("jdbc:mysql://(?:localhost|127\\.0\\.0\\.1):[0-9]+/enrollment_test")) {
                throw new IllegalArgumentException("Use a dedicated local MySQL schema named enrollment_test");
            }
            props.add("spring.datasource.url", () -> url);
            props.add("spring.datasource.username", () -> requiredEnv("ENROLLMENT_TEST_DB_USER"));
            props.add("spring.datasource.password", () -> requiredEnv("ENROLLMENT_TEST_DB_PASSWORD"));
        } else {
            var mysql = new MySQLContainer<>("mysql:8.4").withDatabaseName("enrollment_test");
            mysql.start();
            props.add("spring.datasource.url", mysql::getJdbcUrl);
            props.add("spring.datasource.username", mysql::getUsername);
            props.add("spring.datasource.password", mysql::getPassword);
        }
        props.add("spring.datasource.hikari.maximum-pool-size", () -> 16);
    }

    private static String requiredEnv(String key) {
        String value = System.getenv(key);
        if (value == null) {
            throw new IllegalArgumentException("Set " + key + " for the local test database");
        }
        return value;
    }

    @BeforeEach
    void fixtures() {
        db.update("DELETE FROM SPRING_SESSION");
        db.update("DELETE FROM user_accounts");
        db.update("DELETE FROM admin_audit");
        db.update("DELETE FROM selection_rounds");
        db.update("DELETE FROM selection_requests");
        db.update("DELETE FROM selection_sequences");
        db.update("DELETE FROM enrollments");
        db.update("DELETE FROM section_allowed_majors");
        db.update("DELETE FROM section_allowed_admission_years");
        db.update("DELETE FROM term_credit_limits");
        db.update("DELETE FROM section_meetings");
        db.update("DELETE FROM sections");
        db.update("DELETE FROM courses");
        db.update("DELETE FROM students");
        db.update("INSERT INTO courses (id, code, title) VALUES (10, 'CS201', 'Databases'), (20, 'CS202', 'Operating Systems')");
        db.update("INSERT INTO sections (id, course_id, label, capacity) VALUES "
                + "(101, 10, 'A', 1), (102, 10, 'B', 2), (201, 20, 'A', 2), (202, 20, 'B', 2)");
        db.update("INSERT INTO section_meetings (section_id, day_of_week, start_period, end_period) VALUES "
                + "(101, 1, 1, 3), (102, 1, 3, 5), (201, 1, 2, 4), (202, 1, 3, 5)");
        for (int id = 1; id <= STUDENT_COUNT; id++) {
            db.update("INSERT INTO students (id, name) VALUES (?, ?)", id, "Student " + id);
        }
        if(testPasswordHash==null) testPasswordHash=passwords.encode("TestPassword123!");
        db.update("INSERT INTO user_accounts(username,password_hash,display_name,role) VALUES('admin',?,'Admin','ADMIN')",testPasswordHash);
        for(int id=1;id<=STUDENT_COUNT;id++) db.update("INSERT INTO user_accounts(username,password_hash,display_name,role,student_id) VALUES(?,?,?,'STUDENT',?)",
                "student"+id,testPasswordHash,"Student "+id,id);
        db.update("INSERT INTO selection_rounds(name,term_code,starts_at,ends_at,drop_until,enabled) "
                + "VALUES('Test round','2026-FALL',CURRENT_TIMESTAMP-INTERVAL 1 DAY,CURRENT_TIMESTAMP+INTERVAL 1 DAY,CURRENT_TIMESTAMP+INTERVAL 2 DAY,TRUE)");
        http=new TestBrowser(transport);
        http.login("admin","TestPassword123!");
    }

    @Test
    void loginCsrfOwnershipAndAdminPermissionsAreEnforced() {
        var anonymous=new TestBrowser(transport);
        assertThat(anonymous.getForEntity("/api/auth/me",JsonNode.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(anonymous.exchange("/api/auth/login",HttpMethod.POST,HttpEntity.EMPTY,JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        var student=new TestBrowser(transport); student.login("student1","TestPassword123!");
        assertThat(student.getForObject("/api/auth/me",JsonNode.class).path("studentId").asInt()).isEqualTo(1);
        assertThat(student.getForEntity("/api/students/2/enrollments",JsonNode.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(student.getForEntity("/api/students/2/requests",JsonNode.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(student.getForEntity("/api/admin/metrics",JsonNode.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        var headers=new HttpHeaders(); headers.set("Idempotency-Key","forbidden");
        assertThat(student.exchange("/api/students/2/enrollments/101",HttpMethod.PUT,new HttpEntity<>(headers),JsonNode.class)
                .getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM selection_requests",Long.class)).isZero();
    }

    @Test
    void persistentSessionSurvivesSecurityContextReloadAndLogoutRevokesIt() {
        var student=new TestBrowser(transport); student.login("student1","TestPassword123!");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM SPRING_SESSION_ATTRIBUTES WHERE ATTRIBUTE_NAME='SPRING_SECURITY_CONTEXT'",Long.class))
                .isGreaterThanOrEqualTo(2);
        assertThat(student.getForObject("/api/auth/me",JsonNode.class).path("username").asText()).isEqualTo("student1");
        assertThat(student.exchange("/api/auth/logout",HttpMethod.POST,HttpEntity.EMPTY,JsonNode.class).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(student.getForEntity("/api/auth/me",JsonNode.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void closedRoundsRefuseNewRequestsButReplayAndAlreadyAcceptedRequestsStillFinish() throws Exception {
        ResponseEntity<JsonNode> accepted;
        try(var blocker=dataSource.getConnection()) {
            blocker.setAutoCommit(false);
            try(var lock=blocker.prepareStatement("SELECT id FROM students WHERE id=1 FOR UPDATE");var rows=lock.executeQuery()) {
                assertThat(rows.next()).isTrue();
                accepted=submit(HttpMethod.PUT,1,101,"before-close");
                assertThat(accepted.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
                db.update("UPDATE selection_rounds SET enabled=FALSE");
                assertThat(submit(HttpMethod.PUT,2,101,"after-close").getBody().path("code").asText()).isEqualTo("ROUND_CLOSED");
                assertThat(submit(HttpMethod.PUT,1,101,"before-close").getBody().path("ticketNo"))
                        .isEqualTo(accepted.getBody().path("ticketNo"));
            } finally { blocker.rollback(); }
        }
        assertResult(awaitTerminal(accepted),"SUCCEEDED","ENROLLED");
        assertThat(submit(HttpMethod.PUT,1,101,"before-close").getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void dropOnlyWindowAndTermBoundariesAreApplied() throws Exception {
        assertResult(enrollAndWait(1,101),"SUCCEEDED","ENROLLED");
        db.update("UPDATE selection_rounds SET ends_at=CURRENT_TIMESTAMP-INTERVAL 1 HOUR");
        assertThat(submit(HttpMethod.PUT,2,101,"drop-only").getBody().path("code").asText()).isEqualTo("ROUND_CLOSED");
        assertResult(awaitTerminal(submit(HttpMethod.DELETE,1,101,"allowed-drop")),"SUCCEEDED","DROPPED");
        db.update("UPDATE selection_rounds SET drop_until=CURRENT_TIMESTAMP-INTERVAL 1 MINUTE");
        assertThat(submit(HttpMethod.DELETE,1,101,"closed-drop").getBody().path("code").asText()).isEqualTo("ROUND_CLOSED");
    }

    @Test
    void sameCourseAndMeetingInDifferentTermsDoNotConflict() throws Exception {
        db.update("INSERT INTO sections(id,course_id,label,capacity,term_code) VALUES(301,10,'Next term',10,'2027-SPRING')");
        db.update("INSERT INTO section_meetings(section_id,day_of_week,start_period,end_period) VALUES(301,1,1,3)");
        db.update("INSERT INTO selection_rounds(name,term_code,starts_at,ends_at,drop_until,enabled) "
                + "VALUES('Next term','2027-SPRING',CURRENT_TIMESTAMP-INTERVAL 1 DAY,CURRENT_TIMESTAMP+INTERVAL 1 DAY,CURRENT_TIMESTAMP+INTERVAL 2 DAY,TRUE)");
        assertResult(enrollAndWait(1,101),"SUCCEEDED","ENROLLED");
        assertResult(enrollAndWait(1,301),"SUCCEEDED","ENROLLED");
    }

    @Test
    void requestHistoryRecoversAfterLoginAndUsesStablePagination() throws Exception {
        for(int i=0;i<3;i++) assertResult(awaitTerminal(submit(HttpMethod.PUT,1,101,"history-"+i)),"SUCCEEDED","ENROLLED");
        var student=new TestBrowser(transport);student.login("student1","TestPassword123!");
        var first=student.getForObject("/api/students/1/requests?limit=2",JsonNode.class);
        assertThat(first.path("items")).hasSize(2);
        var next=student.getForObject("/api/students/1/requests?limit=2&before="+first.path("nextCursor").asLong(),JsonNode.class);
        assertThat(next.path("items")).hasSize(1);assertThat(next.path("nextCursor").isNull()).isTrue();
        assertThat(student.getForObject("/api/students/1/requests?pending=true",JsonNode.class).path("items")).isEmpty();
    }

    @Test
    void adminCreatesWorkingCourseSectionAndStudentAndAuditsWithoutPasswords() throws Exception {
        var course=post("/api/admin/courses",java.util.Map.of("code","NEW101","title","Networks","credits",3)).getBody().path("id").asLong();
        var section=post("/api/admin/sections",java.util.Map.of("courseId",course,"label","A","capacity",10,
                "termCode","2026-FALL","teacher","Teacher","location","Room 101","meetings",
                List.of(java.util.Map.of("dayOfWeek",2,"startPeriod",1,"endPeriod",3)))).getBody().path("id").asInt();
        var student=post("/api/admin/students",java.util.Map.of("username","newstudent","name","New student","password","NewPassword123!")).getBody().path("id").asInt();
        var browser=new TestBrowser(transport);browser.login("newstudent","NewPassword123!");
        var headers=new HttpHeaders();headers.set("Idempotency-Key","new-student");
        var receipt=browser.exchange("/api/students/"+student+"/enrollments/"+section,HttpMethod.PUT,new HttpEntity<>(headers),JsonNode.class);
        assertResult(awaitTerminal(receipt),"SUCCEEDED","ENROLLED");
        var audit=http.getForObject("/api/admin/audit",JsonNode.class);
        assertThat(audit).hasSize(3);assertThat(audit.toString()).doesNotContain("NewPassword123!");
        var edit=http.exchange("/api/admin/sections/"+section,HttpMethod.PUT,new HttpEntity<>(java.util.Map.of("courseId",course,"label","A","capacity",11,
                "termCode","2026-FALL","teacher","T","location","R","meetings",List.of(java.util.Map.of("dayOfWeek",3,"startPeriod",1,"endPeriod",3)))),JsonNode.class);
        assertThat(edit.getBody().path("code").asText()).isEqualTo("SECTION_FROZEN");
        assertThat(http.getForObject("/api/catalog?q=Networks",JsonNode.class).path("items")).hasSize(1);
    }

    @Test
    void roundCreatedForTheCurrentInstantIsActuallyOpenInDatabaseTime() throws Exception {
        var now=Instant.now().truncatedTo(ChronoUnit.MICROS);
        db.update("UPDATE sections SET term_code='TZ-OPEN' WHERE id=101");
        var created=post("/api/admin/rounds",java.util.Map.of("name","Current instant","termCode","TZ-OPEN",
                "startsAt",now.minusSeconds(300).toString(),"endsAt",now.plusSeconds(300).toString(),
                "dropUntil",now.plusSeconds(600).toString(),"enabled",true));
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.OK);
        long id=created.getBody().path("id").asLong();
        var round=java.util.stream.StreamSupport.stream(http.getForObject("/api/rounds",JsonNode.class).spliterator(),false)
                .filter(r->r.path("id").asLong()==id).findFirst().orElseThrow();
        assertThat(round.path("phase").asText()).isEqualTo("ENROLLMENT");
        assertThat(Instant.parse(round.path("startsAt").asText())).isEqualTo(now.minusSeconds(300));
        var receipt=submit(HttpMethod.PUT,1,101,"current-instant");
        assertThat(receipt.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertResult(awaitTerminal(receipt),"SUCCEEDED","ENROLLED");
    }

    @Test
    void dropOnlyRoundUsesTheSameInstantAsTheAdministrator() throws Exception {
        var now=Instant.now().truncatedTo(ChronoUnit.MICROS);
        db.update("UPDATE sections SET term_code='TZ-DROP' WHERE id=101");
        db.update("INSERT INTO enrollments(student_id,section_id) VALUES(1,101)");
        var created=post("/api/admin/rounds",java.util.Map.of("name","Drop only instant","termCode","TZ-DROP",
                "startsAt",now.minusSeconds(600).toString(),"endsAt",now.minusSeconds(300).toString(),
                "dropUntil",now.plusSeconds(600).toString(),"enabled",true));
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.OK);
        long id=created.getBody().path("id").asLong();
        var round=java.util.stream.StreamSupport.stream(http.getForObject("/api/rounds",JsonNode.class).spliterator(),false)
                .filter(r->r.path("id").asLong()==id).findFirst().orElseThrow();
        assertThat(round.path("phase").asText()).isEqualTo("DROP_ONLY");
        var denied=submit(HttpMethod.PUT,2,101,"after-enroll-cutoff");
        assertThat(denied.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(denied.getBody().path("code").asText()).isEqualTo("ROUND_CLOSED");
        var drop=submit(HttpMethod.DELETE,1,101,"before-drop-cutoff");
        assertThat(drop.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertResult(awaitTerminal(drop),"SUCCEEDED","DROPPED");
    }

    @Test
    void databaseGeneratedReceiptTimeMatchesTheRealAcceptanceInstant() throws Exception {
        var before=Instant.now().minusSeconds(2);
        var receipt=submit(HttpMethod.PUT,1,101,"receipt-instant");
        assertThat(receipt.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(Instant.parse(receipt.getBody().path("acceptedAt").asText()))
                .isBetween(before,Instant.now().plusSeconds(2));
        var terminal=awaitTerminal(receipt);
        assertThat(Instant.parse(terminal.path("acceptedAt").asText()))
                .isEqualTo(Instant.parse(receipt.getBody().path("acceptedAt").asText()));
        var completed=db.queryForObject("SELECT completed_at FROM selection_requests WHERE id=?",
                java.sql.Timestamp.class,terminal.path("id").asLong());
        assertThat(completed.toInstant()).isBetween(before,Instant.now().plusSeconds(2));
    }

    @Test
    void currentRoundRemainsVisibleAfterManyOtherRoundsAreCreated() {
        long current=db.queryForObject("SELECT id FROM selection_rounds WHERE enabled=TRUE",Long.class);
        addDisabledFutureRounds();
        var rounds=http.getForObject("/api/rounds",JsonNode.class);
        assertThat(rounds).hasSize(100);
        assertThat(java.util.stream.StreamSupport.stream(rounds.spliterator(),false)
                .map(r->r.path("id").asLong()).toList()).contains(current);
        assertThat(rounds.get(0).path("phase").asText()).isEqualTo("ENROLLMENT");
    }

    @Test
    void administratorCanToggleARoundOutsideTheDisplayLimit() {
        long current=db.queryForObject("SELECT id FROM selection_rounds WHERE enabled=TRUE",Long.class);
        addDisabledFutureRounds();
        assertThat(put("/api/admin/rounds/"+current+"/enabled",java.util.Map.of("enabled",false)).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(db.queryForObject("SELECT enabled FROM selection_rounds WHERE id=?",Boolean.class,current)).isFalse();
        assertThat(submit(HttpMethod.PUT,1,101,"disabled-old-round").getBody().path("code").asText()).isEqualTo("ROUND_CLOSED");
        assertThat(put("/api/admin/rounds/"+current+"/enabled",java.util.Map.of("enabled",true)).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(db.queryForObject("SELECT enabled FROM selection_rounds WHERE id=?",Boolean.class,current)).isTrue();
        assertThat(put("/api/admin/rounds/9223372036854775807/enabled",java.util.Map.of("enabled",false)).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    private void addDisabledFutureRounds() {
        for(int i=0;i<101;i++)db.update("INSERT INTO selection_rounds(name,term_code,starts_at,ends_at,drop_until,enabled) "
                +"VALUES(?,'FUTURE',CURRENT_TIMESTAMP+INTERVAL 1 DAY,CURRENT_TIMESTAMP+INTERVAL 2 DAY,CURRENT_TIMESTAMP+INTERVAL 3 DAY,FALSE)","Future "+i);
    }

    @Test
    void nullMeetingEntryIsRejectedBeforeAnyCatalogMutation() {
        var body=java.util.Map.of("courseId",10,"label","Null meeting","capacity",10,"termCode","2026-FALL",
                "teacher","Teacher","location","Room", "meetings",java.util.Collections.singletonList((Object)null));
        long sections=db.queryForObject("SELECT COUNT(*) FROM sections",Long.class);
        long meetings=db.queryForObject("SELECT COUNT(*) FROM section_meetings",Long.class);
        for(var response:List.of(post("/api/admin/sections",body),put("/api/admin/sections/101",body))) {
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(response.getBody().path("code").asText()).isEqualTo("INVALID_INPUT");
        }
        assertThat(db.queryForObject("SELECT COUNT(*) FROM sections",Long.class)).isEqualTo(sections);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM section_meetings",Long.class)).isEqualTo(meetings);
        assertThat(db.queryForObject("SELECT label FROM sections WHERE id=101",String.class)).isEqualTo("A");
    }

    @Test
    void overlappingRoundsAndInvalidSchedulesAreRejected() {
        var now=java.time.Instant.now();
        var result=post("/api/admin/rounds",java.util.Map.of("name","Overlap","termCode","2026-FALL","startsAt",now.toString(),
                "endsAt",now.plusSeconds(60).toString(),"dropUntil",now.plusSeconds(120).toString(),"enabled",true));
        assertThat(result.getBody().path("code").asText()).isEqualTo("ROUND_OVERLAP");
        assertThat(post("/api/admin/sections",java.util.Map.of("courseId",10,"label","Bad","capacity",10,"termCode","2026-FALL",
                "teacher","T","location","R","meetings",List.of(java.util.Map.of("dayOfWeek",1,"startPeriod",3,"endPeriod",2))))
                .getBody().path("code").asText()).isEqualTo("INVALID_MEETING");
        assertThat(http.getForEntity("/api/catalog?page=0",JsonNode.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void creditLimitCannotBeExceededByConcurrentRequestsToDifferentSections() throws Exception {
        assertThat(put("/api/admin/policies/terms/2026-FALL",java.util.Map.of("maxCredits",2)).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        var receipts = simultaneous(2, i -> submit(HttpMethod.PUT,1,i == 0 ? 101 : 202,"credit-race-"+i));
        assertThat(List.of(awaitTerminal(receipts.get(0)),awaitTerminal(receipts.get(1))))
                .extracting(r -> r.path("resultCode").asText()).containsExactlyInAnyOrder("ENROLLED","CREDIT_LIMIT_EXCEEDED");
        assertThat(db.queryForObject("SELECT SUM(c.credits) FROM enrollments e JOIN sections s ON s.id=e.section_id "
                + "JOIN courses c ON c.id=s.course_id WHERE e.student_id=1",java.math.BigDecimal.class))
                .isEqualByComparingTo("2.0");
        var summary = http.getForObject("/api/students/1/eligibility?sectionIds=101,202",JsonNode.class);
        assertThat(summary.path("terms").get(0).path("remainingCredits").decimalValue()).isEqualByComparingTo("0");
        assertResult(enrollAndWait(2,102),"SUCCEEDED","ENROLLED"); // each student has a separate budget
    }

    @Test
    void fractionalCreditBoundaryReplayDropAndDifferentTermsAreHandled() throws Exception {
        db.update("UPDATE courses SET credits=1.5 WHERE id=10");
        db.update("UPDATE courses SET credits=1.0 WHERE id=20");
        db.update("INSERT INTO courses(id,code,title,credits) VALUES(30,'MATH1','Calculus',0.5)");
        db.update("INSERT INTO sections(id,course_id,label,capacity,term_code) VALUES(301,30,'A',10,'2026-FALL'),(401,30,'B',10,'2027-SPRING')");
        put("/api/admin/policies/terms/2026-FALL",java.util.Map.of("maxCredits",2.5));
        put("/api/admin/policies/terms/2027-SPRING",java.util.Map.of("maxCredits",0.5));
        db.update("INSERT INTO selection_rounds(name,term_code,starts_at,ends_at,drop_until,enabled) "
                + "VALUES('Spring','2027-SPRING',CURRENT_TIMESTAMP-INTERVAL 1 DAY,CURRENT_TIMESTAMP+INTERVAL 1 DAY,CURRENT_TIMESTAMP+INTERVAL 2 DAY,TRUE)");
        assertResult(enrollAndWait(1,101),"SUCCEEDED","ENROLLED");
        assertResult(enrollAndWait(1,202),"SUCCEEDED","ENROLLED");
        assertResult(enrollAndWait(1,101),"SUCCEEDED","ENROLLED"); // already selected; no second credit charge
        assertResult(enrollAndWait(1,301),"REJECTED","CREDIT_LIMIT_EXCEEDED");
        var candidate = http.getForObject("/api/students/1/courses/30/sections",JsonNode.class);
        assertThat(candidate.get(0).path("reason").asText()).isEqualTo("CREDIT_LIMIT_EXCEEDED");
        assertResult(enrollAndWait(1,401),"SUCCEEDED","ENROLLED");
        assertResult(awaitTerminal(submit(HttpMethod.DELETE,1,101,"credit-release")),"SUCCEEDED","DROPPED");
        assertResult(enrollAndWait(1,301),"SUCCEEDED","ENROLLED");
        var terms = http.getForObject("/api/students/1/eligibility",JsonNode.class).path("terms");
        assertThat(terms).hasSize(2);
        assertThat(terms.get(0).path("selectedCredits").decimalValue()).isEqualByComparingTo("1.5");
        assertThat(terms.get(1).path("selectedCredits").decimalValue()).isEqualByComparingTo("0.5");
    }

    @Test
    void majorAdmissionYearAndMissingProfileAreCheckedInPreviewAndWorker() throws Exception {
        assertThat(put("/api/admin/students/1/academic-profile",java.util.Map.of("majorCode","CS","admissionYear",2026))
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        put("/api/admin/sections/101/eligibility",java.util.Map.of("allowedMajors",List.of("CS"),"allowedAdmissionYears",List.of(2025)));
        put("/api/admin/sections/102/eligibility",java.util.Map.of("allowedMajors",List.of("EE"),"allowedAdmissionYears",List.of(2026)));
        put("/api/admin/sections/201/eligibility",java.util.Map.of("allowedMajors",List.of("CS","CS"),"allowedAdmissionYears",List.of(2026,2026)));
        var rules = http.getForObject("/api/admin/sections/201/eligibility",JsonNode.class);
        assertThat(rules.path("allowedMajors")).hasSize(1);
        assertThat(rules.path("allowedAdmissionYears")).hasSize(1);
        var preview = http.getForObject("/api/students/1/eligibility?sectionIds=101,102,201",JsonNode.class);
        assertThat(preview.path("sections")).extracting(r -> r.path("reason").isNull() ? "OK" : r.path("reason").asText())
                .containsExactly("ADMISSION_YEAR_NOT_ALLOWED","MAJOR_NOT_ALLOWED","OK");
        assertResult(enrollAndWait(1,101),"REJECTED","ADMISSION_YEAR_NOT_ALLOWED");
        assertResult(enrollAndWait(1,102),"REJECTED","MAJOR_NOT_ALLOWED");
        assertResult(enrollAndWait(2,101),"REJECTED","ACADEMIC_PROFILE_INCOMPLETE");
        assertResult(enrollAndWait(1,201),"SUCCEEDED","ENROLLED");
        assertResult(enrollAndWait(3,202),"SUCCEEDED","ENROLLED"); // unrestricted sections still allow legacy profiles
    }

    @Test
    void rejectedMissingProfileCanBeCorrectedAndSelectedProfileIsFrozen() throws Exception {
        put("/api/admin/sections/101/eligibility",java.util.Map.of("allowedMajors",List.of("CS"),"allowedAdmissionYears",List.of(2026)));
        assertResult(enrollAndWait(1,101),"REJECTED","ACADEMIC_PROFILE_INCOMPLETE");
        assertThat(put("/api/admin/students/1/academic-profile",java.util.Map.of("majorCode","CS","admissionYear",2026))
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        assertResult(enrollAndWait(1,101),"SUCCEEDED","ENROLLED");
        var blocked = put("/api/admin/students/1/academic-profile",java.util.Map.of("majorCode","EE","admissionYear",2025));
        assertThat(blocked.getBody().path("code").asText()).isEqualTo("STUDENT_PROFILE_FROZEN");
        assertThat(http.getForObject("/api/students/1/eligibility",JsonNode.class).path("profile").path("majorCode").asText())
                .isEqualTo("CS");
        assertResult(awaitTerminal(submit(HttpMethod.DELETE,1,101,"release-profile")),"SUCCEEDED","DROPPED");
        assertThat(put("/api/admin/students/1/academic-profile",java.util.Map.of("majorCode","EE","admissionYear",2025))
                .getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void acceptedRequestFreezesTermAndSectionRulesBeforeWorkerFinishes() throws Exception {
        put("/api/admin/policies/terms/2026-FALL",java.util.Map.of("maxCredits",2));
        put("/api/admin/sections/101/eligibility",java.util.Map.of("allowedMajors",List.of(),"allowedAdmissionYears",List.of()));
        ResponseEntity<JsonNode> accepted;
        try (var blocker = dataSource.getConnection()) {
            blocker.setAutoCommit(false);
            try (var lock = blocker.prepareStatement("SELECT id FROM students WHERE id=1 FOR UPDATE"); var rows = lock.executeQuery()) {
                assertThat(rows.next()).isTrue();
                accepted = submit(HttpMethod.PUT,1,101,"frozen-policy-head");
                assertThat(put("/api/admin/policies/terms/2026-FALL",java.util.Map.of("maxCredits",3))
                        .getBody().path("code").asText()).isEqualTo("TERM_POLICY_FROZEN");
                assertThat(put("/api/admin/sections/101/eligibility",java.util.Map.of("allowedMajors",List.of("EE"),"allowedAdmissionYears",List.of()))
                        .getBody().path("code").asText()).isEqualTo("SECTION_POLICY_FROZEN");
                assertThat(http.getForObject("/api/admin/sections/101/eligibility",JsonNode.class).path("frozen").asBoolean()).isTrue();
                assertThat(http.getForObject("/api/admin/policies/terms",JsonNode.class).get(0).path("frozen").asBoolean()).isTrue();
                assertThat(submit(HttpMethod.PUT,1,101,"frozen-policy-head").getHeaders().getLocation()).isEqualTo(accepted.getHeaders().getLocation());
            } finally { blocker.rollback(); }
        }
        assertResult(awaitTerminal(accepted),"SUCCEEDED","ENROLLED");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM admin_audit",Long.class)).isEqualTo(2);
    }

    @Test
    void policyValidationAndStudentOwnershipAreEnforced() {
        var student = new TestBrowser(transport); student.login("student1","TestPassword123!");
        assertThat(student.getForEntity("/api/students/1/eligibility?sectionIds=101",JsonNode.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(student.getForEntity("/api/students/2/eligibility",JsonNode.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(student.getForEntity("/api/admin/policies/terms",JsonNode.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(student.exchange("/api/admin/policies/terms/2026-FALL",HttpMethod.PUT,new HttpEntity<>(java.util.Map.of("maxCredits",2)),JsonNode.class)
                .getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(put("/api/admin/policies/terms/2026-FALL",java.util.Map.of("maxCredits",2.55)).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(put("/api/admin/policies/terms/2026-FALL",java.util.Map.of("maxCredits",0)).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(put("/api/admin/sections/101/eligibility",java.util.Map.of("allowedMajors",List.of("bad code"),"allowedAdmissionYears",List.of()))
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(put("/api/admin/sections/101/eligibility",java.util.Map.of("allowedMajors",List.of(),"allowedAdmissionYears",List.of(1800)))
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(put("/api/admin/students/1/academic-profile",java.util.Map.of("majorCode","CS","admissionYear",1800))
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(http.getForEntity("/api/students/999/eligibility",JsonNode.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(put("/api/admin/sections/999/eligibility",java.util.Map.of("allowedMajors",List.of(),"allowedAdmissionYears",List.of()))
                .getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM admin_audit",Long.class)).isZero();
    }

    private ResponseEntity<JsonNode> put(String path,Object body) {
        return http.exchange(path,HttpMethod.PUT,new HttpEntity<>(body),JsonNode.class);
    }

    private ResponseEntity<JsonNode> post(String path,Object body) {
        return http.exchange(path,HttpMethod.POST,new HttpEntity<>(body),JsonNode.class);
    }

    @Test
    void studentScheduleAndAdminReportsKeepTheirHttpContracts() throws Exception {
        assertResult(enrollAndWait(1,101),"SUCCEEDED","ENROLLED");
        var student = new TestBrowser(transport);
        student.login("student1","TestPassword123!");
        var schedule = student.getForObject("/api/students/1/schedule",JsonNode.class);
        assertThat(schedule).hasSize(1);
        assertThat(schedule.get(0).path("sectionId").asLong()).isEqualTo(101);
        assertThat(schedule.get(0).path("meetings").get(0).path("dayOfWeek").asInt()).isEqualTo(1);
        assertThat(student.getForEntity("/api/students/2/schedule",JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(student.getForObject("/api/rounds",JsonNode.class).get(0).path("phase").asText())
                .isEqualTo("ENROLLMENT");
        var catalog = student.getForObject("/api/catalog?term=2026-FALL&q=Databases",JsonNode.class);
        assertThat(catalog.path("total").asInt()).isEqualTo(2);
        assertThat(catalog.path("items")).hasSize(2);
        for (String endpoint : List.of("courses","students","results","results.csv","audit","metrics")) {
            assertThat(student.getForEntity("/api/admin/"+endpoint,String.class).getStatusCode())
                    .isEqualTo(HttpStatus.FORBIDDEN);
        }
        var results = http.getForObject("/api/admin/results?term=2026-FALL",JsonNode.class);
        assertThat(results).hasSize(1);
        assertThat(results.get(0).path("studentId").asLong()).isEqualTo(1);
        assertThat(results.get(0).path("courseCode").asText()).isEqualTo("CS201");
        var metrics=http.getForObject("/api/admin/metrics",JsonNode.class);
        assertThat(metrics.path("enrolled").asLong()).isEqualTo(1);
        assertThat(metrics.path("pending").asLong()).isZero();
        assertThat(metrics.path("instanceRuntime").path("enrollment.admission.batch.size.count").asLong()).isPositive();
        assertThat(metrics.path("instanceRuntime").path("admissionCommitMeanMs").asDouble()).isPositive();
        var runtime=http.getForObject("/api/admin/runtime",JsonNode.class);
        boolean scheduleRouteObserved=false;
        for (JsonNode request : runtime.path("studentHttpRequests")) {
            if (request.path("uri").asText().equals("/api/students/{studentId}/schedule")
                    && request.path("method").asText().equals("GET")
                    && request.path("status").asText().equals("200")) {
                scheduleRouteObserved=true;
                break;
            }
        }
        assertThat(scheduleRouteObserved).isTrue();
        assertThat(runtime.toString()).doesNotContain("/api/students/1/schedule");
        db.update("UPDATE students SET name=? WHERE id=1","=SUM(1,2)");
        db.update("UPDATE courses SET title=? WHERE id=10","Databases, \"Advanced\"");
        var csv = http.getForEntity("/api/admin/results.csv?term=2026-FALL&page=1&size=1",String.class);
        assertThat(csv.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(csv.getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION))
                .isEqualTo("attachment; filename=enrollment-page-1.csv");
        assertThat(csv.getBody()).contains("\"'=SUM(1,2)\"", "\"Databases, \"\"Advanced\"\"\"");
        assertThat(http.getForEntity("/api/admin/results.csv?page=2&size=1",String.class).getBody())
                .doesNotContain("student1");
    }

    @Test
    void failedStudentCreationRollsBackStudentAndAuditTogether() {
        long before = db.queryForObject("SELECT COUNT(*) FROM students",Long.class);
        var duplicate = post("/api/admin/students",java.util.Map.of(
                "username","student1","name","Duplicate student","password","NewPassword123!"));
        assertThat(duplicate.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(duplicate.getBody().path("code").asText()).isEqualTo("DATA_CONFLICT");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM students",Long.class)).isEqualTo(before);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM admin_audit",Long.class)).isZero();
    }

    @Test
    void firstAcceptedTicketWinsTheLastSeatUnderConcurrentSubmission() throws Exception {
        var receipts = simultaneous(STUDENT_COUNT, i -> submit(HttpMethod.PUT, i + 1, 101, "last-seat-" + i));
        assertThat(receipts).allSatisfy(r -> assertThat(r.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED));
        var ordered = receipts.stream().sorted(Comparator.comparingLong(r -> r.getBody().path("ticketNo").asLong())).toList();
        assertThat(ordered).extracting(r -> r.getBody().path("ticketNo").asLong()).containsExactlyElementsOf(
                IntStream.rangeClosed(1, STUDENT_COUNT).mapToObj(i -> (long) i).toList());
        var winner = awaitTerminal(ordered.get(0));
        assertResult(winner, "SUCCEEDED", "ENROLLED");
        for (var other : ordered.subList(1, STUDENT_COUNT)) {
            assertResult(awaitTerminal(other), "REJECTED", "SECTION_FULL");
        }
        assertThat(db.queryForList("SELECT student_id FROM enrollments WHERE section_id = 101", Long.class))
                .containsExactly(winner.path("studentId").asLong());
    }

    @Test
    void blockedHeadDoesNotBlockAdmissionOrAnotherSectionAndCannotBeOvertaken() throws Exception {
        ResponseEntity<JsonNode> a;
        ResponseEntity<JsonNode> b;
        try (var blocker = dataSource.getConnection()) {
            blocker.setAutoCommit(false);
            try {
                try (var lock = blocker.prepareStatement("SELECT id FROM students WHERE id = 1 FOR UPDATE");
                        var rows = lock.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                }
                a = submit(HttpMethod.PUT, 1, 101, "blocked-head");
                b = submit(HttpMethod.PUT, 2, 101, "same-section");
                var c = submit(HttpMethod.PUT, 3, 201, "different-section");
                assertThat(a.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
                assertThat(b.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
                assertResult(awaitTerminal(c, 5), "SUCCEEDED", "ENROLLED");
                var head = status(a);
                assertResult(head, "PENDING", null);
                assertResult(status(b), "PENDING", null);
                assertThat(db.queryForObject("SELECT COUNT(*) FROM enrollments WHERE section_id = 101", Long.class))
                        .isZero();
            } finally {
                blocker.rollback();
            }
        }
        assertResult(awaitTerminal(a), "SUCCEEDED", "ENROLLED");
        assertResult(awaitTerminal(b), "REJECTED", "SECTION_FULL");
    }

    @Test
    void boundedLockRetriesEndInExplicitFailureBeforeNextTicketRuns() throws Exception {
        try (var blocker = dataSource.getConnection()) {
            blocker.setAutoCommit(false);
            try {
                try (var lock = blocker.prepareStatement("SELECT id FROM students WHERE id = 1 FOR UPDATE");
                        var rows = lock.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                }
                var a = submit(HttpMethod.PUT, 1, 101, "exhaust-lock-retries");
                var b = submit(HttpMethod.PUT, 2, 101, "continue-after-failure");
                var failed = awaitTerminal(a, 25);
                assertResult(failed, "FAILED", "TEMPORARY_LOCK_RETRY_EXHAUSTED");
                assertThat(failed.path("attempts").asInt()).isEqualTo(5);
                assertResult(awaitTerminal(b), "SUCCEEDED", "ENROLLED");
                assertThat(db.queryForList("SELECT student_id FROM enrollments WHERE section_id = 101", Long.class))
                        .containsExactly(2L);
            } finally {
                blocker.rollback();
            }
        }
    }

    @Test
    void retriesReuseTheTicketAndNewOperationsMayNotReuseItsKey() throws Exception {
        var receipts = simultaneous(6, i -> submit(HttpMethod.PUT, 1, 101, "one-client-action"));
        assertThat(receipts).allSatisfy(r -> assertThat(r.getHeaders().getLocation())
                .isEqualTo(receipts.get(0).getHeaders().getLocation()));
        assertResult(awaitTerminal(receipts.get(0)), "SUCCEEDED", "ENROLLED");
        var replay = submit(HttpMethod.PUT, 1, 101, "one-client-action");
        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertResult(replay.getBody(), "SUCCEEDED", "ENROLLED");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM selection_requests", Long.class)).isEqualTo(1L);
        var wrongOperation = submit(HttpMethod.DELETE, 1, 101, "one-client-action");
        assertThat(wrongOperation.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(wrongOperation.getBody().path("code").asText()).isEqualTo("REQUEST_KEY_REUSED");
    }

    @Test
    void queueCapacityReturnsRetryAdviceWithoutIssuingATicket() throws Exception {
        ResponseEntity<JsonNode> first;
        List<ResponseEntity<JsonNode>> accepted = new ArrayList<>();
        try (var blocker = dataSource.getConnection()) {
            blocker.setAutoCommit(false);
            try {
                try (var lock = blocker.prepareStatement("SELECT id FROM students WHERE id = 1 FOR UPDATE");
                        var rows = lock.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                }
                first = submit(HttpMethod.PUT, 1, 101, "queue-head");
                accepted.add(first);
                for (int i = 1; i < 12; i++) {
                    accepted.add(submit(HttpMethod.PUT, 2, 101, "queue-fill-" + i));
                }
                var excess = submit(HttpMethod.PUT, 3, 101, "queue-overflow");
                assertThat(excess.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                assertThat(excess.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("2");
                assertThat(excess.getBody().path("code").asText()).isEqualTo("SELECTION_QUEUE_FULL");
                var replay = submit(HttpMethod.PUT, 1, 101, "queue-head");
                assertThat(replay.getHeaders().getLocation()).isEqualTo(first.getHeaders().getLocation());
                assertThat(db.queryForObject("SELECT COUNT(*) FROM selection_requests", Long.class)).isEqualTo(12L);
            } finally {
                blocker.rollback();
            }
        }
        for (var receipt : accepted) {
            awaitTerminal(receipt);
        }
        var retried = submit(HttpMethod.PUT, 3, 101, "queue-overflow");
        assertThat(retried.getBody().path("ticketNo").asLong()).isEqualTo(13L);
        assertResult(awaitTerminal(retried), "REJECTED", "SECTION_FULL");
    }

    @Test
    void dropReleasesCapacityInOrderAndRepeatedDropIsSafe() throws Exception {
        assertResult(enrollAndWait(1, 101), "SUCCEEDED", "ENROLLED");
        var drop = submit(HttpMethod.DELETE, 1, 101, "student-1-drop");
        var replacement = submit(HttpMethod.PUT, 2, 101, "student-2-pick");
        assertThat(drop.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertResult(awaitTerminal(drop), "SUCCEEDED", "DROPPED");
        assertResult(awaitTerminal(replacement), "SUCCEEDED", "ENROLLED");
        assertResult(awaitTerminal(submit(HttpMethod.DELETE, 1, 101, "new-drop")), "SUCCEEDED", "DROPPED");
        assertThat(db.queryForList("SELECT student_id FROM enrollments WHERE section_id = 101", Long.class))
                .containsExactly(2L);
    }

    @Test
    void sameStudentCannotEnrollInTwoSectionsOfOneCourseConcurrently() throws Exception {
        var receipts = simultaneous(2, i -> submit(HttpMethod.PUT, 1, 101 + i, "same-course-" + i));
        assertThat(List.of(awaitTerminal(receipts.get(0)), awaitTerminal(receipts.get(1))))
                .extracting(r -> r.path("resultCode").asText()).containsExactlyInAnyOrder("ENROLLED", "ALREADY_ENROLLED_IN_COURSE");
    }

    @Test
    void sameStudentCannotEnrollInTwoOverlappingCoursesConcurrently() throws Exception {
        var receipts = simultaneous(2, i -> submit(HttpMethod.PUT, 1, i == 0 ? 101 : 201, "overlap-" + i));
        assertThat(List.of(awaitTerminal(receipts.get(0)), awaitTerminal(receipts.get(1))))
                .extracting(r -> r.path("resultCode").asText()).containsExactlyInAnyOrder("ENROLLED", "SCHEDULE_CONFLICT");
    }

    @Test
    void courseCandidatesExplainScheduleConflictFullAndAlreadyEnrolled() throws Exception {
        assertResult(enrollAndWait(1, 101), "SUCCEEDED", "ENROLLED");
        var candidates = http.getForObject("/api/students/1/courses/20/sections", JsonNode.class);
        assertThat(candidates).hasSize(2);
        assertThat(candidates.get(0).path("reason").asText()).isEqualTo("SCHEDULE_CONFLICT");
        assertThat(candidates.get(1).path("selectable").asBoolean()).isTrue();
        assertResult(enrollAndWait(1, 202), "SUCCEEDED", "ENROLLED"); // adjacent periods do not overlap
        assertThat(http.getForObject("/api/students/1/courses/10/sections", JsonNode.class)
                .get(0).path("reason").asText()).isEqualTo("ALREADY_ENROLLED_IN_COURSE");
        assertThat(http.getForObject("/api/students/3/courses/10/sections", JsonNode.class)
                .get(0).path("reason").asText()).isEqualTo("SECTION_FULL");
    }

    @Test
    void malformedKeyAndUnknownStudentSectionOrCourseAreNotAccepted() {
        assertThat(submit(HttpMethod.PUT, 1, 101, "bad key").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(submit(HttpMethod.PUT, 999, 101, "unknown-student").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(submit(HttpMethod.PUT, 1, 999, "unknown-section").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(http.getForEntity("/api/students/1/courses/999/sections", JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM selection_requests", Long.class)).isZero();
    }

    @AfterEach
    void queueCountersAndHeadAlwaysMatchDurableReceipts() throws Exception {
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(20);
        while(db.queryForObject("SELECT COUNT(*) FROM selection_requests WHERE state='PENDING'",Long.class)>0 && System.nanoTime()<deadline)
            Thread.sleep(20);
        assertThat(db.queryForList("""
                SELECT seq.* FROM selection_sequences seq WHERE
                seq.pending_count<>(SELECT COUNT(*) FROM selection_requests q WHERE q.section_id=seq.section_id AND q.state='PENDING')
                OR seq.head_ticket<>COALESCE((SELECT MIN(q.ticket_no) FROM selection_requests q WHERE q.section_id=seq.section_id AND q.state='PENDING'),seq.next_ticket)
                OR seq.next_ticket<>COALESCE((SELECT MAX(q.ticket_no)+1 FROM selection_requests q WHERE q.section_id=seq.section_id),1)
                """)).as("persisted queue counters, head and sequence agree in one consistent database snapshot").isEmpty();
    }

    @Test
    @Timeout(90)
    void seededMixedEnrollDropAndReplayWavesPreserveSchoolBusinessInvariants() throws Exception {
        var random=new java.util.Random(20261129);
        record Action(int student,int section,HttpMethod method,String key) {}
        var sections=new int[]{101,102,201,202};
        for(int wave=0;wave<12;wave++) {
            var actions=new ArrayList<Action>();
            for(int i=0;i<12;i++)actions.add(new Action(1+random.nextInt(STUDENT_COUNT),sections[random.nextInt(sections.length)],
                    random.nextBoolean()?HttpMethod.PUT:HttpMethod.DELETE,"mixed-"+wave+"-"+i));
            var receipts=simultaneous(actions.size(),i->{var a=actions.get(i);return submit(a.method(),a.student(),a.section(),a.key());});
            for(int i=0;i<receipts.size();i++) {
                assertThat(receipts.get(i).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
                assertThat(awaitTerminal(receipts.get(i)).path("state").asText()).isIn("SUCCEEDED","REJECTED");
                if(i%4==0){var a=actions.get(i);assertThat(submit(a.method(),a.student(),a.section(),a.key()).getBody().path("id").asLong())
                        .isEqualTo(receipts.get(i).getBody().path("id").asLong());}
            }
            assertThat(db.queryForList("SELECT s.id FROM sections s JOIN enrollments e ON e.section_id=s.id GROUP BY s.id,s.capacity HAVING COUNT(*)>s.capacity"))
                    .as("capacity after mixed wave %s",wave).isEmpty();
            assertThat(db.queryForList("SELECT e.student_id,s.term_code,s.course_id FROM enrollments e JOIN sections s ON s.id=e.section_id GROUP BY e.student_id,s.term_code,s.course_id HAVING COUNT(*)>1"))
                    .as("one section of a course per student and term after wave %s",wave).isEmpty();
            assertThat(db.queryForList("""
                    SELECT a.student_id FROM enrollments a JOIN enrollments b ON b.student_id=a.student_id AND a.section_id<b.section_id
                    JOIN sections sa ON sa.id=a.section_id JOIN sections sb ON sb.id=b.section_id AND sa.term_code=sb.term_code
                    JOIN section_meetings ma ON ma.section_id=a.section_id JOIN section_meetings mb ON mb.section_id=b.section_id
                    WHERE ma.day_of_week=mb.day_of_week AND ma.start_period<mb.end_period AND ma.end_period>mb.start_period
                    """)).as("no overlapping selected classes after wave %s",wave).isEmpty();
            queueCountersAndHeadAlwaysMatchDurableReceipts();
        }
        assertThat(db.queryForObject("SELECT COUNT(*) FROM selection_requests",Long.class)).isEqualTo(144L);
    }

    @Test
    void batchDeduplicatesAndRejectsInvalidItemsWithoutDiscardingValidOnes() {
        var key="batch-first";
        var items=batchAdmission.submit(101,List.of(
                new AdmissionCommand(1,101,SelectionOperation.ENROLL,key),
                new AdmissionCommand(1,101,SelectionOperation.ENROLL,key),
                new AdmissionCommand(1,101,SelectionOperation.DROP,key),
                new AdmissionCommand(999,101,SelectionOperation.ENROLL,"unknown"),
                new AdmissionCommand(2,101,SelectionOperation.ENROLL,"batch-second")));
        assertThat(items.get(0).ticket().id()).isEqualTo(items.get(1).ticket().id());
        assertThat(items.get(2).error().code()).isEqualTo("REQUEST_KEY_REUSED");
        assertThat(items.get(3).error().code()).isEqualTo("STUDENT_NOT_FOUND");
        assertThat(items.get(4).ticket().ticketNo()).isEqualTo(2);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM selection_requests",Long.class)).isEqualTo(2L);
    }

    @Test
    void batchReceiptAndSequenceRollbackTogetherBeforeCommit() {
        var transaction=new org.springframework.transaction.support.TransactionTemplate(transactions);
        assertThatThrownBy(()->transaction.execute(status->{
            var results=batchAdmission.submit(101,List.of(new AdmissionCommand(1,101,SelectionOperation.ENROLL,"rollback-batch")));
            assertThat(results.get(0).ticket().ticketNo()).isEqualTo(1);
            throw new IllegalStateException("injected failure before commit");
        })).isInstanceOf(IllegalStateException.class).hasMessage("injected failure before commit");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM selection_requests",Long.class)).isZero();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM selection_sequences",Long.class)).isZero();
        assertThat(batchAdmission.submit(101,List.of(new AdmissionCommand(1,101,SelectionOperation.ENROLL,"rollback-batch")))
                .get(0).ticket().ticketNo()).isEqualTo(1);
    }

    @Test
    void concurrentTransactionalBatchesReplayOneSetOfContiguousTickets() throws Exception {
        var commands=IntStream.rangeClosed(1,6).mapToObj(id->new AdmissionCommand(id,101,SelectionOperation.ENROLL,"parallel-batch-"+id)).toList();
        var pool=Executors.newFixedThreadPool(4);
        try {
                var gate=new CountDownLatch(1);
                var futures=IntStream.range(0,4).mapToObj(i->pool.submit(()->{gate.await();return batchAdmission.submit(101,commands);})).toList();
                gate.countDown();
                var first=futures.get(0).get(10,TimeUnit.SECONDS);
                for(var future:futures)assertThat(future.get(10,TimeUnit.SECONDS)).extracting(o->o.ticket().id())
                        .containsExactlyElementsOf(first.stream().map(o->o.ticket().id()).toList());
                assertThat(db.queryForList("SELECT ticket_no FROM selection_requests ORDER BY ticket_no",Long.class))
                        .containsExactly(1L,2L,3L,4L,5L,6L);
        } finally {pool.shutdownNow();}
    }

    @Test
    void batchStatusValidatesIdsAndNeverLeaksAnotherStudentsReceipts() throws Exception {
        var a=enrollAndWait(1,101);var b=enrollAndWait(2,101);
        var student=new TestBrowser(transport);student.login("student1","TestPassword123!");
        var result=student.getForEntity("/api/students/1/requests/status?ids="+a.path("id").asLong()+","+b.path("id").asLong(),JsonNode.class);
        assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(result.getBody().path("items")).hasSize(1);
        assertThat(result.getBody().path("items").get(0).path("studentId").asInt()).isEqualTo(1);
        assertThat(result.getHeaders().getFirst("Retry-After")).isEqualTo("3");
        assertThat(student.getForEntity("/api/students/2/requests/status?ids=1",JsonNode.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        for(var query:List.of("ids=0","ids=-1","ids=abc","ids=","ids="+String.join(",",java.util.Collections.nCopies(101,"1"))))
            assertThat(student.getForEntity("/api/students/1/requests/status?"+query,JsonNode.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    private ResponseEntity<JsonNode> submit(HttpMethod method, int student, int section, String key) {
        var headers = new HttpHeaders();
        headers.set("Idempotency-Key", key);
        return http.exchange("/api/students/{studentId}/enrollments/{sectionId}", method,
                new HttpEntity<Void>(headers), JsonNode.class, student, section);
    }

    private JsonNode enrollAndWait(int student, int section) throws Exception {
        return awaitTerminal(submit(HttpMethod.PUT, student, section, UUID.randomUUID().toString()));
    }

    private JsonNode status(ResponseEntity<JsonNode> receipt) {
        assertThat(receipt.getHeaders().getLocation()).isNotNull();
        var endpoint = receipt.getHeaders().getLocation().toString();
        return http.getForObject(endpoint, JsonNode.class);
    }

    private JsonNode awaitTerminal(ResponseEntity<JsonNode> receipt) throws Exception {
        return awaitTerminal(receipt, 10);
    }

    private JsonNode awaitTerminal(ResponseEntity<JsonNode> receipt, int timeoutSeconds) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        do {
            var current = status(receipt);
            if (!"PENDING".equals(current.path("state").asText())) {
                return current;
            }
            Thread.sleep(50);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("Ticket did not reach a terminal state: " + receipt.getBody());
    }

    private static void assertResult(JsonNode body, String state, String code) {
        assertThat(body.path("state").asText()).isEqualTo(state);
        if (code == null) {
            assertThat(body.path("resultCode").isNull()).isTrue();
        } else {
            assertThat(body.path("resultCode").asText()).isEqualTo(code);
        }
    }

    private static List<ResponseEntity<JsonNode>> simultaneous(int requests,
            IntFunction<ResponseEntity<JsonNode>> request) throws Exception {
        ExecutorService workers = Executors.newFixedThreadPool(requests);
        CountDownLatch ready = new CountDownLatch(requests);
        CountDownLatch go = new CountDownLatch(1);
        try {
            List<Future<ResponseEntity<JsonNode>>> pending = IntStream.range(0, requests)
                    .mapToObj(i -> workers.submit(() -> {
                        ready.countDown();
                        if (!go.await(10, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("Request wave did not start in time");
                        }
                        return request.apply(i);
                    })).toList();
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            List<ResponseEntity<JsonNode>> results = new ArrayList<>(requests);
            for (var future : pending) {
                results.add(future.get(15, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            workers.shutdownNow();
        }
    }
}
