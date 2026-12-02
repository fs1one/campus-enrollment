package dev.campus.enrollment.bootstrap;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

@Component
@Profile("demo")
class DemoAccounts implements ApplicationRunner {
    private final JdbcTemplate db;
    private final PasswordEncoder encoder;
    DemoAccounts(JdbcTemplate db, PasswordEncoder encoder) { this.db = db; this.encoder = encoder; }
    @Override public void run(ApplicationArguments args) {
        create("admin", "Admin123!", "教务管理员", "ADMIN", null);
        create("20260001", "Student123!", "学生一", "STUDENT", 1L);
        create("20260002", "Student123!", "学生二", "STUDENT", 2L);
    }
    private void create(String username, String password, String name, String role, Long studentId) {
        if (db.queryForObject("SELECT COUNT(*) FROM user_accounts WHERE username = ?", Long.class, username) == 0) {
            db.update("INSERT INTO user_accounts(username,password_hash,display_name,role,student_id) VALUES(?,?,?,?,?)",
                    username, encoder.encode(password), name, role, studentId);
        }
    }
}
