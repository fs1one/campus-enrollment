-- 多班并行实验：10 个教学班（容量各 100），不同课程，避免同课程重复选课限制
INSERT INTO courses (id, code, title) VALUES
  (91,'B901','Bench 901'),(92,'B902','Bench 902'),(93,'B903','Bench 903'),(94,'B904','Bench 904'),(95,'B905','Bench 905'),
  (96,'B906','Bench 906'),(97,'B907','Bench 907'),(98,'B908','Bench 908'),(99,'B909','Bench 909'),(100,'B910','Bench 910')
ON DUPLICATE KEY UPDATE title = VALUES(title);

INSERT INTO sections (id, course_id, label, capacity, term_code, teacher, location) VALUES
  (991,91,'B1',100,'2026-FALL','Bench','B-1'),(992,92,'B2',100,'2026-FALL','Bench','B-2'),
  (993,93,'B3',100,'2026-FALL','Bench','B-3'),(994,94,'B4',100,'2026-FALL','Bench','B-4'),
  (995,95,'B5',100,'2026-FALL','Bench','B-5'),(996,96,'B6',100,'2026-FALL','Bench','B-6'),
  (997,97,'B7',100,'2026-FALL','Bench','B-7'),(998,98,'B8',100,'2026-FALL','Bench','B-8'),
  (999,99,'B9',100,'2026-FALL','Bench','B-9'),(1000,100,'B10',100,'2026-FALL','Bench','B-10')
ON DUPLICATE KEY UPDATE capacity = 100, selected_count = 0;

SELECT COUNT(*) AS multi_sections FROM sections WHERE id BETWEEN 991 AND 1000;
