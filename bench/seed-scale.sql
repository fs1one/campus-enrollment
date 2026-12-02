-- 真实规模造数：500 个教学班 + 2 万学生
-- 容量按热门/普通/冷门分布，模拟真实的「热门课挤爆、冷门课没人选」
SET SESSION cte_max_recursion_depth = 20000;

-- 学生池（10001–20000，已有 1 万，补到 2 万）
SET @h = '$2a$10$9E3zSVc/fr2TX98kfBH4p.W0FQz9Q7Z63mJYjlqwMeNTKx5WjeozS';
INSERT INTO students (id, name, major_code, admission_year)
WITH RECURSIVE seq(n) AS (SELECT 1001 UNION ALL SELECT n + 1 FROM seq WHERE n < 10000)
SELECT 10000 + n, CONCAT('Bench ', n), 'CS', 2024 FROM seq
ON DUPLICATE KEY UPDATE name = VALUES(name);

INSERT INTO user_accounts (username, password_hash, display_name, role, student_id)
WITH RECURSIVE seq(n) AS (SELECT 1001 UNION ALL SELECT n + 1 FROM seq WHERE n < 10000)
SELECT CONCAT('bench', LPAD(n, 4, '0')), @h, CONCAT('B', n), 'STUDENT', 10000 + n FROM seq
ON DUPLICATE KEY UPDATE password_hash = VALUES(password_hash);

-- 500 门课 + 500 个班（id 2001–2500）
INSERT INTO courses (id, code, title)
WITH RECURSIVE seq(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM seq WHERE n < 500)
SELECT 2000 + n, CONCAT('BENCH', 2000 + n), CONCAT('Bench Course ', n) FROM seq
ON DUPLICATE KEY UPDATE title = VALUES(title);

-- 容量分布：前 50 个热门（50 个名额），中间 300 普通（200），后 150 冷门（500）
INSERT INTO sections (id, course_id, label, capacity, term_code, teacher, location)
WITH RECURSIVE seq(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM seq WHERE n < 500)
SELECT 2000 + n, 2000 + n, CONCAT('B', n),
       CASE WHEN n <= 50 THEN 50 WHEN n <= 350 THEN 200 ELSE 500 END,
       '2026-FALL', 'Bench', CONCAT('R-', n)
FROM seq
ON DUPLICATE KEY UPDATE capacity = VALUES(capacity), selected_count = 0;

SELECT
  SUM(capacity) AS total_seats,
  SUM(CASE WHEN id BETWEEN 2001 AND 2050 THEN capacity END) AS hot_seats,
  COUNT(*) AS sections
FROM sections WHERE id BETWEEN 2001 AND 2500;

SELECT COUNT(*) AS students FROM students WHERE id BETWEEN 10001 AND 20000;
