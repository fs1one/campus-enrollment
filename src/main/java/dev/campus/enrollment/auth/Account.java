package dev.campus.enrollment.auth;

import java.io.Serial;
import java.util.List;

import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.User;

/** Authenticated identity persisted by Spring Session. */
public final class Account extends User {
    @Serial private static final long serialVersionUID = 1L;
    private final Long studentId;
    private final String displayName;
    private final String role;

    Account(String username, String password, String displayName, String role, Long studentId) {
        super(username, password, List.of(new SimpleGrantedAuthority("ROLE_" + role)));
        this.studentId = studentId;
        this.displayName = displayName;
        this.role = role;
    }

    public Long getStudentId() { return studentId; }
    public String getDisplayName() { return displayName; }
    public String getRole() { return role; }
}
