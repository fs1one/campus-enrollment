-- Section seat counter for CAS-style allocation.
-- Kept in sync with enrollments by every write path so both strategies see one truth.
ALTER TABLE sections ADD COLUMN selected_count INT NOT NULL DEFAULT 0;

UPDATE sections s
SET selected_count = (SELECT COUNT(*) FROM enrollments e WHERE e.section_id = s.id);

ALTER TABLE sections ADD CONSTRAINT ck_section_selected_count CHECK (selected_count >= 0);
