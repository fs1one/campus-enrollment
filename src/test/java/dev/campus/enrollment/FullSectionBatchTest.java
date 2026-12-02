package dev.campus.enrollment;

import java.util.List;
import java.util.stream.IntStream;
import javax.sql.DataSource;

import dev.campus.enrollment.queue.application.BatchAdmissionService;
import dev.campus.enrollment.queue.application.FullSectionBatchService;
import dev.campus.enrollment.queue.application.SelectionQueueService;
import dev.campus.enrollment.queue.dto.AdmissionCommand;
import dev.campus.enrollment.queue.model.QueueHead;
import dev.campus.enrollment.queue.model.SelectionOperation;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties="enrollment.queue.worker-enabled=false")
@DirtiesContext(classMode=DirtiesContext.ClassMode.AFTER_CLASS)
@Timeout(20)
class FullSectionBatchTest {
    @Autowired JdbcTemplate db;
    @Autowired DataSource connections;
    @Autowired BatchAdmissionService admission;
    @Autowired FullSectionBatchService batches;
    @Autowired SelectionQueueService ordinary;
    @Autowired PlatformTransactionManager transactions;

    @DynamicPropertySource static void database(DynamicPropertyRegistry props) {
        var mysql=new MySQLContainer<>("mysql:8.4").withDatabaseName("enrollment_batch_test");mysql.start();
        props.add("spring.datasource.url",mysql::getJdbcUrl);props.add("spring.datasource.username",mysql::getUsername);props.add("spring.datasource.password",mysql::getPassword);
    }
    @BeforeEach void fixture() {
        for(var table:List.of("selection_requests","selection_sequences","enrollments","section_meetings","sections","courses","students","selection_rounds"))db.update("DELETE FROM "+table);
        db.update("INSERT INTO students(id,name) VALUES "+String.join(",",IntStream.rangeClosed(1,12).mapToObj(i->"("+i+",'Student "+i+"')").toList()));
        db.update("INSERT INTO courses(id,code,title) VALUES(10,'DB','Database'),(20,'OS','Operating systems')");
        db.update("INSERT INTO sections(id,course_id,label,capacity) VALUES(101,10,'A',1),(102,10,'B',2),(201,20,'A',2)");
        db.update("INSERT INTO section_meetings(section_id,day_of_week,start_period,end_period) VALUES(101,1,1,3),(201,1,2,4)");
        db.update("INSERT INTO enrollments(student_id,section_id) VALUES(1,101),(2,102),(3,201)");
        db.update("INSERT INTO selection_rounds(name,term_code,starts_at,ends_at,drop_until,enabled) VALUES('Batch test','2026-FALL',CURRENT_TIMESTAMP-INTERVAL 1 DAY,CURRENT_TIMESTAMP+INTERVAL 1 DAY,CURRENT_TIMESTAMP+INTERVAL 2 DAY,TRUE)");
    }
    @AfterEach void invariant() {
        assertThat(db.queryForObject("""
                SELECT COUNT(*) FROM selection_sequences s WHERE
                s.pending_count<>(SELECT COUNT(*) FROM selection_requests q WHERE q.section_id=s.section_id AND q.state='PENDING')
                OR s.head_ticket<>COALESCE((SELECT MIN(q.ticket_no) FROM selection_requests q WHERE q.section_id=s.section_id AND q.state='PENDING'),s.next_ticket)
                """,Long.class)).isZero();
    }
    private AdmissionCommand enroll(int student){return new AdmissionCommand(student,101,SelectionOperation.ENROLL,"action-"+student);}
    private void submit(int...students){admission.submit(101,IntStream.of(students).mapToObj(this::enroll).toList());}

