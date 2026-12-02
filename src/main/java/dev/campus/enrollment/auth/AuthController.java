package dev.campus.enrollment.auth;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class AuthController {
    private final org.springframework.core.env.Environment environment;
    AuthController(org.springframework.core.env.Environment environment) { this.environment=environment; }
    record Csrf(String token, String headerName) {}

    @GetMapping("/api/auth/me")
    AccountProfile me(@AuthenticationPrincipal Account account) { return AccountProfile.from(account); }

    @GetMapping("/api/auth/csrf")
    Csrf csrf(CsrfToken csrf) { return new Csrf(csrf.getToken(), csrf.getHeaderName()); }

    record Session(AccountProfile user, boolean demo) {}
    @GetMapping("/api/auth/session")
    Session session(@AuthenticationPrincipal Account account) {
        return new Session(account==null?null:AccountProfile.from(account),
                environment.acceptsProfiles(org.springframework.core.env.Profiles.of("demo")));
    }
}
