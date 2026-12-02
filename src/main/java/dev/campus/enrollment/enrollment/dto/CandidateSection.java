package dev.campus.enrollment.enrollment.dto;

public record CandidateSection(long sectionId, String courseCode, String courseTitle, String label,
        int capacity, int remainingSeats, boolean selectable, String reason) {}
