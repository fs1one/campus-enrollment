-- 规模场景重置：500 个班的选课与队列清空
DELETE FROM enrollments WHERE section_id BETWEEN 2001 AND 2500;
DELETE FROM selection_requests WHERE section_id BETWEEN 2001 AND 2500;
DELETE FROM selection_sequences WHERE section_id BETWEEN 2001 AND 2500;
UPDATE sections
   SET capacity = CASE WHEN id <= 2050 THEN 50 WHEN id <= 2350 THEN 200 ELSE 500 END,
       selected_count = 0
 WHERE id BETWEEN 2001 AND 2500;

SELECT COUNT(*) AS sections_ready FROM sections WHERE id BETWEEN 2001 AND 2500 AND selected_count = 0;
