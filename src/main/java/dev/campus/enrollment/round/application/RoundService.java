package dev.campus.enrollment.round.application;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;

import dev.campus.enrollment.audit.application.AuditService;
import dev.campus.enrollment.common.configuration.EnrollmentConfigurationLock;
import dev.campus.enrollment.common.exception.EnrollmentProblem;
import dev.campus.enrollment.common.persistence.JdbcInsert;
import dev.campus.enrollment.queue.model.SelectionOperation;
import dev.campus.enrollment.round.dto.RoundModels.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RoundService {
    private final JdbcTemplate db;
    private final JdbcInsert inserts;
    private final EnrollmentConfigurationLock configuration;
    private final AuditService audit;

    public RoundService(JdbcTemplate db, JdbcInsert inserts,
            EnrollmentConfigurationLock configuration, AuditService audit) {
        this.db = db;
        this.inserts = inserts;
        this.configuration = configuration;
        this.audit = audit;
    }

    @org.springframework.cache.annotation.Cacheable(cacheNames="rounds",sync=true)
    public List<RoundView> rounds() {
        return roundsSnapshot();
    }

    // Combined personal reads must join their database snapshot, without the display TTL cache.
    public List<RoundView> roundsSnapshot() {
        return db.query("""
                SELECT *, CASE WHEN NOT enabled THEN 'DISABLED'
                  WHEN CURRENT_TIMESTAMP(6) < starts_at THEN 'UPCOMING'
                  WHEN CURRENT_TIMESTAMP(6) < ends_at THEN 'ENROLLMENT'
                  WHEN CURRENT_TIMESTAMP(6) < drop_until THEN 'DROP_ONLY' ELSE 'CLOSED' END phase
                FROM selection_rounds
                ORDER BY (enabled=TRUE AND CURRENT_TIMESTAMP(6)>=starts_at AND CURRENT_TIMESTAMP(6)<drop_until) DESC,
                  starts_at DESC, id DESC LIMIT 100
                """, (rs, n) -> new RoundView(rs.getLong("id"), rs.getString("name"), rs.getString("term_code"),
                rs.getTimestamp("starts_at").toInstant(), rs.getTimestamp("ends_at").toInstant(),
                rs.getTimestamp("drop_until").toInstant(), rs.getBoolean("enabled"), rs.getString("phase")));
    }

    // Held until ticket commit: configuration edits cannot invalidate admission halfway through.
    public long admit(long sectionId, SelectionOperation operation) {
        return admissionWindow(sectionId,operation).roundId();
    }

    public record AdmissionWindow(long roundId,Instant closesAt) {}

    public AdmissionWindow admissionWindow(long sectionId,SelectionOperation operation) {
        configuration.forAdmission();
        String end = operation == SelectionOperation.ENROLL ? "r.ends_at" : "r.drop_until";
        var rounds = db.query("SELECT r.id,"+end+" closes_at FROM selection_rounds r JOIN sections s ON s.term_code=r.term_code "
                + "WHERE s.id=? AND r.enabled=TRUE AND CURRENT_TIMESTAMP(6) >= r.starts_at "
                + "AND CURRENT_TIMESTAMP(6) < " + end + " ORDER BY r.id LIMIT 1",
                (rs,n)->new AdmissionWindow(rs.getLong("id"),rs.getTimestamp("closes_at").toInstant()),sectionId);
        if (rounds.isEmpty()) throw problem("ROUND_CLOSED", "当前不在该教学班的选退课受理时间内");
        return rounds.get(0);
    }

    @Transactional public long createRound(RoundInput input,String actor) {
        if (!input.startsAt().isBefore(input.endsAt()) || input.endsAt().isAfter(input.dropUntil()))
            throw problem("INVALID_ROUND_TIMES","选课开始时间须早于选课截止时间，退课截止时间不得更早");
        configuration.forUpdate();
        if (input.enabled()) checkOverlap(0,input.termCode(),input.startsAt(),input.dropUntil());
        long id = inserts.insert("INSERT INTO selection_rounds(name,term_code,starts_at,ends_at,drop_until,enabled) VALUES(?,?,?,?,?,?)",
                input.name().trim(),input.termCode(),Timestamp.from(input.startsAt()),Timestamp.from(input.endsAt()),
                Timestamp.from(input.dropUntil()),input.enabled());
        audit.record(actor,"CREATE_ROUND","round="+id+" term="+input.termCode());
        return id;
    }

    @Transactional public void enableRound(long id,boolean enabled,String actor) {
        configuration.forUpdate();
        record RoundTimes(String termCode,Instant startsAt,Instant dropUntil) {}
        // A bounded display list must never decide whether an existing round can be managed.
        var round = db.query("SELECT term_code,starts_at,drop_until FROM selection_rounds WHERE id=?",
                (rs,n)->new RoundTimes(rs.getString("term_code"),rs.getTimestamp("starts_at").toInstant(),
                        rs.getTimestamp("drop_until").toInstant()),id).stream().findFirst()
                .orElseThrow(() -> new EnrollmentProblem(HttpStatus.NOT_FOUND,"ROUND_NOT_FOUND","轮次不存在"));
        if(enabled) checkOverlap(id,round.termCode(),round.startsAt(),round.dropUntil());
        db.update("UPDATE selection_rounds SET enabled=? WHERE id=?",enabled,id);
        audit.record(actor,enabled?"ENABLE_ROUND":"DISABLE_ROUND","round="+id);
    }

    private void checkOverlap(long id,String term,Instant start,Instant end) {
        if (db.queryForObject("SELECT COUNT(*) FROM selection_rounds WHERE id<>? AND term_code=? AND enabled=TRUE "
                + "AND starts_at < ? AND drop_until > ?",Long.class,id,term,Timestamp.from(end),Timestamp.from(start))>0)
            throw problem("ROUND_OVERLAP","该学期已有时间重叠的启用轮次");
    }

    private static EnrollmentProblem problem(String code, String message) {
        return new EnrollmentProblem(HttpStatus.CONFLICT, code, message);
    }
}
