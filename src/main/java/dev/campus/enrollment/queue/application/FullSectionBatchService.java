package dev.campus.enrollment.queue.application;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.stream.Collectors;

import dev.campus.enrollment.enrollment.infrastructure.persistence.EnrollmentMapper;
import dev.campus.enrollment.queue.infrastructure.persistence.SelectionQueueMapper;
import dev.campus.enrollment.queue.model.QueueHead;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** Finalizes only a consecutive ENROLL prefix of a full section. A DROP is a hard boundary.
 * Student rows are locked in ascending order before the section, preserving cross-section checks.
 * No enrollment is created/deleted here. Every outcome and the head advance commit together.
 */
@Service
public class FullSectionBatchService {
    private record Entry(long ticket,long student,String operation,boolean ready) {}
    private record Decision(long student,Long existingSection,boolean conflict) {}
    private final JdbcTemplate db;
    private final SelectionQueueMapper queue;
    private final EnrollmentMapper enrollment;
    private final int batchSize;
    private final MeterRegistry metrics;

    public FullSectionBatchService(JdbcTemplate db,SelectionQueueMapper queue,EnrollmentMapper enrollment,
            @Value("${enrollment.queue.full-section-batch-size:128}") int batchSize,MeterRegistry metrics) {
        if(batchSize<1 || batchSize>512)throw new IllegalArgumentException("Invalid full-section batch size");
        this.db=db;this.queue=queue;this.enrollment=enrollment;this.batchSize=batchSize;this.metrics=metrics;
    }

    @Transactional(isolation=Isolation.READ_COMMITTED)
    public int process(QueueHead head) {
        var claimed=queue.claim(head);
        if(claimed==null || !claimed.operation().name().equals("ENROLL"))return 0;
        var rows=db.query("""
                SELECT ticket_no,student_id,operation,available_at<=CURRENT_TIMESTAMP(6) ready
                FROM selection_requests WHERE section_id=? AND ticket_no>=? AND state='PENDING'
                ORDER BY ticket_no LIMIT ? FOR UPDATE NOWAIT
                """,(rs,n)->new Entry(rs.getLong(1),rs.getLong(2),rs.getString(3),rs.getBoolean(4)),
                head.sectionId(),head.ticketNo(),batchSize);
        var prefix=new ArrayList<Entry>();
        for(var row:rows) {
            if(!row.operation().equals("ENROLL") || !row.ready() || row.ticket()!=head.ticketNo()+prefix.size())break;
            prefix.add(row);
        }
        if(prefix.size()<2)return 0;
        var studentIds=prefix.stream().map(Entry::student).distinct().sorted().toList();
        String in=studentIds.stream().map(i->"?").collect(Collectors.joining(","));
        var locked=db.queryForList("SELECT id FROM students WHERE id IN ("+in+") ORDER BY id FOR UPDATE NOWAIT",Long.class,studentIds.toArray());
        if(locked.size()!=studentIds.size())return 0; // Let the ordinary path report missing students.
        var section=enrollment.lockSection(head.sectionId());
        if(section==null || enrollment.countInSection(head.sectionId())<section.capacity())return 0;
        var parameters=new ArrayList<Object>();parameters.add(head.sectionId());parameters.addAll(studentIds);
        var decisions=db.query("""
                SELECT student.id,
                  (SELECT e.section_id FROM enrollments e JOIN sections own ON own.id=e.section_id
                   WHERE e.student_id=student.id AND own.course_id=target.course_id AND own.term_code=target.term_code LIMIT 1) existing_section,
                  EXISTS(SELECT 1 FROM enrollments e
                    JOIN sections own ON own.id=e.section_id
                    JOIN section_meetings a ON a.section_id=e.section_id
                    JOIN section_meetings b ON b.section_id=target.id
                    WHERE e.student_id=student.id AND own.term_code=target.term_code AND a.day_of_week=b.day_of_week
                      AND a.start_period<b.end_period AND a.end_period>b.start_period) conflict
                FROM students student JOIN sections target ON target.id=? WHERE student.id IN (
                """+in+")",(rs,n)->new Decision(rs.getLong(1),rs.getObject(2,Long.class),rs.getBoolean(3)),parameters.toArray())
                .stream().collect(Collectors.toMap(Decision::student,Function.identity()));
        var values=new ArrayList<Object>();
        var states=new StringBuilder("CASE ticket_no ");var codes=new StringBuilder("CASE ticket_no ");
        for(var row:prefix) {
            var decision=decisions.get(row.student());
            boolean own=decision.existingSection()!=null && decision.existingSection()==head.sectionId();
            states.append("WHEN ? THEN ? ");values.add(row.ticket());values.add(own?"SUCCEEDED":"REJECTED");
            codes.append("WHEN ? THEN ? ");
        }
        states.append("END");codes.append("END");
        for(var row:prefix) {
            var decision=decisions.get(row.student());values.add(row.ticket());
            values.add(decision.existingSection()!=null?(decision.existingSection()==head.sectionId()?"ENROLLED":"ALREADY_ENROLLED_IN_COURSE")
                    :decision.conflict()?"SCHEDULE_CONFLICT":"SECTION_FULL");
        }
        long last=head.ticketNo()+prefix.size()-1;
        values.add(head.sectionId());values.add(head.ticketNo());values.add(last);
        int updated=db.update("UPDATE selection_requests SET state="+states+",result_code="+codes
                +",attempts=attempts+1,completed_at=CURRENT_TIMESTAMP(6) WHERE section_id=? AND ticket_no BETWEEN ? AND ? AND state='PENDING'",values.toArray());
        int advanced=db.update("UPDATE selection_sequences SET head_ticket=head_ticket+?,pending_count=pending_count-? "
                +"WHERE section_id=? AND head_ticket=? AND pending_count>=?",prefix.size(),prefix.size(),head.sectionId(),head.ticketNo(),prefix.size());
        if(updated!=prefix.size() || advanced!=1)throw new IllegalStateException("Full-section batch invariant violated");
        metrics.summary("enrollment.queue.full.batch.size").record(prefix.size());
        return prefix.size();
    }
}
