package dev.campus.enrollment.student.api;

import java.util.List;
import java.util.Map;

import dev.campus.enrollment.auth.Account;
import dev.campus.enrollment.student.application.StudentService;
import dev.campus.enrollment.student.dto.CreateStudentRequest;
import dev.campus.enrollment.policy.dto.PolicyModels.AcademicProfile;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/admin/students")
public class StudentAdminController {
    private final StudentService students;

    public StudentAdminController(StudentService students) {
        this.students = students;
    }

    @PostMapping
    public Map<String, Long> createStudent(@Valid @RequestBody CreateStudentRequest body,
            @AuthenticationPrincipal Account actor) {
        return Map.of("id", students.createStudent(body, actor.getUsername()));
    }

    @GetMapping
    public List<Map<String, Object>> students(@RequestParam(defaultValue="") @Size(max=80) String q,
            @RequestParam(defaultValue="1") @Min(1) @Max(10000) int page,
            @RequestParam(defaultValue="50") @Min(1) @Max(100) int size) {
        return students.students(q, page, size);
    }

    @PutMapping("/{studentId}/academic-profile")
    public void academicProfile(@PathVariable @Positive long studentId,
            @Valid @RequestBody AcademicProfile profile, @AuthenticationPrincipal Account actor) {
        students.updateAcademicProfile(studentId, profile, actor.getUsername());
    }
}
