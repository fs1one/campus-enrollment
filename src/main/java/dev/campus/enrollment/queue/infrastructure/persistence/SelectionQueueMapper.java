package dev.campus.enrollment.queue.infrastructure.persistence;

import java.util.List;
import dev.campus.enrollment.queue.model.QueueHead;
import dev.campus.enrollment.queue.model.SelectionOperation;
import dev.campus.enrollment.queue.model.SelectionState;
import dev.campus.enrollment.queue.model.SelectionTicket;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface SelectionQueueMapper {
    record AdmissionState(long nextTicket,int pendingCount,java.time.Instant observedAt) {}

    @Select("SELECT next_ticket AS nextTicket,pending_count AS pendingCount,CURRENT_TIMESTAMP(6) AS observedAt FROM selection_sequences WHERE section_id=#{sectionId}")
    AdmissionState admissionState(@Param("sectionId") long sectionId);

    String TICKET_COLUMNS = "section_id AS sectionId, ticket_no AS ticketNo, student_id AS studentId, "
            + "operation, state, result_code AS resultCode, result_detail AS resultDetail, attempts, id, "
            + "round_id AS roundId, accepted_at AS acceptedAt";

    // The no-op duplicate update acquires an exclusive lock on the per-section counter.
    @Insert("""
            INSERT INTO selection_sequences (section_id) VALUES (#{sectionId})
            ON DUPLICATE KEY UPDATE next_ticket = selection_sequences.next_ticket
            """)
    void lockSequence(@Param("sectionId") long sectionId);

    @Select("SELECT next_ticket FROM selection_sequences WHERE section_id = #{sectionId}")
    long nextTicket(@Param("sectionId") long sectionId);

    @Update("UPDATE selection_sequences SET next_ticket = next_ticket + 1, pending_count=pending_count+1 WHERE section_id = #{sectionId}")
    void advanceSequence(@Param("sectionId") long sectionId);

    @Select("SELECT EXISTS (SELECT 1 FROM sections WHERE id = #{sectionId})")
    boolean sectionExists(@Param("sectionId") long sectionId);

    @Select("SELECT " + TICKET_COLUMNS + " FROM selection_requests"
            + " WHERE section_id = #{sectionId} AND student_id = #{studentId} AND request_key = #{key}")
    SelectionTicket findByKey(@Param("sectionId") long sectionId, @Param("studentId") long studentId,
                     @Param("key") String key);

    @Select("SELECT " + TICKET_COLUMNS + " FROM selection_requests"
            + " WHERE section_id = #{sectionId} AND ticket_no = #{ticketNo} AND student_id = #{studentId}")
    SelectionTicket findForStudent(@Param("sectionId") long sectionId, @Param("ticketNo") long ticketNo,
                          @Param("studentId") long studentId);

    @Select("SELECT pending_count FROM selection_sequences WHERE section_id = #{sectionId}")
    int pendingCount(@Param("sectionId") long sectionId);

    @Insert("""
            INSERT INTO selection_requests (section_id, ticket_no, student_id, request_key, operation, round_id)
            VALUES (#{sectionId}, #{ticketNo}, #{studentId}, #{key}, #{operation}, #{roundId})
            """)
    void insert(@Param("sectionId") long sectionId, @Param("ticketNo") long ticketNo,
                @Param("studentId") long studentId, @Param("key") String key,
                @Param("operation") SelectionOperation operation, @Param("roundId") long roundId);

    @Select("<script>SELECT " + TICKET_COLUMNS + " FROM selection_requests WHERE student_id=#{studentId}"
            + " AND id &lt; #{before} <if test='pending'> AND state='PENDING'</if> ORDER BY id DESC LIMIT #{limit}</script>")
    List<SelectionTicket> history(@Param("studentId") long studentId, @Param("before") long before,
                         @Param("limit") int limit, @Param("pending") boolean pending);

    @Select("SELECT " + TICKET_COLUMNS + " FROM selection_requests "
            + "WHERE student_id=#{studentId} AND state='PENDING' ORDER BY id DESC")
    List<SelectionTicket> pendingForStudent(@Param("studentId") long studentId);

    @Select("<script>SELECT " + TICKET_COLUMNS + " FROM selection_requests WHERE student_id=#{studentId} AND id IN "
            + "<foreach collection='ids' item='id' open='(' separator=',' close=')'>#{id}</foreach> ORDER BY id DESC</script>")
    List<SelectionTicket> statuses(@Param("studentId") long studentId, @Param("ids") List<Long> ids);

    @Select("""
            SELECT q.section_id AS sectionId, q.ticket_no AS ticketNo
            FROM selection_sequences seq JOIN selection_requests q
              ON q.section_id=seq.section_id AND q.ticket_no=seq.head_ticket
            WHERE seq.section_id=#{sectionId} AND seq.pending_count>0 AND q.state='PENDING'
            """)
    QueueHead nextHead(@Param("sectionId") long sectionId);

    @Select("""
            SELECT q.section_id AS sectionId, q.ticket_no AS ticketNo
            FROM selection_sequences seq JOIN selection_requests q
              ON q.section_id=seq.section_id AND q.ticket_no=seq.head_ticket
            WHERE seq.pending_count>0 AND q.state='PENDING' AND q.available_at <= CURRENT_TIMESTAMP(6)
            ORDER BY q.accepted_at, q.section_id
            LIMIT 64
            """)
    List<QueueHead> readyHeads();

    // Only claim the exact head found by readyHeads. Never select the next unlocked ticket here.
    @Select("SELECT " + TICKET_COLUMNS + " FROM selection_requests"
            + " WHERE section_id = #{sectionId} AND ticket_no = #{ticketNo}"
            + " AND state = 'PENDING' AND available_at <= CURRENT_TIMESTAMP(6) FOR UPDATE SKIP LOCKED")
    SelectionTicket claim(QueueHead head);

    /**
     * Parallel mode: claim the oldest processable ticket of a section, not strictly the head.
     * Several workers may run one section at once; SKIP LOCKED keeps them off each other's rows.
     * Strict FIFO is traded for throughput whenever section-parallelism &gt; 1.
     */
    @Select("SELECT " + TICKET_COLUMNS + " FROM selection_requests"
            + " WHERE section_id = #{sectionId} AND state = 'PENDING'"
            + " AND available_at <= CURRENT_TIMESTAMP(6) "
            + " ORDER BY ticket_no LIMIT 1 FOR UPDATE SKIP LOCKED")
    SelectionTicket claimAnyPending(@Param("sectionId") long sectionId);

    /**
     * Parallel-mode head advance.
     * <p>
     * The head must never leap over a ticket that is still PENDING. An earlier version only looked
     * at {@code ticket_no > head_ticket} and fell back to {@code next_ticket} when the subquery saw
     * nothing, which under concurrent commits could park the head past tickets that were still in
     * flight — those tickets then had no head to point at and never got claimed.
     * <p>
     * Now the minimum is taken over <em>all</em> PENDING tickets of the section (not only those
     * above the head), and {@code GREATEST} keeps the head monotonic.
     */
    @Update("""
            UPDATE selection_sequences seq
               SET head_ticket = COALESCE(
                     (SELECT MIN(q.ticket_no) FROM selection_requests q
                       WHERE q.section_id = seq.section_id AND q.state = 'PENDING'),
                     seq.next_ticket),
                   pending_count = pending_count - 1
             WHERE seq.section_id = #{sectionId} AND seq.pending_count > 0
            """)
    int advanceHeadAfterComplete(@Param("sectionId") long sectionId);

    /** Current head ticket of a section, used to anchor the first windowed segment. */
    @Select("SELECT head_ticket FROM selection_sequences WHERE section_id = #{sectionId}")
    Long headTicket(@Param("sectionId") long sectionId);

    /**
     * Windowed claim: only tickets inside [from, to) may be taken, so a later segment can never
     * overtake an earlier one. Inside the window workers still run in parallel.
     */
    @Select("SELECT " + TICKET_COLUMNS + " FROM selection_requests"
            + " WHERE section_id = #{sectionId} AND state = 'PENDING'"
            + " AND available_at <= CURRENT_TIMESTAMP(6)"
            + " AND ticket_no >= #{from} AND ticket_no < #{to}"
            + " ORDER BY ticket_no LIMIT 1 FOR UPDATE SKIP LOCKED")
    SelectionTicket claimInWindow(@Param("sectionId") long sectionId, @Param("from") long from,
            @Param("to") long to);

    /** Number of tickets still PENDING inside the window; 0 means the segment is complete. */
    @Select("SELECT COUNT(*) FROM selection_requests"
            + " WHERE section_id = #{sectionId} AND state = 'PENDING'"
            + " AND ticket_no >= #{from} AND ticket_no < #{to}")
    int pendingInWindow(@Param("sectionId") long sectionId, @Param("from") long from,
            @Param("to") long to);

    /**
     * Idempotent reservation expiry. Only a ticket that is still PENDING and past its deadline
     * may transition; the caller releases the seat only when this returns 1, so a concurrent
     * confirm and a concurrent sweep can never release the same seat twice.
     */
    @Update("""
            UPDATE selection_requests
               SET state = 'EXPIRED', result_code = 'RESERVATION_EXPIRED',
                   completed_at = CURRENT_TIMESTAMP(6), attempts = attempts + 1
             WHERE section_id = #{sectionId} AND ticket_no = #{ticketNo}
               AND state = 'PENDING' AND expires_at IS NOT NULL AND expires_at <= CURRENT_TIMESTAMP(6)
            """)
    int expireIfPending(@Param("sectionId") long sectionId, @Param("ticketNo") long ticketNo);

    /** Tickets whose reservation deadline has passed, oldest first. */
    @Select("""
            SELECT section_id AS sectionId, ticket_no AS ticketNo
            FROM selection_requests
            WHERE state = 'PENDING' AND expires_at IS NOT NULL AND expires_at <= CURRENT_TIMESTAMP(6)
            ORDER BY expires_at
            LIMIT #{limit}
            """)
    List<QueueHead> dueReservations(@Param("limit") int limit);

    @Update("""
            UPDATE selection_requests SET state = #{state}, result_code = #{code}, result_detail = #{detail},
                attempts = attempts + 1,
                completed_at = CURRENT_TIMESTAMP(6)
            WHERE section_id = #{ticket.sectionId} AND ticket_no = #{ticket.ticketNo} AND state='PENDING'
            """)
    int complete(@Param("ticket") SelectionTicket ticket, @Param("state") SelectionState state,
            @Param("code") String code, @Param("detail") String detail);

    @Update("UPDATE selection_sequences SET head_ticket=head_ticket+1,pending_count=pending_count-1 "
            + "WHERE section_id=#{ticket.sectionId} AND head_ticket=#{ticket.ticketNo} AND pending_count>0")
    int advanceHead(@Param("ticket") SelectionTicket ticket);

    @Update("""
            UPDATE selection_requests
            SET attempts = attempts + 1, available_at = TIMESTAMPADD(SECOND, #{delaySeconds}, CURRENT_TIMESTAMP(6))
            WHERE section_id = #{ticket.sectionId} AND ticket_no = #{ticket.ticketNo}
            """)
    void defer(@Param("ticket") SelectionTicket ticket, @Param("delaySeconds") int delaySeconds);
}
