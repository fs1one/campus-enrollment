ALTER TABLE students
    ADD major_code VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD admission_year INT NULL,
    ADD CONSTRAINT ck_student_admission_year CHECK (admission_year BETWEEN 1900 AND 2200);

CREATE TABLE term_credit_limits (
    term_code VARCHAR(32) NOT NULL PRIMARY KEY,
    max_credits DECIMAL(4,1) NOT NULL,
    CONSTRAINT ck_term_credit_limit CHECK (max_credits BETWEEN 0.5 AND 60)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- Empty allowlists mean unrestricted; a configured dimension must match the student.
CREATE TABLE section_allowed_majors (
    section_id BIGINT NOT NULL,
    major_code VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    PRIMARY KEY (section_id, major_code),
    CONSTRAINT fk_major_rule_section FOREIGN KEY (section_id) REFERENCES sections(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE section_allowed_admission_years (
    section_id BIGINT NOT NULL,
    admission_year INT NOT NULL,
    PRIMARY KEY (section_id, admission_year),
    CONSTRAINT fk_year_rule_section FOREIGN KEY (section_id) REFERENCES sections(id),
    CONSTRAINT ck_rule_admission_year CHECK (admission_year BETWEEN 1900 AND 2200)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
