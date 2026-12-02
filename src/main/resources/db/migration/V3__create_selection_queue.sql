CREATE TABLE selection_sequences (
    section_id BIGINT NOT NULL PRIMARY KEY,
    next_ticket BIGINT NOT NULL DEFAULT 1
) ENGINE=InnoDB;

-- No domain foreign keys here: receiving a request must not take a lock on
-- the student or section rows used by the worker. The worker revalidates both.
CREATE TABLE selection_requests (
    section_id BIGINT NOT NULL,
    ticket_no BIGINT NOT NULL,
    student_id BIGINT NOT NULL,
    request_key VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    operation VARCHAR(8) NOT NULL,
    state VARCHAR(10) NOT NULL DEFAULT 'PENDING',
    result_code VARCHAR(40),
    attempts INT NOT NULL DEFAULT 0,
    accepted_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    available_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (section_id, ticket_no),
    UNIQUE KEY uq_selection_key (section_id, student_id, request_key),
    INDEX ix_selection_heads (state, section_id, ticket_no)
) ENGINE=InnoDB;
