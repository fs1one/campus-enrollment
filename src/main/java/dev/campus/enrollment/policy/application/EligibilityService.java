package dev.campus.enrollment.policy.application;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.stream.Collectors;

import dev.campus.enrollment.common.exception.EnrollmentProblem;
import dev.campus.enrollment.policy.dto.PolicyModels.*;
import dev.campus.enrollment.policy.infrastructure.PolicyRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class EligibilityService {
    private final PolicyRepository policies;
    private final dev.campus.enrollment.policy.rule.PolicyEngine engine;

    public EligibilityService(PolicyRepository policies, dev.campus.enrollment.policy.rule.PolicyEngine engine) {
        this.policies = policies;
        this.engine = engine;
    }

    public Map<Long, SectionEligibility> evaluate(long studentId, List<Long> sectionIds) {
        return policies.evaluate(studentId, sectionIds).stream().map(row -> {
            String reason = row.missingProfile() ? "ACADEMIC_PROFILE_INCOMPLETE"
                    : !row.majorAllowed() ? "MAJOR_NOT_ALLOWED"
                    : !row.yearAllowed() ? "ADMISSION_YEAR_NOT_ALLOWED"
                    : !row.creditAllowed() ? "CREDIT_LIMIT_EXCEEDED" : null;
            return new SectionEligibility(row.sectionId(), reason == null, reason);
        }).collect(Collectors.toMap(SectionEligibility::sectionId, item -> item));
    }

    /** Called after acquiring the student lock, inside the queue processing transaction. */
    public void checkEnrollment(long studentId, long sectionId) {
        SectionEligibility result = evaluate(studentId, List.of(sectionId)).get(sectionId);
        if (result != null && !result.eligible()) {
            String message = switch (result.reason()) {
                case "ACADEMIC_PROFILE_INCOMPLETE" -> "专业或入学年份未完善，请联系教务管理员";
                case "MAJOR_NOT_ALLOWED" -> "该教学班未向你的专业开放";
                case "ADMISSION_YEAR_NOT_ALLOWED" -> "该教学班未向你的入学年级开放";
                default -> "选择该教学班将超过本学期学分上限";
            };
            throw new EnrollmentProblem(HttpStatus.CONFLICT, result.reason(), message);
        }
        checkRules(studentId, sectionId);
    }

    /**
     * 规则引擎求值：与上面的快速校验互补。
     * <p>
     * 快速校验用一条 SQL 批量判断专业/年级/学分（用于候选列表），规则引擎做更细的单条判定
     * （先修课等）。两者都通过才允许写入。失败时把<b>全部</b>违规项合进 detail，一次说清。
     */
    private void checkRules(long studentId, long sectionId) {
        var context = policies.ruleContext(studentId, sectionId);
        if (context == null) {
            throw new EnrollmentProblem(HttpStatus.NOT_FOUND, "SECTION_NOT_FOUND", "Section was not found.");
        }
        var violations = engine.violations(context);
        if (violations.isEmpty()) {
            return;
        }
        var first = violations.get(0);
        var detail = new java.util.LinkedHashMap<String, Object>();
        detail.putAll(first.detail());
        if (violations.size() > 1) {
            detail.put("otherViolations", violations.subList(1, violations.size()).stream()
                    .map(v -> Map.of("code", String.valueOf(v.code()), "detail", v.detail()))
                    .toList());
        }
        throw new EnrollmentProblem(HttpStatus.CONFLICT, first.code(), first.message(), detail);
    }

    // Profile, credit totals and section decisions must describe one database snapshot.
    // This advisory read takes no domain locks; the worker still checks current rules
    // after locking the student inside its existing write transaction.
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public EligibilityOverview overview(long studentId, List<Long> sectionIds) {
        AcademicProfile profile = policies.profile(studentId);
        if (profile == null) throw new EnrollmentProblem(HttpStatus.NOT_FOUND, "STUDENT_NOT_FOUND", "学生不存在");
        var limits = policies.limits();
        var selected = policies.selectedCredits(studentId);
        var terms = new TreeSet<>(limits.keySet());
        terms.addAll(selected.keySet());
        var summaries = terms.stream().map(term -> {
            BigDecimal credits = selected.getOrDefault(term, BigDecimal.ZERO);
            BigDecimal limit = limits.get(term);
            return new CreditSummary(term, credits, limit, limit == null ? null : limit.subtract(credits).max(BigDecimal.ZERO));
        }).toList();
        return new EligibilityOverview(profile, summaries,
                evaluate(studentId, sectionIds).values().stream().sorted(java.util.Comparator.comparingLong(SectionEligibility::sectionId)).toList());
    }
}
