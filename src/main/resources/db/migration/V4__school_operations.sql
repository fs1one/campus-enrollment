ALTER TABLE enrollments DROP FOREIGN KEY fk_enrollment_student, DROP FOREIGN KEY fk_enrollment_section;
ALTER TABLE section_meetings DROP FOREIGN KEY fk_meeting_section;
ALTER TABLE sections DROP FOREIGN KEY fk_section_course;
ALTER TABLE students MODIFY id BIGINT NOT NULL AUTO_INCREMENT;
ALTER TABLE courses MODIFY id BIGINT NOT NULL AUTO_INCREMENT,
    ADD credits DECIMAL(3,1) NOT NULL DEFAULT 2.0;
ALTER TABLE sections MODIFY id BIGINT NOT NULL AUTO_INCREMENT,
    ADD term_code VARCHAR(32) NOT NULL DEFAULT '2026-FALL',
    ADD teacher VARCHAR(80) NOT NULL DEFAULT '',
    ADD location VARCHAR(80) NOT NULL DEFAULT '',
    ADD INDEX ix_sections_term (term_code, id);
ALTER TABLE enrollments
    ADD CONSTRAINT fk_enrollment_student FOREIGN KEY (student_id) REFERENCES students(id),
    ADD CONSTRAINT fk_enrollment_section FOREIGN KEY (section_id) REFERENCES sections(id);
ALTER TABLE section_meetings ADD CONSTRAINT fk_meeting_section FOREIGN KEY (section_id) REFERENCES sections(id);
ALTER TABLE sections ADD CONSTRAINT fk_section_course FOREIGN KEY (course_id) REFERENCES courses(id);

CREATE TABLE user_accounts (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    username VARCHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
    password_hash VARCHAR(100) NOT NULL,
    display_name VARCHAR(80) NOT NULL,
    role VARCHAR(10) NOT NULL,
    student_id BIGINT UNIQUE,
    CONSTRAINT fk_account_student FOREIGN KEY (student_id) REFERENCES students(id),
    CONSTRAINT ck_account_role CHECK ((role = 'ADMIN' AND student_id IS NULL) OR
                                    (role = 'STUDENT' AND student_id IS NOT NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- Shared by admissions; exclusively locked only for administrative configuration changes.
CREATE TABLE enrollment_configuration (id INT NOT NULL PRIMARY KEY) ENGINE=InnoDB;
INSERT INTO enrollment_configuration VALUES (1);
CREATE TABLE selection_rounds (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    name VARCHAR(80) NOT NULL,
    term_code VARCHAR(32) NOT NULL,
    starts_at TIMESTAMP(6) NOT NULL,
    ends_at TIMESTAMP(6) NOT NULL,
    drop_until TIMESTAMP(6) NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT FALSE,
    CONSTRAINT ck_round_times CHECK (starts_at < ends_at AND ends_at <= drop_until),
    INDEX ix_round_term (term_code, enabled, starts_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

ALTER TABLE selection_requests
    ADD id BIGINT NOT NULL AUTO_INCREMENT UNIQUE,
    ADD round_id BIGINT NULL,
    ADD completed_at TIMESTAMP(6) NULL,
    ADD INDEX ix_requests_student (student_id, id),
    ADD INDEX ix_requests_student_state (student_id, state, id);

CREATE TABLE admin_audit (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    actor VARCHAR(40) NOT NULL,
    action VARCHAR(40) NOT NULL,
    detail VARCHAR(1000) NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
