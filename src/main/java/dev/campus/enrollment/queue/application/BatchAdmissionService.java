package dev.campus.enrollment.queue.application;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import dev.campus.enrollment.common.exception.EnrollmentProblem;
import dev.campus.enrollment.queue.dto.AdmissionCommand;
import dev.campus.enrollment.queue.infrastructure.persistence.SelectionQueueMapper;
import dev.campus.enrollment.queue.model.SelectionOperation;
import dev.campus.enrollment.queue.model.SelectionState;
import dev.campus.enrollment.queue.model.SelectionTicket;
import dev.campus.enrollment.round.application.RoundService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** One section, one durable transaction; results leave this proxy only after commit. */
@Service
public class BatchAdmissionService {
    public record Outcome(SelectionTicket ticket, EnrollmentProblem error) {}
    private record Key(long studentId, String value) {}
    private record Insert(AdmissionCommand command, long ticketNo, long roundId) {}
    private final JdbcTemplate db;
    private final SelectionQueueMapper queue;
    private final RoundService rounds;
    private final int maxPending;
    private final boolean twoPhase;
    private final int reservationMinutes;
    private final dev.campus.enrollment.enrollment.infrastructure.persistence.EnrollmentMapper seats;

    public BatchAdmissionService(JdbcTemplate db, SelectionQueueMapper queue, RoundService rounds,
            dev.campus.enrollment.enrollment.infrastructure.persistence.EnrollmentMapper seats,
            @Value("${enrollment.queue.max-pending-per-section:1000}") int maxPending,
            @Value("${enrollment.admission.two-phase:false}") boolean twoPhase,
            @Value("${enrollment.admission.reservation-minutes:15}") int reservationMinutes) {
        if (maxPending < 1) throw new IllegalArgumentException("Queue capacity must be positive");
        this.db=db;this.queue=queue;this.rounds=rounds;this.seats=seats;
        this.maxPending=maxPending;this.twoPhase=twoPhase;this.reservationMinutes=reservationMinutes;
    }

