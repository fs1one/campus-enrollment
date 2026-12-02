package dev.campus.enrollment;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.campus.enrollment.catalog.application.CatalogService;
import dev.campus.enrollment.enrollment.application.EnrollmentService;
import dev.campus.enrollment.queue.infrastructure.persistence.SelectionQueueMapper;
import dev.campus.enrollment.queue.application.SelectionQueueService;
import dev.campus.enrollment.queue.model.QueueHead;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT, properties={
        "enrollment.queue.worker-enabled=false", "spring.datasource.hikari.transaction-isolation=TRANSACTION_READ_COMMITTED"})
@DirtiesContext(classMode=DirtiesContext.ClassMode.AFTER_CLASS)
@Timeout(45)
class DashboardReadTest {
    private static final String PASSWORD=UUID.randomUUID().toString();
    @Autowired JdbcTemplate db;
    @Autowired TestRestTemplate transport;
    @Autowired SelectionQueueService queue;
    @Autowired EnrollmentService enrollment;
    @Autowired PlatformTransactionManager transactions;
    @Autowired ObjectMapper json;
    @Autowired org.springframework.security.crypto.password.PasswordEncoder passwords;
    @MockitoSpyBean SelectionQueueMapper queueMapper;
    @MockitoSpyBean CatalogService catalog;
    private TestBrowser reader, writer, other, admin;
    private static String hash;
    private static final String URL="/api/students/1/dashboard?term=2026-FALL&sectionIds=101,102,103";

    @DynamicPropertySource static void database(DynamicPropertyRegistry props) {
        String url=System.getenv("ENROLLMENT_DASHBOARD_DB_URL");
        if(url==null){
            var mysql=new MySQLContainer<>("mysql:8.4").withDatabaseName("enrollment_dashboard_test");
            mysql.start();
            props.add("spring.datasource.url",mysql::getJdbcUrl);
            props.add("spring.datasource.username",mysql::getUsername);
            props.add("spring.datasource.password",mysql::getPassword);
        }else{
            if(!url.matches("jdbc:mysql://127\\.0\\.0\\.1:[0-9]+/enrollment_dashboard_test"))
                throw new IllegalArgumentException("Use the dedicated local enrollment_dashboard_test schema");
            props.add("spring.datasource.url",()->url);
            props.add("spring.datasource.username",()->System.getenv("ENROLLMENT_DASHBOARD_DB_USER"));
            props.add("spring.datasource.password",()->System.getenv("ENROLLMENT_DASHBOARD_DB_PASSWORD"));
        }
    }

    @BeforeEach void fixture() {
        for(String table:List.of("selection_requests","selection_sequences","enrollments","section_allowed_majors",
                "section_allowed_admission_years","term_credit_limits","section_meetings","selection_rounds",
                "admin_audit","user_accounts","sections","courses","students"))
            db.update("DELETE FROM "+table);
        db.update("INSERT INTO students(id,name,major_code,admission_year) VALUES(1,'One','CS',2026),(2,'Two','CS',2026)");
        db.update("INSERT INTO courses(id,code,title,credits) VALUES(101,'D101','Base',2),(102,'D102','Next',2),(103,'D103','Third',2)");
        db.update("INSERT INTO sections(id,course_id,label,capacity,teacher,location) VALUES(101,101,'A',2,'T1','R1'),(102,102,'A',2,'T2','R2'),(103,103,'A',2,'T3','R3')");
        db.update("INSERT INTO section_meetings(section_id,day_of_week,start_period,end_period) VALUES(101,1,1,3),(102,2,1,3),(103,3,1,3)");
        db.update("INSERT INTO enrollments(student_id,section_id) VALUES(1,101)");
        db.update("INSERT INTO term_credit_limits(term_code,max_credits) VALUES('2026-FALL',24)");
        db.update("INSERT INTO selection_rounds(name,term_code,starts_at,ends_at,drop_until,enabled) VALUES('Dashboard','2026-FALL',CURRENT_TIMESTAMP-INTERVAL 1 DAY,CURRENT_TIMESTAMP+INTERVAL 1 DAY,CURRENT_TIMESTAMP+INTERVAL 2 DAY,TRUE)");
        if(hash==null)hash=passwords.encode(PASSWORD);
        db.update("INSERT INTO user_accounts(username,password_hash,display_name,role,student_id) VALUES('dashboard-one',?,'One','STUDENT',1),('dashboard-two',?,'Two','STUDENT',2)",hash,hash);
        db.update("INSERT INTO user_accounts(username,password_hash,display_name,role) VALUES('dashboard-admin',?,'Admin','ADMIN')",hash);
        reader=login("dashboard-one");writer=login("dashboard-one");other=login("dashboard-two");admin=login("dashboard-admin");
    }

