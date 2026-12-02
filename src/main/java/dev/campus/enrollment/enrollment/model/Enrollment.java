package dev.campus.enrollment.enrollment.model;

import java.time.Instant;

public record Enrollment(long studentId, long sectionId, Instant enrolledAt) {}