    @Transactional(isolation=Isolation.READ_COMMITTED)
    public List<Outcome> submit(long sectionId, List<AdmissionCommand> commands) {
        if(commands.isEmpty()) return List.of();
        if(commands.size()>512 || commands.stream().anyMatch(c->c.sectionId()!=sectionId))
            throw new IllegalArgumentException("A batch must contain at most 512 commands for one section");
        commands.forEach(c->SelectionQueueService.validateKey(c.key()));
        var unique=new LinkedHashMap<Key,AdmissionCommand>();
        commands.forEach(c->unique.putIfAbsent(key(c),c));
        Map<Key,SelectionTicket> existing=find(sectionId,unique.values().stream().toList());
        if(existing.size()==unique.size()) return outcomes(commands,existing,Map.of());
        var errors=new HashMap<Key,EnrollmentProblem>();
        var candidates=unique.values().stream().filter(c->!existing.containsKey(key(c))).toList();
        String in=candidates.stream().map(c->"?").collect(Collectors.joining(","));
        var students=new HashSet<>(db.queryForList("SELECT id FROM students WHERE id IN ("+in+")",
                Long.class,candidates.stream().map(AdmissionCommand::studentId).toArray()));
        for(var c:candidates) if(!students.contains(c.studentId()))
            errors.put(key(c),problem(HttpStatus.NOT_FOUND,"STUDENT_NOT_FOUND","Student was not found."));
        if(!queue.sectionExists(sectionId)) {
            for(var c:candidates) errors.putIfAbsent(key(c),problem(HttpStatus.NOT_FOUND,"SECTION_NOT_FOUND","Section was not found."));
            return outcomes(commands,existing,errors);
        }
        var windows=new EnumMap<SelectionOperation,RoundService.AdmissionWindow>(SelectionOperation.class);
        for(var operation:SelectionOperation.values()) {
            var matching=candidates.stream().filter(c->c.operation()==operation && !errors.containsKey(key(c))).toList();
            if(matching.isEmpty()) continue;
            try {windows.put(operation,rounds.admissionWindow(sectionId,operation));}
            catch(EnrollmentProblem e) {matching.forEach(c->errors.put(key(c),e));}
        }
        if(errors.size()==candidates.size()) {
            existing.putAll(find(sectionId,unique.values().stream().toList()));
            return outcomes(commands,existing,errors);
        }
        queue.lockSequence(sectionId);
        // A different instance may have committed the same keys while this batch waited.
        existing.putAll(find(sectionId,unique.values().stream().toList()));
        var state=queue.admissionState(sectionId);
        // A lock wait can cross the round's clock deadline even while configuration is frozen.
        // Replays still win; a new receipt must be within the window when it is issued.
        for(var operation:SelectionOperation.values()) {
            var matching=candidates.stream().filter(c->c.operation()==operation && !existing.containsKey(key(c)) && !errors.containsKey(key(c))).toList();
            if(matching.isEmpty())continue;
            if(!state.observedAt().isBefore(windows.get(operation).closesAt()))
                matching.forEach(c->errors.put(key(c),problem(HttpStatus.CONFLICT,"ROUND_CLOSED","当前不在该教学班的选退课受理时间内")));
        }
        long next=state.nextTicket();
        int available=Math.max(0,maxPending-state.pendingCount());
        var inserts=new ArrayList<Insert>();
        for(var c:candidates) {
            if(existing.containsKey(key(c)) || errors.containsKey(key(c))) continue;
            if(inserts.size()>=available) { errors.put(key(c),problem(HttpStatus.SERVICE_UNAVAILABLE,
                    "SELECTION_QUEUE_FULL","该教学班队列已满，请稍后用原请求键重试")); continue; }
            // Two-phase: the seat is taken at admission time, so a timeout later has something
            // concrete to release. Failure here is a business refusal, not a queue problem.
            if(twoPhase && seats.tryOccupy(sectionId)!=1) {
                errors.put(key(c),problem(HttpStatus.CONFLICT,"SECTION_FULL","该教学班已满，未能预占名额"));
                continue;
            }
            inserts.add(new Insert(c,next+inserts.size(),windows.get(c.operation()).roundId()));
        }
        if(!inserts.isEmpty()) {
            var expiresAt=twoPhase
                    ? new java.sql.Timestamp(System.currentTimeMillis()+reservationMinutes*60_000L)
                    : null;
            var values=new ArrayList<Object>();
            for(var insert:inserts) {
                var c=insert.command();
                values.add(sectionId);values.add(insert.ticketNo());values.add(c.studentId());
                values.add(c.key());values.add(c.operation().name());values.add(insert.roundId());
                values.add(expiresAt);
            }
            db.update("INSERT INTO selection_requests(section_id,ticket_no,student_id,request_key,operation,round_id,expires_at) VALUES "
                    + inserts.stream().map(i->"(?,?,?,?,?,?,?)").collect(Collectors.joining(",")),values.toArray());
            db.update("UPDATE selection_sequences SET next_ticket=next_ticket+?,pending_count=pending_count+? WHERE section_id=?",
                    inserts.size(),inserts.size(),sectionId);
            existing.putAll(find(sectionId,inserts.stream().map(Insert::command).toList()));
        }
        return outcomes(commands,existing,errors);
    }

    private Map<Key,SelectionTicket> find(long sectionId,List<AdmissionCommand> commands) {
        var parameters=new ArrayList<Object>();parameters.add(sectionId);
        for(var c:commands){parameters.add(c.studentId());parameters.add(c.key());}
        var found=new HashMap<Key,SelectionTicket>();
        db.query("SELECT * FROM selection_requests WHERE section_id=? AND (student_id,request_key) IN ("
                + commands.stream().map(c->"(?,?)").collect(Collectors.joining(","))+")",rs->{
            var ticket=new SelectionTicket(rs.getLong("section_id"),rs.getLong("ticket_no"),rs.getLong("student_id"),
                    SelectionOperation.valueOf(rs.getString("operation")),SelectionState.valueOf(rs.getString("state")),
                    rs.getString("result_code"),rs.getString("result_detail"),rs.getInt("attempts"),rs.getLong("id"),
                    rs.getObject("round_id",Long.class),rs.getTimestamp("accepted_at").toInstant());
            found.put(new Key(ticket.studentId(),rs.getString("request_key")),ticket);
        },parameters.toArray());
        return found;
    }

    private static List<Outcome> outcomes(List<AdmissionCommand> commands,Map<Key,SelectionTicket> tickets,
            Map<Key,EnrollmentProblem> errors) {
        return commands.stream().map(c->{
            var ticket=tickets.get(key(c));
            if(ticket!=null) {
                try{return new Outcome(SelectionQueueService.replay(ticket,c.operation()),null);}
                catch(EnrollmentProblem e){return new Outcome(null,e);}
            }
            var error=errors.get(key(c));
            if(error==null) throw new IllegalStateException("Admission batch lost an outcome");
            return new Outcome(null,error);
        }).toList();
    }
    private static Key key(AdmissionCommand c){return new Key(c.studentId(),c.key());}
    private static EnrollmentProblem problem(HttpStatus status,String code,String message){return new EnrollmentProblem(status,code,message);}
}
