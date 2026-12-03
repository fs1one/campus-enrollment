package dev.campus.enrollment.policy.rule;

import java.util.Map;

/**
 * 一条规则的求值结果。
 * <p>
 * {@code passed=false} 时，{@code code} 是机器可读的拒绝原因，{@code detail} 是给用户看的结构化明细
 * （例如"缺先修课 CS101"），沿用 {@code EnrollmentProblem.detail} 的同一套口径。
 */
public record RuleVerdict(boolean passed, String code, String message, Map<String, Object> detail) {

    public static RuleVerdict pass() {
        return new RuleVerdict(true, null, null, Map.of());
    }

    public static RuleVerdict fail(String code, String message, Map<String, Object> detail) {
        return new RuleVerdict(false, code, message, detail == null ? Map.of() : Map.copyOf(detail));
    }
}
