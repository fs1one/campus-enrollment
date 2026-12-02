INSERT INTO students (id, name) VALUES (1, '学生一'), (2, '学生二')
ON DUPLICATE KEY UPDATE id = students.id;
INSERT INTO courses (id, code, title) VALUES
    (10, 'CS201', '数据库系统'), (20, 'CS202', '操作系统')
ON DUPLICATE KEY UPDATE id = courses.id;
INSERT INTO sections (id, course_id, label, capacity) VALUES
    (101, 10, '数据库 A 班', 1), (102, 10, '数据库 B 班', 2),
    (201, 20, '操作系统 A 班', 2), (202, 20, '操作系统 B 班', 2)
ON DUPLICATE KEY UPDATE id = sections.id;
INSERT INTO section_meetings (section_id, day_of_week, start_period, end_period) VALUES
    (101, 1, 1, 3), (102, 1, 3, 5), (201, 1, 2, 4), (202, 1, 3, 5)
ON DUPLICATE KEY UPDATE id = section_meetings.id;
