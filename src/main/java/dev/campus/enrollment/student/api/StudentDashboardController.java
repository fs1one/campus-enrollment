package dev.campus.enrollment.student.api;

import java.util.List;

import dev.campus.enrollment.student.application.StudentDashboardService;
import dev.campus.enrollment.student.application.StudentDashboardService.View;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.ServletWebRequest;

@RestController
@RequestMapping("/api/students/{studentId}")
public class StudentDashboardController {
    private final StudentDashboardService dashboard;

    public StudentDashboardController(StudentDashboardService dashboard) { this.dashboard=dashboard; }

    @GetMapping("/dashboard")
    @PreAuthorize("hasRole('ADMIN') or principal.studentId == #studentId")
    public ResponseEntity<View> read(@PathVariable @Positive long studentId,
            @RequestParam(defaultValue="") @Pattern(regexp="[A-Za-z0-9_-]{0,32}") String term,
            @RequestParam(required=false) @Size(max=100) List<@Positive Long> sectionIds,
            ServletWebRequest request) {
        var snapshot=dashboard.read(studentId,term,sectionIds==null?List.of():sectionIds);
        boolean unchanged=request.checkNotModified(snapshot.etag());
        return ResponseEntity.status(unchanged?HttpStatus.NOT_MODIFIED:HttpStatus.OK)
                .cacheControl(CacheControl.noCache().cachePrivate()).varyBy(HttpHeaders.COOKIE)
                .eTag(snapshot.etag()).body(unchanged?null:snapshot.view());
    }
}
