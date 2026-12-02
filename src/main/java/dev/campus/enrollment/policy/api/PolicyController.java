package dev.campus.enrollment.policy.api;

import java.util.List;

import dev.campus.enrollment.auth.Account;
import dev.campus.enrollment.policy.application.EligibilityService;
import dev.campus.enrollment.policy.application.PolicyAdminService;
import dev.campus.enrollment.policy.dto.PolicyModels.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
public class PolicyController {
    private final PolicyAdminService policies;
    private final EligibilityService eligibility;

    public PolicyController(PolicyAdminService policies, EligibilityService eligibility) {
        this.policies = policies;
        this.eligibility = eligibility;
    }

    @GetMapping("/admin/policies/terms")
    public List<TermLimit> limits() { return policies.limits(); }

    @PutMapping("/admin/policies/terms/{term}")
    public void limit(@PathVariable @Pattern(regexp="[A-Za-z0-9_-]{1,32}") String term,
            @Valid @RequestBody CreditLimitInput body, @AuthenticationPrincipal Account actor) {
        policies.saveLimit(term, body, actor.getUsername());
    }

    @GetMapping("/admin/sections/{sectionId}/eligibility")
    public SectionRule rule(@PathVariable @Positive long sectionId) { return policies.sectionRule(sectionId); }

    @PutMapping("/admin/sections/{sectionId}/eligibility")
    public void rule(@PathVariable @Positive long sectionId, @Valid @RequestBody SectionRuleInput body,
            @AuthenticationPrincipal Account actor) {
        policies.saveSectionRule(sectionId, body, actor.getUsername());
    }

    @GetMapping("/students/{studentId}/eligibility")
    @PreAuthorize("hasRole('ADMIN') or principal.studentId == #studentId")
    public EligibilityOverview overview(@PathVariable @Positive long studentId,
            @RequestParam(required=false) @Size(max=100) List<@Positive Long> sectionIds) {
        return eligibility.overview(studentId, sectionIds == null ? List.of() : sectionIds);
    }
}
