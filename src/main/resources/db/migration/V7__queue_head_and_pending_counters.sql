ALTER TABLE selection_sequences
    ADD head_ticket BIGINT NOT NULL DEFAULT 1,
    ADD pending_count INT NOT NULL DEFAULT 0;

-- Backfill existing queues before any application instance uses the new counters.
UPDATE selection_sequences seq LEFT JOIN (
    SELECT section_id, MIN(ticket_no) AS head_ticket, COUNT(*) AS pending_count
    FROM selection_requests WHERE state='PENDING' GROUP BY section_id
) pending ON pending.section_id=seq.section_id
SET seq.head_ticket=COALESCE(pending.head_ticket,seq.next_ticket),
    seq.pending_count=COALESCE(pending.pending_count,0);

ALTER TABLE selection_sequences
    ADD CONSTRAINT ck_queue_pending_count CHECK (pending_count >= 0),
    ADD CONSTRAINT ck_queue_head CHECK (head_ticket >= 1 AND head_ticket <= next_ticket),
    ADD INDEX ix_sequence_pending (pending_count,section_id);
