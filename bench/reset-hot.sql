-- 热点成功场景：单班容量放大到 1000，1000 个请求全部应成功
DELETE FROM enrollments WHERE section_id = 999;
DELETE FROM selection_requests WHERE section_id = 999;
UPDATE selection_sequences SET next_ticket = 1, head_ticket = 1, pending_count = 0 WHERE section_id = 999;
UPDATE sections SET capacity = 1000, selected_count = 0 WHERE id = 999;
SELECT id, capacity, selected_count FROM sections WHERE id = 999;
