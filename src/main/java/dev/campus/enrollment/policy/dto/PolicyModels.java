package dev.campus.enrollment.policy.dto;

import java.math.BigDecimal;
import java.util.List;

import jakarta.validation.constraints.*;

public final class PolicyModels {
    private PolicyModels() {}

    public record AcademicProfile(
            @Pattern(regexp="[A-Za-z0-9_-]{1,32}") String majorCode,
            @Min(1900) @Max(2200) Integer admissionYear) {}

    public record CreditLimitInput(@NotNull @DecimalMin("0.5") @DecimalMax("60")
                                   @Digits(integer=2, fraction=1) BigDecimal maxCredits) {}

    public record SectionRuleInput(
            @NotNull @Size(max=100) List<@NotBlank @Pattern(regexp="[A-Za-z0-9_-]{1,32}") String> allowedMajors,
            @NotNull @Size(max=50) List<@NotNull @Min(1900) @Max(2200) Integer> allowedAdmissionYears) {}

    public record TermLimit(String termCode, BigDecimal maxCredits, boolean frozen) {}
    public record SectionRule(long sectionId, List<String> allowedMajors,
                              List<Integer> allowedAdmissionYears, boolean frozen) {}
    public record CreditSummary(String termCode, BigDecimal selectedCredits, BigDecimal maxCredits,
                                BigDecimal remainingCredits) {}
    public record SectionEligibility(long sectionId, boolean eligible, String reason) {}
    public record EligibilityOverview(AcademicProfile profile, List<CreditSummary> terms,
                                      List<SectionEligibility> sections) {}
}
