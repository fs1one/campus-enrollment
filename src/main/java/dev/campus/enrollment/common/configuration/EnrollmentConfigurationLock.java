package dev.campus.enrollment.common.configuration;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Both locks join the caller's transaction so rules remain stable until commit. */
@Component
public class EnrollmentConfigurationLock {
    private final JdbcTemplate db;

    public EnrollmentConfigurationLock(JdbcTemplate db) {
        this.db = db;
    }

    public void forAdmission() {
        db.queryForObject("SELECT id FROM enrollment_configuration WHERE id=1 FOR SHARE", Integer.class);
    }

    public void forUpdate() {
        db.queryForObject("SELECT id FROM enrollment_configuration WHERE id=1 FOR UPDATE", Integer.class);
    }
}
