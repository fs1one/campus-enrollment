DELETE FROM enrollments WHERE section_id BETWEEN 991 AND 1000;
DELETE FROM selection_requests WHERE section_id BETWEEN 991 AND 1000;
UPDATE selection_sequences SET next_ticket=1, head_ticket=1, pending_count=0 WHERE section_id BETWEEN 991 AND 1000;
UPDATE sections SET capacity=200, selected_count=0 WHERE id BETWEEN 991 AND 1000;
