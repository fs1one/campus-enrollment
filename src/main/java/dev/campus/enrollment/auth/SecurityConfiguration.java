package dev.campus.enrollment.auth;

import java.io.IOException;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.campus.enrollment.common.web.ErrorResponse;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;

@Configuration
@EnableMethodSecurity
class SecurityConfiguration {
    @Bean PasswordEncoder passwordEncoder() { return new BCryptPasswordEncoder(); }

    @Bean UserDetailsService accounts(JdbcTemplate db) {
        return username -> db.query("SELECT * FROM user_accounts WHERE username = ?",
                (rs, row) -> new Account(rs.getString("username"), rs.getString("password_hash"),
                        rs.getString("display_name"), rs.getString("role"),
                        rs.getObject("student_id", Long.class)), username).stream().findFirst()
                .orElseThrow(() -> new UsernameNotFoundException("Invalid credentials"));
    }

    @Bean SecurityFilterChain security(HttpSecurity http, ObjectMapper json) throws Exception {
        http.authorizeHttpRequests(auth -> auth
                .requestMatchers("/", "/index.html", "/assets/**", "/favicon.svg", "/api/auth/csrf",
                        "/api/auth/login", "/api/auth/session", "/actuator/health", "/actuator/metrics",
                        "/actuator/metrics/**", "/actuator/prometheus", "/error").permitAll()
                .requestMatchers("/api/admin/**").hasRole("ADMIN")
                .anyRequest().authenticated())
            .csrf(csrf -> csrf.csrfTokenRepository(new HttpSessionCsrfTokenRepository())
                    .csrfTokenRequestHandler(new CsrfTokenRequestAttributeHandler()))
            .formLogin(form -> form.loginProcessingUrl("/api/auth/login")
                    .successHandler((request, response, authentication) -> {
                        response.setContentType("application/json;charset=UTF-8");
                        json.writeValue(response.getOutputStream(), AccountProfile.from((Account) authentication.getPrincipal()));
                    })
                    .failureHandler((request, response, error) -> writeError(json, response, 401,
                            "INVALID_CREDENTIALS", "账号或密码不正确")))
            .logout(logout -> logout.logoutUrl("/api/auth/logout")
                    .logoutSuccessHandler((request, response, authentication) -> response.setStatus(204)))
            .exceptionHandling(errors -> errors
                    .authenticationEntryPoint((request, response, error) -> writeError(json, response, 401,
                            "LOGIN_REQUIRED", "请先登录，已受理请求仍会继续处理"))
                    .accessDeniedHandler((request, response, error) -> writeError(json, response, 403,
                            "ACCESS_DENIED", "没有操作权限，或页面令牌已失效，请刷新后重试")))
            .requestCache(cache -> cache.disable())
            .headers(headers -> headers.contentSecurityPolicy(csp -> csp.policyDirectives(
                    "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; "
                    + "connect-src 'self'; frame-ancestors 'none'; base-uri 'self'; form-action 'self'")));
        return http.build();
    }

    private static void writeError(ObjectMapper json, HttpServletResponse response, int status,
            String code, String message) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        json.writeValue(response.getOutputStream(), new ErrorResponse(code, message));
    }
}
