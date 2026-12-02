package dev.campus.enrollment.catalog.api;

import java.util.List;
import java.util.Map;

import dev.campus.enrollment.auth.Account;
import dev.campus.enrollment.catalog.application.CatalogService;
import dev.campus.enrollment.catalog.dto.CatalogModels.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
public class CatalogController {
    private final CatalogService catalog;

    public CatalogController(CatalogService catalog) {
        this.catalog = catalog;
    }

    @GetMapping("/catalog")
    public CatalogPage catalog(@RequestParam(defaultValue="") @Size(max=32) String term,
            @RequestParam(defaultValue="") @Size(max=80) String q,
            @RequestParam(defaultValue="1") @Min(1) @Max(10000) int page,
            @RequestParam(defaultValue="20") @Min(1) @Max(100) int size) {
        return catalog.catalog(term, q, page, size);
    }

    @GetMapping("/students/{studentId}/schedule")
    @PreAuthorize("hasRole('ADMIN') or principal.studentId == #studentId")
    public List<SectionView> schedule(@PathVariable long studentId) {
        return catalog.schedule(studentId);
    }

    @GetMapping("/students/{studentId}/timetable")
    @PreAuthorize("hasRole('ADMIN') or principal.studentId == #studentId")
    public List<TimetableEntry> timetable(@PathVariable @Positive long studentId) {
        return catalog.timetable(studentId);
    }

    @GetMapping("/admin/courses")
    public List<Map<String, Object>> courses() {
        return catalog.courses();
    }

    @PostMapping("/admin/courses")
    public Map<String, Long> createCourse(@Valid @RequestBody CourseInput body,
            @AuthenticationPrincipal Account actor) {
        return Map.of("id", catalog.createCourse(body, actor.getUsername()));
    }

    @PostMapping("/admin/sections")
    public Map<String, Long> createSection(@Valid @RequestBody SectionInput body,
            @AuthenticationPrincipal Account actor) {
        return Map.of("id", catalog.createSection(body, actor.getUsername()));
    }

    @PutMapping("/admin/sections/{id}")
    public void updateSection(@PathVariable long id, @Valid @RequestBody SectionInput body,
            @AuthenticationPrincipal Account actor) {
        catalog.updateSection(id, body, actor.getUsername());
    }
}
