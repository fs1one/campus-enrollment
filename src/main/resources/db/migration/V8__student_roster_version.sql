-- Updated with the enrollment mutation in the same worker transaction.
ALTER TABLE students ADD COLUMN roster_version BIGINT NOT NULL DEFAULT 0;
