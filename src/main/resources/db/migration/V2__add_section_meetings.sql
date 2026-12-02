CREATE TABLE section_meetings (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    section_id BIGINT NOT NULL,
    day_of_week TINYINT UNSIGNED NOT NULL,
    start_period TINYINT UNSIGNED NOT NULL,
    end_period TINYINT UNSIGNED NOT NULL,
    CONSTRAINT fk_meeting_section FOREIGN KEY (section_id) REFERENCES sections (id),
    CONSTRAINT ck_meeting_day CHECK (day_of_week BETWEEN 1 AND 7),
    CONSTRAINT ck_meeting_periods CHECK (start_period >= 1 AND end_period > start_period),
    CONSTRAINT uq_meeting_slot UNIQUE (section_id, day_of_week, start_period, end_period)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE INDEX ix_meetings_day_period
    ON section_meetings (day_of_week, start_period, end_period, section_id);
