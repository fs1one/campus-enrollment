package dev.campus.enrollment.enrollment.application;

import java.util.List;
import java.util.Map;

import dev.campus.enrollment.enrollment.dto.CatalogEntry;
import dev.campus.enrollment.enrollment.dto.CandidateSection;
import dev.campus.enrollment.common.exception.EnrollmentProblem;
import dev.campus.enrollment.enrollment.infrastructure.persistence.EnrollmentMapper;
import dev.campus.enrollment.enrollment.infrastructure.persistence.EnrollmentMapper.CandidateRow;
import dev.campus.enrollment.enrollment.model.Enrollment;
import dev.campus.enrollment.enrollment.model.Section;
import dev.campus.enrollment.policy.application.EligibilityService;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import java.util.concurrent.TimeUnit;

@Service
public class EnrollmentService {
    private final EnrollmentMapper mapper;
    private final EligibilityService eligibility;
    /**
     * pessimistic = SELECT ... FOR UPDATE on the section row (original behaviour).
     * cas         = atomic UPDATE ... WHERE selected_count &lt; capacity (no section lock).
     */
    private final String strategy;
    /** Two-phase mode: the seat was already taken at admission time, so confirm must not take it twice. */
    private final boolean reservationMode;
    private final MeterRegistry meters;

    public EnrollmentService(EnrollmentMapper mapper, EligibilityService eligibility,
            @Value("${enrollment.strategy:pessimistic}") String strategy,
            @Value("${enrollment.admission.two-phase:false}") boolean reservationMode,
            MeterRegistry meters) {
        if (!"pessimistic".equals(strategy) && !"cas".equals(strategy)) {
            throw new IllegalArgumentException("Unsupported enrollment.strategy: " + strategy);
        }
        this.mapper = mapper;
        this.eligibility = eligibility;
        this.strategy = strategy;
        this.reservationMode = reservationMode;
        this.meters = meters;
    }

    public List<CatalogEntry> sections() {
        return mapper.listSections();
    }

    public List<CandidateSection> courseCandidates(long studentId, long courseId) {
        if (!mapper.studentExists(studentId)) {
            throw new EnrollmentProblem(HttpStatus.NOT_FOUND, "STUDENT_NOT_FOUND", "Student was not found.");
        }
        if (!mapper.courseExists(courseId)) {
            throw new EnrollmentProblem(HttpStatus.NOT_FOUND, "COURSE_NOT_FOUND", "Course was not found.");
        }
        var rows = mapper.listCourseCandidates(studentId, courseId);
        var rules = eligibility.evaluate(studentId, rows.stream().map(CandidateRow::sectionId).toList());
        return rows.stream()
                .map(row -> candidateSection(row, rules.get(row.sectionId()).reason()))
                .toList();
    }

    private CandidateSection candidateSection(CandidateRow row, String eligibilityReason) {
        String reason = null;
        if (row.alreadyEnrolledInCourse()) {
            reason = "ALREADY_ENROLLED_IN_COURSE";
        } else if (row.remainingSeats() <= 0) {
            reason = "SECTION_FULL";
        } else if (row.scheduleConflict()) {
            reason = "SCHEDULE_CONFLICT";
        } else {
            reason = eligibilityReason;
        }
        return new CandidateSection(row.sectionId(), row.courseCode(), row.courseTitle(), row.label(),
                row.capacity(), row.remainingSeats(), reason == null, reason);
    }

    public List<Enrollment> enrollments(long studentId) {
        return mapper.listEnrollments(studentId);
    }

    // Write methods are called by the queue worker inside its claim-and-complete transaction.
    public void enroll(long studentId, long sectionId) {
        long started = System.nanoTime();
        String result = "rejected";
        try {
            if (reservationMode) enrollReserved(studentId, sectionId);
            else if ("cas".equals(strategy)) enrollByCas(studentId, sectionId);
            else enrollByLock(studentId, sectionId);
            result = "success";
        } finally {
            Timer.builder("enroll.occupy")
                    .tag("result", result)
                    .publishPercentiles(0.5, 0.95, 0.99)
                    .register(meters)
                    .record(System.nanoTime() - started, TimeUnit.NANOSECONDS);
        }
    }

    /**
     * Two-phase confirm: the seat is already held by the PENDING reservation, so this path only
     * validates the business rules and writes the enrollment. Taking the seat again here would
     * double-count it until the reservation is released.
     */
    private void enrollReserved(long studentId, long sectionId) {
        if (mapper.lockStudent(studentId) == null) {
            throw new EnrollmentProblem(HttpStatus.NOT_FOUND, "STUDENT_NOT_FOUND", "Student was not found.");
        }
        Section section = mapper.findSection(sectionId);
        if (section == null) {
            throw new EnrollmentProblem(HttpStatus.NOT_FOUND, "SECTION_NOT_FOUND", "Section was not found.");
        }
        Enrollment existing = mapper.findForCourse(studentId, section.courseId(), sectionId);
        if (existing != null) {
            if (existing.sectionId() == sectionId) {
                return;
            }
            throw new EnrollmentProblem(HttpStatus.CONFLICT, "ALREADY_ENROLLED_IN_COURSE",
                    "You are already enrolled in another section of this course.",
                    Map.of("enrolledSectionId", existing.sectionId()));
        }
        var conflict = mapper.findScheduleConflict(studentId, sectionId);
        if (conflict != null) {
            throw new EnrollmentProblem(HttpStatus.CONFLICT, "SCHEDULE_CONFLICT",
                    "This section overlaps with your current schedule.",
                    Map.of("conflictSectionId", conflict.sectionId(),
                            "conflictCourse", conflict.courseCode() + " " + conflict.courseTitle(),
                            "dayOfWeek", conflict.dayOfWeek(),
                            "periods", conflict.startPeriod() + "-" + conflict.endPeriod()));
        }
        if (mapper.selectedCount(sectionId) > section.capacity()) {
            // Guard against drift: the reservation should have kept this within capacity.
            throw full(section, mapper.selectedCount(sectionId));
        }
        eligibility.checkEnrollment(studentId, sectionId);
        mapper.insert(studentId, sectionId);
        mapper.incrementRosterVersion(studentId);
    }

