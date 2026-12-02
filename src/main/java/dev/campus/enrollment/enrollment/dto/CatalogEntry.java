package dev.campus.enrollment.enrollment.dto;

public record CatalogEntry(long sectionId, String courseCode, String courseTitle,
        String label, int capacity, int remainingSeats) {}
