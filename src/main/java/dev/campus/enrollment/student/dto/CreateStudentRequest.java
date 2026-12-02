package dev.campus.enrollment.student.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Max;

public record CreateStudentRequest(
        @NotBlank @Pattern(regexp="[a-zA-Z0-9._-]{3,40}") String username,
        @NotBlank @Size(min=10,max=72) String password,
        @NotBlank @Size(max=80) String name,
        @Pattern(regexp="[A-Za-z0-9_-]{1,32}") String majorCode,
        @Min(1900) @Max(2200) Integer admissionYear) {}
