UPDATE sections SET teacher = CASE WHEN course_id=10 THEN '陈老师' ELSE '李老师' END,
    location = CASE WHEN course_id=10 THEN '明理楼 302' ELSE '知行楼 208' END
WHERE id IN (101,102,201,202) AND teacher='';
INSERT INTO selection_rounds(id,name,term_code,starts_at,ends_at,drop_until,enabled)
VALUES(1,'2026 秋季学期 · 自主选课','2026-FALL','2026-01-01 00:00:00','2027-01-01 00:00:00','2027-02-01 00:00:00',TRUE)
ON DUPLICATE KEY UPDATE id=selection_rounds.id;
