package dev.campus.enrollment.common.web;

import dev.campus.enrollment.common.exception.EnrollmentProblem;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@RestControllerAdvice
class ApiErrors {
    @ExceptionHandler(EnrollmentProblem.class)
    ResponseEntity<ErrorResponse> domain(EnrollmentProblem problem) {
        var response = ResponseEntity.status(problem.status()).cacheControl(CacheControl.noStore());
        if (problem.status() == HttpStatus.SERVICE_UNAVAILABLE) response.header(HttpHeaders.RETRY_AFTER, "2");
        return response.body(new ErrorResponse(problem.code(), problem.getMessage()));
    }

    @ExceptionHandler({TransientDataAccessException.class, CannotGetJdbcConnectionException.class,
            CannotCreateTransactionException.class})
    ResponseEntity<ErrorResponse> busy() {
        return ResponseEntity.status(503).cacheControl(CacheControl.noStore()).header(HttpHeaders.RETRY_AFTER, "2")
                .body(new ErrorResponse("DATABASE_BUSY", "服务暂忙，请稍后用原请求键重试"));
    }

    @ExceptionHandler({MethodArgumentNotValidException.class, HandlerMethodValidationException.class,
            HttpMessageNotReadableException.class, MissingRequestHeaderException.class,
            MethodArgumentTypeMismatchException.class})
    ResponseEntity<ErrorResponse> validation() {
        return ResponseEntity.badRequest().body(new ErrorResponse("INVALID_INPUT", "请检查必填字段、格式和数值范围"));
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    ResponseEntity<ErrorResponse> duplicate() {
        return ResponseEntity.status(409).body(new ErrorResponse("DATA_CONFLICT", "账号、课程编号重复，或数据已被引用"));
    }
}
