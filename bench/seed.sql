-- 压测数据：1000 个学生账号（密码 demo123）+ 一个大容量教学班
SET @h = '$2a$10$9E3zSVc/fr2TX98kfBH4p.W0FQz9Q7Z63mJYjlqwMeNTKx5WjeozS';

UPDATE user_accounts SET password_hash = @h WHERE username IN ('admin', '20260001', '20260002');

INSERT INTO students (id, name, major_code, admission_year)
WITH RECURSIVE seq(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM seq WHERE n < 1000)
SELECT 10000 + n, CONCAT('Bench ', n), 'CS', 2024 FROM seq
ON DUPLICATE KEY UPDATE name = VALUES(name);

INSERT INTO user_accounts (username, password_hash, display_name, role, student_id)
WITH RECURSIVE seq(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM seq WHERE n < 1000)
SELECT CONCAT('bench', LPAD(n, 4, '0')), @h, CONCAT('B', n), 'STUDENT', 10000 + n FROM seq
ON DUPLICATE KEY UPDATE password_hash = VALUES(password_hash);

INSERT INTO courses (id, code, title) VALUES (30, 'CS999', 'Benchmark Course')
ON DUPLICATE KEY UPDATE title = VALUES(title);

INSERT INTO sections (id, course_id, label, capacity, term_code, teacher, location)
VALUES (999, 30, 'Bench A', 200, '2026-FALL', 'Bench', 'B-101')
ON DUPLICATE KEY UPDATE capacity = 200;

SELECT COUNT(*) AS bench_students FROM students WHERE id >= 10000;
SELECT COUNT(*) AS bench_accounts FROM user_accounts WHERE username LIKE 'bench%';
SELECT id, capacity FROM sections WHERE id = 999;
