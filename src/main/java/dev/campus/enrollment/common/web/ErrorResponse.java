package dev.campus.enrollment.common.web;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.Map;

/**
 * 统一错误体。{@code detail} 是可选的机器可读明细（满额数字、冲突课程、限流配额），
 * 为空时不序列化，保持既有响应不变。
 */
public record ErrorResponse(String code, String message,
        @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, Object> detail) {

    public ErrorResponse(String code, String message) {
        this(code, message, Map.of());
    }
}
