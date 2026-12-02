package dev.campus.enrollment.student.application;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.campus.enrollment.catalog.application.CatalogService;
import dev.campus.enrollment.catalog.dto.CatalogModels.TimetableEntry;
import dev.campus.enrollment.common.exception.EnrollmentProblem;
import dev.campus.enrollment.policy.application.EligibilityService;
import dev.campus.enrollment.policy.dto.PolicyModels.EligibilityOverview;
import dev.campus.enrollment.queue.application.SelectionQueueService;
import dev.campus.enrollment.queue.dto.RequestHistoryPage;
import dev.campus.enrollment.queue.model.SelectionTicket;
import dev.campus.enrollment.round.application.RoundService;
import dev.campus.enrollment.round.dto.RoundModels.RoundView;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class StudentDashboardService {
    public record View(long studentId, String term, long rosterVersion, String ticketVersion,
                       List<RoundView> rounds, List<TimetableEntry> timetable, RequestHistoryPage history,
                       List<SelectionTicket> pending, EligibilityOverview eligibility) {}
    public record Snapshot(View view, String etag) {}

    private final JdbcTemplate db;
    private final CatalogService catalog;
    private final SelectionQueueService queue;
    private final EligibilityService eligibility;
    private final RoundService rounds;
    private final ObjectMapper json;

    public StudentDashboardService(JdbcTemplate db, CatalogService catalog, SelectionQueueService queue,
            EligibilityService eligibility, RoundService rounds, ObjectMapper json) {
        this.db=db; this.catalog=catalog; this.queue=queue; this.eligibility=eligibility;
        this.rounds=rounds; this.json=json;
    }

    @Transactional(readOnly=true, isolation=Isolation.REPEATABLE_READ)
    public Snapshot read(long studentId, String term, List<Long> sectionIds) {
        // This first consistent read establishes the snapshot before any personal data is read.
        var versions=db.queryForList("SELECT roster_version FROM students WHERE id=?",Long.class,studentId);
        if(versions.isEmpty()) throw new EnrollmentProblem(HttpStatus.NOT_FOUND,"STUDENT_NOT_FOUND","学生不存在");
        var candidates=sectionIds.stream().distinct().sorted().toList();
        var timetable=catalog.timetable(studentId);
        var history=queue.history(studentId,Long.MAX_VALUE,50,false);
        var pending=queue.pending(studentId);
        long latestTicketId=history.items().isEmpty()?0:history.items().get(0).id();
        long pendingAttempts=pending.stream().mapToLong(SelectionTicket::attempts).sum();
        // Ticket IDs only increase, terminal states never reopen, and retry attempts increase.
        // This tuple observes admissions, completions and retries without reserializing a potentially
        // large receipt list or adding a student-row write to sequence-first admission.
        String ticketVersion=latestTicketId+"-"+pending.size()+"-"+pendingAttempts;
        var roundViews=rounds.roundsSnapshot();
        var eligibilityView=eligibility.overview(studentId,candidates);
        var view=new View(studentId,term,versions.get(0),ticketVersion,roundViews,
                timetable,history,List.copyOf(pending),eligibilityView);
        // Profile, credit rules, round phases and candidate scope can change without a roster write.
        // Hash their bounded view; roster and ticket data have explicit transaction-safe versions.
        String etag="W/\"student-"+studentId+"-term-"+digest(term).substring(0,16)
                +"-roster-"+versions.get(0)+"-ticket-"+ticketVersion
                +"-view-"+digest(List.of(roundViews,timetable,eligibilityView,candidates))+"\"";
        return new Snapshot(view,etag);
    }

    private String digest(Object value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(value)));
        } catch (JsonProcessingException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("Cannot version the student dashboard",e);
        }
    }
}
