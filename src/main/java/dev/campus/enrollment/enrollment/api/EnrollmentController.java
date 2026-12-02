package dev.campus.enrollment.enrollment.api;

import java.net.URI;
import java.util.List;

import dev.campus.enrollment.enrollment.dto.CatalogEntry;
import dev.campus.enrollment.enrollment.model.Enrollment;
import dev.campus.enrollment.enrollment.dto.CandidateSection;
import dev.campus.enrollment.enrollment.application.EnrollmentService;
import dev.campus.enrollment.queue.application.SelectionQueueService;
import dev.campus.enrollment.queue.application.AdmissionBuffer;
import dev.campus.enrollment.queue.dto.AdmissionCommand;
import dev.campus.enrollment.queue.dto.RequestHistoryPage;
import dev.campus.enrollment.queue.model.SelectionOperation;
import dev.campus.enrollment.queue.model.SelectionState;
import dev.campus.enrollment.queue.model.SelectionTicket;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.context.request.async.DeferredResult;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

@RestController
@RequestMapping("/api")
public class EnrollmentController {
    private final EnrollmentService service;
    private final SelectionQueueService queue;
    private final AdmissionBuffer admission;
    private final int retrySeconds;

    public EnrollmentController(EnrollmentService service, SelectionQueueService queue,AdmissionBuffer admission,
            @Value("${enrollment.client.poll-seconds:3}") int retrySeconds) {
        this.service = service;
        this.queue = queue;
        this.admission=admission;
        if(retrySeconds<1 || retrySeconds>30)throw new IllegalArgumentException("Invalid polling interval");
        this.retrySeconds=retrySeconds;
    }

    @GetMapping("/sections")
    public List<CatalogEntry> sections() {
        return service.sections();
    }

    @GetMapping("/students/{studentId}/courses/{courseId}/sections")
    @PreAuthorize("hasRole('ADMIN') or principal.studentId == #studentId")
    public List<CandidateSection> courseCandidates(@PathVariable long studentId, @PathVariable long courseId) {
        return service.courseCandidates(studentId, courseId);
    }

    @GetMapping("/students/{studentId}/enrollments")
    @PreAuthorize("hasRole('ADMIN') or principal.studentId == #studentId")
    public List<Enrollment> enrollments(@PathVariable long studentId) {
        return service.enrollments(studentId);
    }

    @PutMapping("/students/{studentId}/enrollments/{sectionId}")
    @PreAuthorize("hasRole('ADMIN') or principal.studentId == #studentId")
    public DeferredResult<ResponseEntity<SelectionTicket>> enroll(@PathVariable long studentId, @PathVariable long sectionId,
            @RequestHeader("Idempotency-Key") String key) {
        return submit(studentId, sectionId, key, SelectionOperation.ENROLL);
    }

    @DeleteMapping("/students/{studentId}/enrollments/{sectionId}")
    @PreAuthorize("hasRole('ADMIN') or principal.studentId == #studentId")
    public DeferredResult<ResponseEntity<SelectionTicket>> drop(@PathVariable long studentId, @PathVariable long sectionId,
            @RequestHeader("Idempotency-Key") String key) {
        return submit(studentId, sectionId, key, SelectionOperation.DROP);
    }

    @GetMapping("/students/{studentId}/enrollments/{sectionId}/requests/{ticketNo}")
    @PreAuthorize("hasRole('ADMIN') or principal.studentId == #studentId")
    public ResponseEntity<SelectionTicket> status(@PathVariable long studentId, @PathVariable long sectionId,
            @PathVariable long ticketNo) {
        SelectionTicket ticket = queue.status(studentId, sectionId, ticketNo);
        var response = ResponseEntity.ok().cacheControl(CacheControl.noStore());
        if (ticket.state() == SelectionState.PENDING) {
            response.header(HttpHeaders.RETRY_AFTER, ""+retrySeconds);
        }
        return response.body(ticket);
    }

    @GetMapping("/students/{studentId}/requests")
    @PreAuthorize("hasRole('ADMIN') or principal.studentId == #studentId")
    public RequestHistoryPage history(@PathVariable long studentId,
            @RequestParam(defaultValue="9223372036854775807") @Positive long before,
            @RequestParam(defaultValue="50") @Min(1) @Max(100) int limit,
            @RequestParam(defaultValue="false") boolean pending) {
        return queue.history(studentId,before,limit,pending);
    }

    public record StatusBatch(List<SelectionTicket> items,int retryAfterSeconds) {}

    @GetMapping("/students/{studentId}/requests/status")
    @PreAuthorize("hasRole('ADMIN') or principal.studentId == #studentId")
    public ResponseEntity<StatusBatch> statuses(@PathVariable @Positive long studentId,
            @RequestParam @Size(min=1,max=100) List<@Positive Long> ids) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header(HttpHeaders.RETRY_AFTER,""+retrySeconds)
                .body(new StatusBatch(queue.statuses(studentId,ids),retrySeconds));
    }

    private DeferredResult<ResponseEntity<SelectionTicket>> submit(long studentId, long sectionId, String key, SelectionOperation operation) {
        var result=new DeferredResult<ResponseEntity<SelectionTicket>>(7000L);
        result.onTimeout(()->result.setErrorResult(new dev.campus.enrollment.common.exception.EnrollmentProblem(
                HttpStatus.SERVICE_UNAVAILABLE,"ADMISSION_UNCONFIRMED","结果尚未确认，请稍后用原请求键重试")));
        admission.submit(new AdmissionCommand(studentId,sectionId,operation,key)).whenComplete((ticket,error)->{
            if(error!=null)result.setErrorResult(error);else result.setResult(receipt(studentId,sectionId,ticket));
        });
        return result;
    }

    private ResponseEntity<SelectionTicket> receipt(long studentId,long sectionId,SelectionTicket ticket) {
        URI location = URI.create("/api/students/%d/enrollments/%d/requests/%d"
                .formatted(studentId, sectionId, ticket.ticketNo()));
        HttpStatus status = ticket.state() == SelectionState.PENDING ? HttpStatus.ACCEPTED : HttpStatus.OK;
        var response = ResponseEntity.status(status).location(location).cacheControl(CacheControl.noStore());
        if (ticket.state() == SelectionState.PENDING) {
            response.header(HttpHeaders.RETRY_AFTER, ""+retrySeconds);
        }
        return response.body(ticket);
    }
}
