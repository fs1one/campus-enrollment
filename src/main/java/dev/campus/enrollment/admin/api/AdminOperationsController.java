package dev.campus.enrollment.admin.api;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import dev.campus.enrollment.admin.application.AdminQueries;
import dev.campus.enrollment.audit.application.AuditService;
import jakarta.validation.constraints.*;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/admin")
public class AdminOperationsController {
    private final AdminQueries queries;
    private final AuditService audit;

    public AdminOperationsController(AdminQueries queries, AuditService audit) {
        this.queries = queries;
        this.audit = audit;
    }

    @GetMapping("/metrics")
    public Map<String, Object> metrics() {
        return queries.metrics();
    }

    // In-memory instance diagnostics must remain readable while business reads wait for connections.
    @GetMapping("/runtime")
    public ResponseEntity<Map<String,Object>> runtime() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(queries.instanceRuntime());
    }

    @GetMapping("/audit")
    public List<Map<String, Object>> audit(
            @RequestParam(defaultValue="9223372036854775807") @Positive long before,
            @RequestParam(defaultValue="50") @Min(1) @Max(100) int limit) {
        return audit.history(before, limit);
    }

    @GetMapping("/results")
    public List<Map<String, Object>> results(@RequestParam(defaultValue="") @Size(max=32) String term,
            @RequestParam(defaultValue="1") @Min(1) @Max(10000) int page,
            @RequestParam(defaultValue="50") @Min(1) @Max(1000) int size) {
        return queries.results(term, page, size);
    }

    // Export remains paginated to bound memory usage for a single response.
    @GetMapping("/results.csv")
    public ResponseEntity<byte[]> csv(@RequestParam(defaultValue="") @Size(max=32) String term,
            @RequestParam(defaultValue="1") @Min(1) @Max(10000) int page,
            @RequestParam(defaultValue="1000") @Min(1) @Max(1000) int size) {
        StringBuilder content = new StringBuilder("\ufeff学号,姓名,课程编号,课程名称,教学班,学期\r\n");
        for (var row : queries.results(term, page, size)) {
            for (String column : List.of("username", "name", "courseCode", "courseTitle", "label", "termCode")) {
                String value = String.valueOf(row.getOrDefault(column, ""));
                if (value.matches("^[=+@\\-\\t\\r].*")) value = "'" + value;
                content.append('"').append(value.replace("\"", "\"\"")).append("\",");
            }
            content.setLength(content.length() - 1);
            content.append("\r\n");
        }
        return ResponseEntity.ok().header("Content-Type", "text/csv;charset=UTF-8")
                .header("Content-Disposition", "attachment; filename=enrollment-page-" + page + ".csv")
                .body(content.toString().getBytes(StandardCharsets.UTF_8));
    }
}
