package dev.campus.enrollment.common.exception;

import org.springframework.http.HttpStatus;

import java.util.Map;

/**
 * 业务拒绝。除了机器可读的 {@code code}，还带一份结构化 {@code detail}，
 * 用来回答用户真正关心的问题：「我为什么没选上」——满在多少座、撞了哪门课、差几个学分。
 */
public final class EnrollmentProblem extends RuntimeException {
    private final HttpStatus status;
    private final String code;
    private final Map<String, Object> detail;

    public EnrollmentProblem(HttpStatus status, String code, String message) {
        this(status, code, message, Map.of());
    }

    public EnrollmentProblem(HttpStatus status, String code, String message, Map<String, Object> detail) {
        super(message);
        this.status = status;
        this.code = code;
        this.detail = detail == null ? Map.of() : Map.copyOf(detail);
    }

    public HttpStatus status() {
        return status;
    }

    public String code() {
        return code;
    }

    /** 结构化原因，序列化后直接给前端/申诉工单用。没有附加信息时是空 Map。 */
    public Map<String, Object> detail() {
        return detail;
    }
}
