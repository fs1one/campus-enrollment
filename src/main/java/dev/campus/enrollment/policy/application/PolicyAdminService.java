package dev.campus.enrollment.policy.application;

import java.util.List;

import dev.campus.enrollment.audit.application.AuditService;
import dev.campus.enrollment.common.configuration.EnrollmentConfigurationLock;
import dev.campus.enrollment.common.exception.EnrollmentProblem;
import dev.campus.enrollment.policy.dto.PolicyModels.*;
import dev.campus.enrollment.policy.infrastructure.PolicyRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PolicyAdminService {
    private final PolicyRepository policies;
    private final EnrollmentConfigurationLock configuration;
    private final AuditService audit;

    public PolicyAdminService(PolicyRepository policies, EnrollmentConfigurationLock configuration, AuditService audit) {
        this.policies = policies;
        this.configuration = configuration;
        this.audit = audit;
    }

    public List<TermLimit> limits() {
        return policies.limits().entrySet().stream().sorted(java.util.Map.Entry.comparingByKey())
                .map(e -> new TermLimit(e.getKey(), e.getValue(), policies.termFrozen(e.getKey()))).toList();
    }

    @Transactional
    public void saveLimit(String term, CreditLimitInput input, String actor) {
        configuration.forUpdate();
        if (policies.termFrozen(term)) throw new EnrollmentProblem(HttpStatus.CONFLICT,
                "TERM_POLICY_FROZEN", "该学期已产生申请或选课记录，学分上限已冻结");
        policies.saveLimit(term, input.maxCredits());
        audit.record(actor, "SET_CREDIT_LIMIT", "term=" + term + " maxCredits=" + input.maxCredits());
    }

    public SectionRule sectionRule(long sectionId) {
        if (!policies.sectionExists(sectionId)) throw new EnrollmentProblem(HttpStatus.NOT_FOUND, "SECTION_NOT_FOUND", "教学班不存在");
        return new SectionRule(sectionId, policies.majors(sectionId), policies.admissionYears(sectionId), policies.sectionFrozen(sectionId));
    }

    @Transactional
    public void saveSectionRule(long sectionId, SectionRuleInput input, String actor) {
        configuration.forUpdate();
        SectionRule existing = sectionRule(sectionId);
        if (existing.frozen()) throw new EnrollmentProblem(HttpStatus.CONFLICT,
                "SECTION_POLICY_FROZEN", "该教学班已产生申请或选课记录，选课资格已冻结");
        var majors = input.allowedMajors().stream().distinct().sorted().toList();
        var years = input.allowedAdmissionYears().stream().distinct().sorted().toList();
        policies.saveSectionRule(sectionId, majors, years);
        audit.record(actor, "SET_SECTION_RULE", "section=" + sectionId + " majors=" + majors + " admissionYears=" + years);
    }
}
