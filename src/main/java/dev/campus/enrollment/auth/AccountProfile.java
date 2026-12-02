package dev.campus.enrollment.auth;

/** Public account fields; credentials are never part of the response. */
public record AccountProfile(String username, String displayName, String role, Long studentId) {
    static AccountProfile from(Account account) {
        return new AccountProfile(account.getUsername(), account.getDisplayName(),
                account.getRole(), account.getStudentId());
    }
}
