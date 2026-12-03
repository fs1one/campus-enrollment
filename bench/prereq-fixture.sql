-- 课程 502 作为 501 的先修
INSERT INTO courses (id, code, title) VALUES (502,'CS101','程序设计基础')
  ON DUPLICATE KEY UPDATE title=VALUES(title);
INSERT INTO course_prerequisites (course_id, prerequisite_course_id, min_grade, allow_concurrent)
  VALUES (501, 502, 60.0, FALSE)
  ON DUPLICATE KEY UPDATE min_grade=VALUES(min_grade);
-- 学生 10002 修过 502 且 85 分；10001 没有记录
DELETE FROM course_grades WHERE course_id=502;
INSERT INTO course_grades (student_id, course_id, term_code, grade) VALUES (10002, 502, '2025-FALL', 85.0);
-- 清空选课，准备验证
DELETE FROM enrollments WHERE section_id IN (2501,2502);
DELETE FROM selection_requests WHERE section_id IN (2501,2502);
DELETE FROM selection_sequences WHERE section_id IN (2501,2502);
UPDATE sections SET capacity=10, selected_count=0 WHERE id IN (2501,2502);
