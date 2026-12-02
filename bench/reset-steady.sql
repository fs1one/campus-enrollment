-- 稳态梯度场景：10 个教学班，容量各 1000（合计 10000 个名额），学生池 10000
DELETE FROM enrollments WHERE section_id BETWEEN 991 AND 1000;
DELETE FROM selection_requests WHERE section_id BETWEEN 991 AND 1000;
UPDATE selection_sequences SET next_ticket = 1, head_ticket = 1, pending_count = 0 WHERE section_id BETWEEN 991 AND 1000;
UPDATE sections SET capacity = 1000, selected_count = 0 WHERE id BETWEEN 991 AND 1000;
SELECT COUNT(*) AS sections_ready FROM sections WHERE id BETWEEN 991 AND 1000 AND capacity = 1000;
