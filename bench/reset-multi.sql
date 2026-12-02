-- 多班场景重置：清空 991–1000 的选课与队列，恢复容量 100
DELETE e FROM enrollments e WHERE e.section_id BETWEEN 991 AND 1000;
DELETE FROM selection_requests WHERE section_id BETWEEN 991 AND 1000;
UPDATE selection_sequences SET next_ticket = 1, head_ticket = 1, pending_count = 0 WHERE section_id BETWEEN 991 AND 1000;
UPDATE sections SET capacity = 100, selected_count = 0 WHERE id BETWEEN 991 AND 1000;
SELECT COUNT(*) AS sections_ready FROM sections WHERE id BETWEEN 991 AND 1000 AND selected_count = 0;