    @Test void fullBatchPreservesDuplicateCourseConflictAndExistingEnrollmentSemantics() {
        submit(1,2,3,4,5);assertThat(batches.process(new QueueHead(101,1))).isEqualTo(5);
        assertThat(db.queryForList("SELECT result_code FROM selection_requests ORDER BY ticket_no",String.class))
                .containsExactly("ENROLLED","ALREADY_ENROLLED_IN_COURSE","SCHEDULE_CONFLICT","SECTION_FULL","SECTION_FULL");
        assertThat(db.queryForList("SELECT state FROM selection_requests ORDER BY ticket_no",String.class))
                .containsExactly("SUCCEEDED","REJECTED","REJECTED","REJECTED","REJECTED");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM enrollments",Long.class)).isEqualTo(3L);
    }
    @Test void fullBatchStopsBeforeDropAndLaterEnrollmentUsesReleasedSeat() {
        admission.submit(101,List.of(enroll(4),enroll(5),new AdmissionCommand(1,101,SelectionOperation.DROP,"drop"),enroll(6)));
        assertThat(batches.process(new QueueHead(101,1))).isEqualTo(2);
        assertThat(ordinary.status(1,101,3).state().name()).isEqualTo("PENDING");
        assertThat(batches.process(new QueueHead(101,3))).isZero();assertThat(ordinary.process(new QueueHead(101,3))).isTrue();
        assertThat(batches.process(new QueueHead(101,4))).isZero();assertThat(ordinary.process(new QueueHead(101,4))).isTrue();
        assertThat(db.queryForList("SELECT student_id FROM enrollments WHERE section_id=101",Long.class)).containsExactly(6L);
    }
    @Test void lockedLaterStudentRollsBackBulkAttemptWithoutSpendingHeadRetries() throws Exception {
        submit(4,5);
        try(var connection=connections.getConnection()) {
            connection.setAutoCommit(false);
            try(var query=connection.prepareStatement("SELECT id FROM students WHERE id=5 FOR UPDATE");var result=query.executeQuery()) {
                assertThat(result.next()).isTrue();
                assertThatThrownBy(()->batches.process(new QueueHead(101,1))).isInstanceOf(org.springframework.dao.DataAccessException.class)
                        .satisfies(error->assertThat(SelectionQueueService.isNowaitConflict(error)).isTrue());
                assertThat(db.queryForList("SELECT attempts FROM selection_requests",Integer.class)).containsOnly(0);
                assertThat(ordinary.process(new QueueHead(101,1))).isTrue();
                assertThat(ordinary.status(4,101,1).attempts()).isEqualTo(1);
                assertThat(ordinary.status(5,101,2).state().name()).isEqualTo("PENDING");
            } finally {connection.rollback();}
        }
        assertThat(ordinary.process(new QueueHead(101,2))).isTrue();
    }
    @Test void delayedReceiptIsAHardBoundaryAndCannotBeOvertaken() {
        submit(4,5,6);db.update("UPDATE selection_requests SET available_at=CURRENT_TIMESTAMP+INTERVAL 1 HOUR WHERE ticket_no=2");
        assertThat(batches.process(new QueueHead(101,1))).isZero();assertThat(ordinary.process(new QueueHead(101,1))).isTrue();
        assertThat(batches.process(new QueueHead(101,2))).isZero();assertThat(ordinary.process(new QueueHead(101,2))).isFalse();
        assertThat(ordinary.status(6,101,3).state().name()).isEqualTo("PENDING");
    }
    @Test void terminalBatchAndHeadAdvanceRollbackAsOneTransaction() {
        submit(4,5,6);
        assertThatThrownBy(()->new TransactionTemplate(transactions).execute(status->{
            assertThat(batches.process(new QueueHead(101,1))).isEqualTo(3);throw new IllegalStateException("failure before commit");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(db.queryForList("SELECT state FROM selection_requests",String.class)).containsOnly("PENDING");
        assertThat(db.queryForObject("SELECT head_ticket FROM selection_sequences WHERE section_id=101",Long.class)).isEqualTo(1L);
        assertThat(batches.process(new QueueHead(101,1))).isEqualTo(3);
    }
    @Test void missingStudentFallsBackToOrdinaryExplicitRejection() {
        submit(4,5);db.update("DELETE FROM students WHERE id=5");
        assertThat(batches.process(new QueueHead(101,1))).isZero();assertThat(ordinary.process(new QueueHead(101,1))).isTrue();
        assertThat(ordinary.process(new QueueHead(101,2))).isTrue();
        assertThat(ordinary.status(5,101,2).resultCode()).isEqualTo("STUDENT_NOT_FOUND");
    }
    @Test void waitingForAdmissionCounterCannotIssueANewReceiptAfterTheRoundDeadline() throws Exception {
        db.update("INSERT INTO selection_sequences(section_id) VALUES(101)");
        db.update("UPDATE selection_rounds SET ends_at=CURRENT_TIMESTAMP(6)+INTERVAL 1 SECOND");
        var pool=java.util.concurrent.Executors.newSingleThreadExecutor();
        try(var connection=connections.getConnection()) {
            connection.setAutoCommit(false);
            java.util.concurrent.Future<List<BatchAdmissionService.Outcome>> future;
            try(var lock=connection.prepareStatement("SELECT section_id FROM selection_sequences WHERE section_id=101 FOR UPDATE");var rows=lock.executeQuery()) {
                assertThat(rows.next()).isTrue();future=pool.submit(()->admission.submit(101,List.of(enroll(4))));
                Thread.sleep(150);assertThat(future.isDone()).isFalse();Thread.sleep(1600);
            } finally {connection.rollback();}
            assertThat(future.get(5,java.util.concurrent.TimeUnit.SECONDS).get(0).error().code()).isEqualTo("ROUND_CLOSED");
            assertThat(db.queryForObject("SELECT COUNT(*) FROM selection_requests",Long.class)).isZero();
            assertThat(db.queryForObject("SELECT next_ticket FROM selection_sequences WHERE section_id=101",Long.class)).isEqualTo(1L);
        } finally {pool.shutdownNow();}
    }
}
