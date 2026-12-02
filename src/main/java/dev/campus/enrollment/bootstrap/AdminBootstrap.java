package dev.campus.enrollment.bootstrap;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

@Component
@Profile("!demo")
class AdminBootstrap implements ApplicationRunner {
    private final JdbcTemplate db;
    private final PasswordEncoder encoder;
    private final String password;
    AdminBootstrap(JdbcTemplate db, PasswordEncoder encoder,
            @Value("${enrollment.bootstrap.admin-password:}") String password) {
        this.db = db; this.encoder = encoder; this.password = password;
    }
    @Override public void run(ApplicationArguments args) {
        if (!password.isEmpty() && db.queryForObject("SELECT COUNT(*) FROM user_accounts WHERE role='ADMIN'", Long.class) == 0) {
            if (password.length() < 12) throw new IllegalArgumentException("Initial administrator password requires 12 characters");
            db.update("INSERT INTO user_accounts(username,password_hash,display_name,role) VALUES('admin',?,'教务管理员','ADMIN')",
                    encoder.encode(password));
        }
    }
}
