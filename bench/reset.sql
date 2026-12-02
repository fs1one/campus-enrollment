-- 每组压测前重置 999 班的状态（保留账号与学生）
DELETE FROM enrollments WHERE section_id = 999;
DELETE FROM selection_requests WHERE section_id = 999;
UPDATE selection_sequences SET next_ticket = 1, head_ticket = 1, pending_count = 0 WHERE section_id = 999;
UPDATE sections SET capacity = 200, selected_count = 0 WHERE id = 999;
