package dev.campus.enrollment.queue.application;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CompletableFuture;

import dev.campus.enrollment.common.exception.EnrollmentProblem;
import dev.campus.enrollment.queue.dto.AdmissionCommand;
import dev.campus.enrollment.queue.model.SelectionOperation;
import dev.campus.enrollment.queue.model.SelectionState;
import dev.campus.enrollment.queue.model.SelectionTicket;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@Timeout(10)
class AdmissionBufferTest {
    final BatchAdmissionService database=mock(BatchAdmissionService.class);
    final SimpleMeterRegistry metrics=new SimpleMeterRegistry();
    AdmissionBuffer buffer;
    @AfterEach void close(){if(buffer!=null)buffer.stop();metrics.close();}
    private AdmissionCommand command(String key){return new AdmissionCommand(1,101,SelectionOperation.ENROLL,key);}
    private BatchAdmissionService.Outcome success(){return new BatchAdmissionService.Outcome(
            new SelectionTicket(101,1,1,SelectionOperation.ENROLL,SelectionState.PENDING,null,null,0,1,1L,Instant.now()),null);}
    private void failure(CompletableFuture<?> future,String code) {
        assertThatThrownBy(()->future.get(2,TimeUnit.SECONDS)).hasCauseInstanceOf(EnrollmentProblem.class)
                .satisfies(error->assertThat(((EnrollmentProblem)error.getCause()).code()).isEqualTo(code));
    }

    @Test void inMemoryAndInFlightWorkNeverReceivesAnAcceptedReceiptBeforeCommit() throws Exception {
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
        when(database.submit(anyLong(),anyList())).thenAnswer(call->{entered.countDown();release.await();return List.of(success());});
        buffer=new AdmissionBuffer(database,metrics,1,1,1,0,2000);
        var first=buffer.submit(command("durable-first"));
        try {
            assertThat(entered.await(2,TimeUnit.SECONDS)).isTrue();
            assertThat(first).isNotDone();
            failure(buffer.submit(command("overflow")),"ADMISSION_BUSY");
        } finally {release.countDown();}
        assertThat(first.get(2,TimeUnit.SECONDS).ticketNo()).isEqualTo(1);
    }

    @Test void expiredQueuedWorkIsNotPersistedAndCapacityRecovers() throws Exception {
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
        when(database.submit(anyLong(),anyList())).thenAnswer(call->{entered.countDown();release.await();return List.of(success());});
        buffer=new AdmissionBuffer(database,metrics,2,1,1,0,100);
        var first=buffer.submit(command("blocking"));
        assertThat(entered.await(2,TimeUnit.SECONDS)).isTrue();
        var expired=buffer.submit(command("must-expire"));
        try {assertThat(expired).isNotDone();TimeUnit.MILLISECONDS.sleep(160);}finally{release.countDown();}
        first.get(2,TimeUnit.SECONDS);failure(expired,"ADMISSION_EXPIRED");
        verify(database,times(1)).submit(anyLong(),anyList());
        assertThat(buffer.submit(command("after-recovery")).get(2,TimeUnit.SECONDS)).isNotNull();
    }

    @Test void ambiguousDatabaseFailureReturnsBusyAndAllowsTheOriginalKeyToRetry() throws Exception {
        when(database.submit(anyLong(),anyList())).thenThrow(new org.springframework.dao.DataAccessResourceFailureException("injected outage"))
                .thenReturn(List.of(success()));
        buffer=new AdmissionBuffer(database,metrics,1,1,1,0,2000);
        failure(buffer.submit(command("same-key")),"DATABASE_BUSY");
        assertThat(buffer.submit(command("same-key")).get(2,TimeUnit.SECONDS)).isNotNull();
    }

    @Test void cancelledHttpFutureDoesNotLeakAnAdmissionSlotAfterDatabaseReturns() throws Exception {
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
        when(database.submit(anyLong(),anyList())).thenAnswer(call->{entered.countDown();release.await();return List.of(success());});
        buffer=new AdmissionBuffer(database,metrics,1,1,1,0,2000);
        var first=buffer.submit(command("disconnected-browser"));
        assertThat(entered.await(2,TimeUnit.SECONDS)).isTrue();first.cancel(false);
        failure(buffer.submit(command("still-bounded")),"ADMISSION_BUSY");
        release.countDown();
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
        while(metrics.get("enrollment.admission.inflight").gauge().value()!=0 && System.nanoTime()<until)TimeUnit.MILLISECONDS.sleep(2);
        assertThat(buffer.submit(command("recovered-slot")).get(2,TimeUnit.SECONDS)).isNotNull();
    }

    @Test void shutdownCompletesWaitingRequestsAndRefusesNewOnes() throws Exception {
        var entered=new CountDownLatch(1);
        when(database.submit(anyLong(),anyList())).thenAnswer(call->{entered.countDown();new CountDownLatch(1).await();return List.of(success());});
        buffer=new AdmissionBuffer(database,metrics,2,1,1,0,2000);
        var first=buffer.submit(command("inflight"));assertThat(entered.await(2,TimeUnit.SECONDS)).isTrue();
        var queued=buffer.submit(command("queued"));buffer.stop();
        assertThat(first).isCompletedExceptionally();failure(queued,"ADMISSION_STOPPING");
        failure(buffer.submit(command("after-stop")),"ADMISSION_BUSY");
        assertThat(metrics.get("enrollment.admission.inflight").gauge().value()).isZero();
    }
}