    @Test void combinedViewMatchesPersonalEndpointsAndConditionalReadStaysPrivate() throws Exception {
        var first=dashboard(reader,null);
        JsonNode view=first.getBody();
        assertThat(view.path("studentId").asLong()).isEqualTo(1);
        assertThat(view.path("term").asText()).isEqualTo("2026-FALL");
        assertThat(view.path("timetable")).isEqualTo(reader.getForObject("/api/students/1/timetable",JsonNode.class));
        assertThat(view.path("history")).isEqualTo(reader.getForObject("/api/students/1/requests",JsonNode.class));
        assertThat(view.path("eligibility")).isEqualTo(reader.getForObject("/api/students/1/eligibility?sectionIds=101,102,103",JsonNode.class));
        assertThat(view.path("pending").size()).isZero();
        assertThat(view.path("rounds").size()).isEqualTo(1);
        String etag=first.getHeaders().getETag();
        assertThat(etag).isNotBlank();
        assertThat(first.getHeaders().getCacheControl()).contains("private","no-cache");
        assertThat(first.getHeaders().getVary()).contains("Cookie");
        assertThat(conditional(reader,URL,etag).getStatusCode()).isEqualTo(HttpStatus.NOT_MODIFIED);
        assertThat(conditional(reader,URL,etag).getBody()).isNull();
        assertThat(conditional(reader,URL,"\"unrelated\", "+etag).getStatusCode()).isEqualTo(HttpStatus.NOT_MODIFIED);
        assertThat(conditional(other,URL,etag).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(conditional(new TestBrowser(transport),URL,etag).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(dashboard(admin,null).getStatusCode()).isEqualTo(HttpStatus.OK);
        emit("contracts",Map.of("privateConditional304",true,"owner",true,"admin",true,"other403",true,"anonymous401",true));
    }

    @Test void acceptanceCompletionDropAndReplayRemainVisibleAcrossSessions() throws Exception {
        var before=dashboard(reader,null);
        JsonNode ticket=submit(writer,HttpMethod.PUT,102,"dashboard-enroll");
        var accepted=dashboard(reader,before.getHeaders().getETag());
        assertThat(accepted.getBody().path("rosterVersion").asLong()).isZero();
        assertThat(accepted.getBody().path("ticketVersion")).isNotEqualTo(before.getBody().path("ticketVersion"));
        assertThat(accepted.getBody().path("pending").size()).isEqualTo(1);
        assertThat(queue.process(new QueueHead(102,ticket.path("ticketNo").asLong()))).isTrue();
        var enrolled=dashboard(reader,accepted.getHeaders().getETag());
        assertThat(enrolled.getBody().path("rosterVersion").asLong()).isEqualTo(1);
        assertThat(enrolled.getBody().path("timetable").size()).isEqualTo(2);
        assertThat(enrolled.getBody().path("pending").size()).isZero();
        assertCredits(enrolled.getBody(),4);
        var replayHeaders=new HttpHeaders();replayHeaders.set("Idempotency-Key","dashboard-enroll");
        var replay=writer.exchange("/api/students/1/enrollments/102",HttpMethod.PUT,new HttpEntity<>(replayHeaders),JsonNode.class);
        assertThat(replay.getBody().path("id")).isEqualTo(ticket.path("id"));
        assertThat(conditional(reader,URL,enrolled.getHeaders().getETag()).getStatusCode()).isEqualTo(HttpStatus.NOT_MODIFIED);
        JsonNode drop=submit(writer,HttpMethod.DELETE,102,"dashboard-drop");
        assertThat(queue.process(new QueueHead(102,drop.path("ticketNo").asLong()))).isTrue();
        var dropped=dashboard(reader,enrolled.getHeaders().getETag());
        assertThat(dropped.getBody().path("rosterVersion").asLong()).isEqualTo(2);
        assertThat(dropped.getBody().path("timetable").size()).isEqualTo(1);
        assertCredits(dropped.getBody(),2);
        emit("writes",Map.of("admissionInvalidates",true,"terminalInvalidates",true,"enrollVersion",1,"dropVersion",2,"replayNoMutation",true));
    }

    @Test void rolledBackAndNoOpMutationsDoNotAdvanceRosterOrChangeView() throws Exception {
        var before=dashboard(reader,null);
        var tx=new TransactionTemplate(transactions);
        tx.executeWithoutResult(status->{
            enrollment.enroll(1,102);
            assertThat(db.queryForObject("SELECT roster_version FROM students WHERE id=1",Long.class)).isEqualTo(1);
            status.setRollbackOnly();
        });
        tx.executeWithoutResult(status->{enrollment.enroll(1,101);enrollment.drop(1,103);});
        assertThat(db.queryForObject("SELECT roster_version FROM students WHERE id=1",Long.class)).isZero();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM enrollments WHERE student_id=1",Long.class)).isEqualTo(1);
        assertThat(conditional(reader,URL,before.getHeaders().getETag()).getStatusCode()).isEqualTo(HttpStatus.NOT_MODIFIED);
        emit("rollback",Map.of("rosterAndEnrollmentRollbackTogether",true,"noOpDoesNotAdvance",true));
    }

    @Test void dashboardUsesOneSnapshotDuringConcurrentCommittedEnrollment() throws Exception {
        dashboard(reader,null); // Red before implementation: endpoint is absent.
        var captured=new CountDownLatch(1);var release=new CountDownLatch(1);var once=new AtomicBoolean();
        doAnswer(call->{
            Object rows=call.callRealMethod();
            if(once.compareAndSet(false,true)){
                captured.countDown();
                if(!release.await(15,TimeUnit.SECONDS))throw new AssertionError("Dashboard snapshot not released");
            }
            return rows;
        }).when(catalog).timetable(1);
        var reading=CompletableFuture.supplyAsync(()->dashboard(reader,null));
        JsonNode snapshot;
        try{
            assertThat(captured.await(10,TimeUnit.SECONDS)).isTrue();
            JsonNode ticket=submit(writer,HttpMethod.PUT,102,"dashboard-interleave");
            assertThat(queue.process(new QueueHead(102,ticket.path("ticketNo").asLong()))).isTrue();
        }finally{release.countDown();}
        snapshot=reading.get(15,TimeUnit.SECONDS).getBody();
        assertThat(snapshot.path("rosterVersion").asLong()).isZero();
        assertThat(snapshot.path("timetable").size()).isEqualTo(1);
        assertCredits(snapshot,2);
        assertThat(snapshot.path("history").path("items").size()).isZero();
        var current=dashboard(reader,null).getBody();
        assertThat(current.path("rosterVersion").asLong()).isEqualTo(1);
        assertThat(current.path("timetable").size()).isEqualTo(2);
        assertCredits(current,4);
        emit("snapshot",Map.of("writerCommittedWhileReadPaused",true,"oldSelectedCredits",2,"nextSelectedCredits",4));
    }

    @Test void administrativeProfileAndRoundChangesInvalidateWithoutRosterWrites() throws Exception {
        String url="/api/students/2/dashboard?term=2026-FALL&sectionIds=101,102,103";
        var before=conditional(other,url,null);
        assertThat(before.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(admin.exchange("/api/admin/students/2/academic-profile",HttpMethod.PUT,
                new HttpEntity<>(Map.of("majorCode","EE","admissionYear",2026)),JsonNode.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        var profile=conditional(other,url,before.getHeaders().getETag());
        assertThat(profile.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(profile.getBody().path("rosterVersion").asLong()).isZero();
        assertThat(profile.getBody().path("eligibility").path("profile").path("majorCode").asText()).isEqualTo("EE");
        long round=db.queryForObject("SELECT id FROM selection_rounds LIMIT 1",Long.class);
        db.update("UPDATE selection_rounds SET enabled=false WHERE id=?",round);
        var disabled=conditional(other,url,profile.getHeaders().getETag());
        assertThat(disabled.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(disabled.getBody().path("rounds").get(0).path("phase").asText()).isEqualTo("DISABLED");
        assertThat(conditional(reader,"/api/students/1/dashboard?sectionIds=102",disabled.getHeaders().getETag()).getStatusCode()).isEqualTo(HttpStatus.OK);
        emit("otherInvalidation",Map.of("profile",true,"round",true,"candidateScope",true));
    }

    @Test void pendingOutsideFirstHistoryPageIsIncludedAndTransitionsInvalidate() throws Exception {
        dashboard(reader,null);
        db.update("INSERT INTO selection_sequences(section_id,next_ticket,head_ticket,pending_count) VALUES(103,152,1,151)");
        for(int ticket=1;ticket<=151;ticket++)
            db.update("INSERT INTO selection_requests(section_id,ticket_no,student_id,request_key,operation) VALUES(103,?,1,?,'ENROLL')",ticket,"dashboard-history-"+ticket);
        var before=dashboard(reader,null);
        assertThat(before.getBody().path("history").path("items").size()).isEqualTo(50);
        assertThat(before.getBody().path("pending").size()).isEqualTo(151);
        assertThat(before.getBody().path("history").path("nextCursor").isNull()).isFalse();
        verify(queueMapper,times(2)).pendingForStudent(1);
        assertThat(queue.process(new QueueHead(103,1))).isTrue();
        var after=dashboard(reader,before.getHeaders().getETag());
        assertThat(after.getBody().path("pending").size()).isEqualTo(150);
        assertThat(after.getBody().path("rosterVersion").asLong()).isEqualTo(1);
        emit("pagination",Map.of("history",50,"pendingBefore",151,"pendingAfter",150));
    }

    @Test void inputValidationAndMissingStudentNeverReturnConditionalSuccess() throws Exception {
        dashboard(reader,null);
        for(String url:List.of("/api/students/0/dashboard","/api/students/1/dashboard?sectionIds=-1",
                "/api/students/1/dashboard?term=bad%20term"))
            assertThat(admin.getForEntity(url,JsonNode.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(admin.getForEntity("/api/students/999/dashboard",JsonNode.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        emit("validation",Map.of("invalid400",true,"missing404",true));
    }

    private TestBrowser login(String name){var browser=new TestBrowser(transport);browser.login(name,PASSWORD);return browser;}
    private ResponseEntity<JsonNode> dashboard(TestBrowser browser,String etag){
        var response=conditional(browser,URL,etag);assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);return response;
    }
    private ResponseEntity<JsonNode> conditional(TestBrowser browser,String url,String etag){
        var headers=new HttpHeaders();if(etag!=null)headers.set(HttpHeaders.IF_NONE_MATCH,etag);
        return browser.exchange(url,HttpMethod.GET,new HttpEntity<>(headers),JsonNode.class);
    }
    private JsonNode submit(TestBrowser browser,HttpMethod method,int section,String key){
        var headers=new HttpHeaders();headers.set("Idempotency-Key",key);
        var response=browser.exchange("/api/students/1/enrollments/"+section,method,new HttpEntity<>(headers),JsonNode.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);return response.getBody();
    }
    private static void assertCredits(JsonNode view,int selected){
        var term=view.path("eligibility").path("terms").get(0);
        assertThat(term.path("selectedCredits").asInt()).isEqualTo(selected);
        assertThat(term.path("remainingCredits").asInt()).isEqualTo(24-selected);
    }
    private void emit(String name,Object data)throws Exception{
        String output=System.getenv("ENROLLMENT_DASHBOARD_EVIDENCE_DIR");
        if(output!=null)Files.writeString(Path.of(output,name+".json"),json.writeValueAsString(data)+"\n");
    }
}

