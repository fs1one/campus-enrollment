-- 稳态压测学生池：补到 20000 个学生账号（10001–20000），统一密码 demo123
SET SESSION cte_max_recursion_depth = 20000;
SET @h = '$2a$10$9E3zSVc/fr2TX98kfBH4p.W0FQz9Q7Z63mJYjlqwMeNTKx5WjeozS';

INSERT INTO students (id, name, major_code, admission_year)
WITH RECURSIVE seq(n) AS (SELECT 1001 UNION ALL SELECT n + 1 FROM seq WHERE n < 10000)
SELECT 10000 + n, CONCAT('Bench ', n), 'CS', 2024 FROM seq
ON DUPLICATE KEY UPDATE name = VALUES(name);

INSERT INTO user_accounts (username, password_hash, display_name, role, student_id)
WITH RECURSIVE seq(n) AS (SELECT 1001 UNION ALL SELECT n + 1 FROM seq WHERE n < 10000)
SELECT CONCAT('bench', LPAD(n, 4, '0')), @h, CONCAT('B', n), 'STUDENT', 10000 + n FROM seq
ON DUPLICATE KEY UPDATE password_hash = VALUES(password_hash);

SELECT COUNT(*) AS students_10001_20000 FROM students WHERE id BETWEEN 10001 AND 20000;
SELECT COUNT(*) AS accounts_total FROM user_accounts WHERE username LIKE 'bench%';
