package dev.campus.enrollment.catalog.dto;

import java.math.BigDecimal;
import java.util.List;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

/** Request and response types for course and teaching-section management. */
public final class CatalogModels {
    private CatalogModels() {}

    public record Meeting(@Min(1) @Max(7) int dayOfWeek, @Min(1) @Max(16) int startPeriod,
                          @Min(2) @Max(17) int endPeriod) {}

    public record CourseInput(@NotBlank @Size(max=20) String code,
                              @NotBlank @Size(max=120) String title,
                              @NotNull @DecimalMin("0.5") @DecimalMax("20") @Digits(integer=2, fraction=1) BigDecimal credits) {}

    public record SectionInput(@Positive long courseId, @NotBlank @Size(max=40) String label,
                               @Positive @Max(1000) int capacity,
                               @NotBlank @Pattern(regexp="[A-Za-z0-9_-]{1,32}") String termCode,
                               @NotBlank @Size(max=80) String teacher,
                               @NotBlank @Size(max=80) String location,
                               @NotEmpty @Size(max=14) List<@NotNull @Valid Meeting> meetings) {}

    public record SectionView(long sectionId, long courseId, String courseCode, String courseTitle,
                              BigDecimal credits, String label, String termCode, String teacher,
                              String location, int capacity, int remainingSeats, List<Meeting> meetings) {}

    public record TimetableEntry(long sectionId, long courseId, String courseCode, String courseTitle,
                                 BigDecimal credits, String label, String termCode, String teacher,
                                 String location, List<Meeting> meetings) {}

    public record CatalogPage(List<SectionView> items, long total, int page, int size) {}
}
