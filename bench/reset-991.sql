DELETE FROM enrollments WHERE section_id=991;
DELETE FROM selection_requests WHERE section_id=991;
UPDATE selection_sequences SET next_ticket=1, head_ticket=1, pending_count=0 WHERE section_id=991;
UPDATE sections SET capacity=200, selected_count=0 WHERE id=991;