    /** Strategy A: serialize on the section row, then count real rows. */
    private void enrollByLock(long studentId, long sectionId) {
        Section section = lockStudentThenSection(studentId, sectionId);
        Enrollment existing = mapper.findForCourse(studentId, section.courseId(), sectionId);
        if (existing != null) {
            if (existing.sectionId() == sectionId) {
                return;
            }
            throw new EnrollmentProblem(HttpStatus.CONFLICT, "ALREADY_ENROLLED_IN_COURSE",
                    "You are already enrolled in another section of this course.",
                    Map.of("enrolledSectionId", existing.sectionId()));
        }
        var conflict = mapper.findScheduleConflict(studentId, sectionId);
        if (conflict != null) {
            throw new EnrollmentProblem(HttpStatus.CONFLICT, "SCHEDULE_CONFLICT",
                    "This section overlaps with your current schedule.",
                    Map.of("conflictSectionId", conflict.sectionId(),
                            "conflictCourse", conflict.courseCode() + " " + conflict.courseTitle(),
                            "dayOfWeek", conflict.dayOfWeek(),
                            "periods", conflict.startPeriod() + "-" + conflict.endPeriod()));
        }
        if (mapper.countInSection(sectionId) >= section.capacity()) {
            throw full(section, mapper.countInSection(sectionId));
        }
        // The student lock serializes credit checks across different teaching-section queues.
        eligibility.checkEnrollment(studentId, sectionId);
        mapper.insert(studentId, sectionId);
        mapper.bumpSelectedCount(sectionId);
        mapper.incrementRosterVersion(studentId);
    }

    /**
     * Strategy B: the seat is taken by one atomic UPDATE. The student row is still locked,
     * because credit limits and timetable conflicts are cross-section rules a seat counter
     * cannot protect.
     */
    private void enrollByCas(long studentId, long sectionId) {
        if (mapper.lockStudent(studentId) == null) {
            throw new EnrollmentProblem(HttpStatus.NOT_FOUND, "STUDENT_NOT_FOUND", "Student was not found.");
        }
        Section section = mapper.findSection(sectionId);
        if (section == null) {
            throw new EnrollmentProblem(HttpStatus.NOT_FOUND, "SECTION_NOT_FOUND", "Section was not found.");
        }
        Enrollment existing = mapper.findForCourse(studentId, section.courseId(), sectionId);
        if (existing != null) {
            if (existing.sectionId() == sectionId) {
                return;
            }
            throw new EnrollmentProblem(HttpStatus.CONFLICT, "ALREADY_ENROLLED_IN_COURSE",
                    "You are already enrolled in another section of this course.",
                    Map.of("enrolledSectionId", existing.sectionId()));
        }
        var conflict = mapper.findScheduleConflict(studentId, sectionId);
        if (conflict != null) {
            throw new EnrollmentProblem(HttpStatus.CONFLICT, "SCHEDULE_CONFLICT",
                    "This section overlaps with your current schedule.",
                    Map.of("conflictSectionId", conflict.sectionId(),
                            "conflictCourse", conflict.courseCode() + " " + conflict.courseTitle(),
                            "dayOfWeek", conflict.dayOfWeek(),
                            "periods", conflict.startPeriod() + "-" + conflict.endPeriod()));
        }
        // Atomic allocation: 1 = this caller holds the seat, 0 = somebody else took the last one.
        if (mapper.tryOccupy(sectionId) == 0) {
            throw full(section, mapper.selectedCount(sectionId));
        }
        eligibility.checkEnrollment(studentId, sectionId);
        mapper.insert(studentId, sectionId);
        mapper.incrementRosterVersion(studentId);
    }

    public void drop(long studentId, long sectionId) {
        lockStudentThenSection(studentId, sectionId);
        if (mapper.delete(studentId, sectionId) > 0) {
            mapper.releaseSeat(sectionId); // keep selected_count aligned with enrollments
            mapper.incrementRosterVersion(studentId);
        }
    }

    /** 满额拒绝带上具体数字：学生看到的是「200 座已满」，不是一句「full」。 */
    private static EnrollmentProblem full(Section section, int selected) {
        return new EnrollmentProblem(HttpStatus.CONFLICT, "SECTION_FULL", "This section is full.",
                Map.of("capacity", section.capacity(),
                        "selected", selected,
                        "remaining", Math.max(0, section.capacity() - selected)));
    }

    private Section lockStudentThenSection(long studentId, long sectionId) {
        // Keep the same order on both write paths. The student also guards cross-section rules.
        if (mapper.lockStudent(studentId) == null) {
            throw new EnrollmentProblem(HttpStatus.NOT_FOUND, "STUDENT_NOT_FOUND", "Student was not found.");
        }
        Section section = mapper.lockSection(sectionId);
        if (section == null) {
            throw new EnrollmentProblem(HttpStatus.NOT_FOUND, "SECTION_NOT_FOUND", "Section was not found.");
        }
        return section;
    }
}
