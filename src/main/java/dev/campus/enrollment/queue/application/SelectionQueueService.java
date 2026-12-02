package dev.campus.enrollment.queue.application;

import java.sql.SQLException;
import java.util.List;
import java.util.regex.Pattern;

import dev.campus.enrollment.common.exception.EnrollmentProblem;
import dev.campus.enrollment.enrollment.infrastructure.persistence.EnrollmentMapper;
import dev.campus.enrollment.enrollment.application.EnrollmentService;
import dev.campus.enrollment.queue.infrastructure.persistence.SelectionQueueMapper;
import dev.campus.enrollment.queue.dto.RequestHistoryPage;
import dev.campus.enrollment.round.application.RoundService;

import dev.campus.enrollment.queue.model.QueueHead;
import dev.campus.enrollment.queue.model.SelectionOperation;
import dev.campus.enrollment.queue.model.SelectionState;
import dev.campus.enrollment.queue.model.SelectionTicket;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class SelectionQueueService {
    private static final Pattern KEY_FORMAT = Pattern.compile("[a-zA-Z0-9._-]{1,64}");
    private static final int MYSQL_NOWAIT_CONFLICT = 3572;
    private static final int MAX_ATTEMPTS = 5;

    private final SelectionQueueMapper queue;
    private final EnrollmentMapper students;
    private final EnrollmentService enrollment;
    private final int maxPendingPerSection;
    private final RoundService rounds;
    private final boolean twoPhase;
    private final io.micrometer.core.instrument.MeterRegistry meters;
    private final com.fasterxml.jackson.databind.ObjectMapper objectMapper;

    public SelectionQueueService(SelectionQueueMapper queue, EnrollmentMapper students, EnrollmentService enrollment, RoundService rounds,
            @Value("${enrollment.queue.max-pending-per-section:1000}") int maxPendingPerSection,
            @Value("${enrollment.admission.two-phase:false}") boolean twoPhase,
            io.micrometer.core.instrument.MeterRegistry meters,
            com.fasterxml.jackson.databind.ObjectMapper objectMapper) {
        if (maxPendingPerSection < 1) {
            throw new IllegalArgumentException("max-pending-per-section must be positive");
        }
        this.queue = queue;
        this.rounds = rounds;
        this.students = students;
        this.enrollment = enrollment;
        this.maxPendingPerSection = maxPendingPerSection;
        this.twoPhase = twoPhase;
        this.meters = meters;
        this.objectMapper = objectMapper;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public SelectionTicket submit(long studentId, long sectionId, SelectionOperation operation, String key) {
        validateKey(key);
        SelectionTicket existing = queue.findByKey(sectionId, studentId, key);
        if (existing != null) {
            return replay(existing, operation);
        }
        if (!students.studentExists(studentId)) {
            throw new EnrollmentProblem(HttpStatus.NOT_FOUND, "STUDENT_NOT_FOUND", "Student was not found.");
        }
        if (!queue.sectionExists(sectionId)) {
            throw new EnrollmentProblem(HttpStatus.NOT_FOUND, "SECTION_NOT_FOUND", "Section was not found.");
        }
        long roundId = rounds.admit(sectionId, operation);

        // Neither domain write locks nor worker row locks are required to issue a new ticket.
        queue.lockSequence(sectionId);
        existing = queue.findByKey(sectionId, studentId, key);
        if (existing != null) {
            return replay(existing, operation);
        }
        roundId = rounds.admit(sectionId, operation);
        if (queue.pendingCount(sectionId) >= maxPendingPerSection) {
            throw new EnrollmentProblem(HttpStatus.SERVICE_UNAVAILABLE, "SELECTION_QUEUE_FULL",
                    "The queue for this section is full. Retry later using the same request key.");
        }
        long ticketNo = queue.nextTicket(sectionId);
        queue.insert(sectionId, ticketNo, studentId, key, operation, roundId);
        queue.advanceSequence(sectionId);
        return queue.findByKey(sectionId, studentId, key);
    }

    public static void validateKey(String key) {
        if (key == null || !KEY_FORMAT.matcher(key).matches()) throw new EnrollmentProblem(HttpStatus.BAD_REQUEST,
                "INVALID_REQUEST_KEY", "Use 1–64 letters, digits, dots, underscores or hyphens in Idempotency-Key.");
    }

    public static SelectionTicket replay(SelectionTicket ticket, SelectionOperation operation) {
        if (ticket.operation() != operation) {
            throw new EnrollmentProblem(HttpStatus.CONFLICT, "REQUEST_KEY_REUSED",
                    "This request key was already used for a different operation in this section.");
        }
        return ticket;
    }

    public SelectionTicket status(long studentId, long sectionId, long ticketNo) {
        SelectionTicket ticket = queue.findForStudent(sectionId, ticketNo, studentId);
        if (ticket == null) {
            throw new EnrollmentProblem(HttpStatus.NOT_FOUND, "TICKET_NOT_FOUND", "Selection ticket was not found.");
        }
        return ticket;
    }

    public List<QueueHead> readyHeads() {
        return queue.readyHeads();
    }

    public QueueHead nextHead(long sectionId) { return queue.nextHead(sectionId); }

    public RequestHistoryPage history(long studentId, long before, int limit, boolean pending) {
        var items = queue.history(studentId, before, limit + 1, pending);
        boolean more = items.size() > limit;
        var page = more ? items.subList(0, limit) : items;
        return new RequestHistoryPage(page, more ? page.get(page.size()-1).id() : null);
    }

    public List<SelectionTicket> pending(long studentId) {
        return queue.pendingForStudent(studentId);
    }

    public List<SelectionTicket> statuses(long studentId, List<Long> ids) {
        return ids.isEmpty() ? List.of() : queue.statuses(studentId, ids);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public boolean process(QueueHead head) {
        SelectionTicket ticket = queue.claim(head);
        if (ticket == null) {
            return false; // Another worker owns this head, or already completed it.
        }
        String success;
        try {
            if (ticket.operation() == SelectionOperation.ENROLL) {
                enrollment.enroll(ticket.studentId(), ticket.sectionId());
                success = "ENROLLED";
            } else {
                enrollment.drop(ticket.studentId(), ticket.sectionId());
                success = "DROPPED";
            }
        } catch (EnrollmentProblem rejection) {
            // All expected business refusals happen before any enrollment mutation.
            finish(ticket, SelectionState.REJECTED, rejection.code(), detailJson(rejection));
            return true;
        } catch (DataAccessException error) {
            // NOWAIT applies only to the domain locks acquired before mutating an enrollment.
            if (!isNowaitConflict(error)) {
                throw error; // Roll back the whole transaction; never report a false terminal result.
            }
            retryOrFail(ticket, "TEMPORARY_LOCK_RETRY_EXHAUSTED");
            return false;
        }
        // Commit the business mutation and its receipt together, or roll both back.
        finish(ticket, SelectionState.SUCCEEDED, success, null);
        return true;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void retryAfterTransactionError(QueueHead head) {
        // Recheck durable state in a new transaction, including if the commit outcome was unclear.
        SelectionTicket ticket = queue.claim(head);
        if (ticket != null) {
            retryOrFail(ticket, "PROCESSING_RETRY_EXHAUSTED");
        }
    }

    /**
     * Parallel mode: claim any processable ticket of the section (not strictly the head) and
     * complete it. Out-of-order completion is handled by advanceHeadAfterComplete.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public boolean processAny(long sectionId) {
        SelectionTicket ticket = queue.claimAnyPending(sectionId);
        if (ticket == null) {
            return false;
        }
        return completeOne(ticket);
    }

    /**
     * Windowed parallel mode: only tickets inside [from,to) may be claimed, so an earlier
     * segment always finishes before a later one starts. Inside the window it is still parallel.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public boolean processInWindow(long sectionId, long from, long to) {
        SelectionTicket ticket = queue.claimInWindow(sectionId, from, to);
        if (ticket == null) {
            return false;
        }
        return completeOne(ticket);
    }

    public int pendingInWindow(long sectionId, long from, long to) {
        return queue.pendingInWindow(sectionId, from, to);
    }

    public Long headTicket(long sectionId) {
        return queue.headTicket(sectionId);
    }

    /**
     * Reservation model: a PENDING ticket may hold a seat until {@code expires_at}. Expiry is a
     * CAS on (state='PENDING' AND expired), so a concurrent confirm and a concurrent sweep can
     * never both win — and the seat is released only by the winner.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public boolean expireReservation(long sectionId, long ticketNo) {
        if (!twoPhase) {
            return false;
        }
        if (queue.expireIfPending(sectionId, ticketNo) != 1) {
            return false;
        }
        students.releaseSeat(sectionId);
        queue.advanceHeadAfterComplete(sectionId);
        meters.counter("enroll.release.expired").increment();
        return true;
    }

    public java.util.List<QueueHead> dueReservations(int limit) {
        return queue.dueReservations(limit);
    }

    public boolean twoPhase() {
        return twoPhase;
    }

    private boolean completeOne(SelectionTicket ticket) {
        // The deadline may have passed while this ticket waited in the queue. Expiring here keeps
        // the worker and the sweeper racing on the same CAS, so only one of them can release.
        if (twoPhase) {
            int expired = queue.expireIfPending(ticket.sectionId(), ticket.ticketNo());
            if (expired == 1) {
                students.releaseSeat(ticket.sectionId());
                queue.advanceHeadAfterComplete(ticket.sectionId());
                return true;
            }
        }
        String success;
        try {
            if (ticket.operation() == SelectionOperation.ENROLL) {
                enrollment.enroll(ticket.studentId(), ticket.sectionId());
                success = "ENROLLED";
            } else {
                enrollment.drop(ticket.studentId(), ticket.sectionId());
                success = "DROPPED";
            }
        } catch (EnrollmentProblem rejection) {
            finishAny(ticket, SelectionState.REJECTED, rejection.code(), detailJson(rejection));
            return true;
        } catch (DataAccessException error) {
            if (!isNowaitConflict(error)) {
                throw error;
            }
            retryOrFailAny(ticket, "TEMPORARY_LOCK_RETRY_EXHAUSTED");
            return false;
        }
        finishAny(ticket, SelectionState.SUCCEEDED, success, null);
        return true;
    }

    private void retryOrFailAny(SelectionTicket ticket, String failureCode) {
        if (ticket.attempts() + 1 >= MAX_ATTEMPTS) {
            finishAny(ticket, SelectionState.FAILED, failureCode, null);
        } else {
            queue.defer(ticket, 1 << ticket.attempts());
        }
    }

    private void finishAny(SelectionTicket ticket, SelectionState state, String code, String detail) {
        if (queue.complete(ticket, state, code, detail) != 1)
            throw new IllegalStateException("Parallel ticket completion raced; rolling back");
        if (queue.advanceHeadAfterComplete(ticket.sectionId()) != 1)
            throw new IllegalStateException("Queue counter invariant violated; rolling back ticket completion");
    }

    private void retryOrFail(SelectionTicket ticket, String failureCode) {
        if (ticket.attempts() + 1 >= MAX_ATTEMPTS) {
            finish(ticket, SelectionState.FAILED, failureCode, null);
        } else {
            queue.defer(ticket, 1 << ticket.attempts());
        }
    }

    /** 把结构化拒绝原因序列化成 JSON；没有附加信息就存 null，不写空对象。 */
    private String detailJson(EnrollmentProblem rejection) {
        var detail = rejection.detail();
        if (detail == null || detail.isEmpty()) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(detail);
        } catch (Exception unableToSerialize) {
            return null;
        }
    }

    private void finish(SelectionTicket ticket, SelectionState state, String code, String detail) {
        if (queue.complete(ticket, state, code, detail) != 1 || queue.advanceHead(ticket) != 1)
            throw new IllegalStateException("Queue head/counter invariant violated; rolling back ticket completion");
    }

    public static boolean isNowaitConflict(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql && sql.getErrorCode() == MYSQL_NOWAIT_CONFLICT) {
                return true;
            }
        }
        return false;
    }
}
