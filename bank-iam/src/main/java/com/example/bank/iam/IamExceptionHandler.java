package com.example.bank.iam;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.UUID;
import java.util.regex.Pattern;

/** 统一错误：IamException、不可读请求体与未预期内部异常（500 安全错误，不回显底层消息）。 */
@RestControllerAdvice
public class IamExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(IamExceptionHandler.class);
    private static final Pattern TRACE = Pattern.compile("[A-Za-z0-9._-]{1,64}");

    @ExceptionHandler(IamException.class)
    public ResponseEntity<ApiError> handleIam(IamException ex) {
        return ResponseEntity.status(ex.getStatus()).body(new ApiError(ex.getCode(), ex.getMessage(), ex.getTraceId(), null, ex.isRetryable()));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiError> handleUnreadable(HttpServletRequest request) {
        return ResponseEntity.badRequest().body(new ApiError("INVALID_REQUEST", "请求体不是合法 JSON 或字段类型不匹配", trace(request), null, false));
    }

    @ExceptionHandler(RuntimeException.class)
    public ResponseEntity<ApiError> handleUnexpected(RuntimeException ex, HttpServletRequest request) {
        String trace = trace(request);
        log.error("iam internal error traceId={} causeType={}", trace, ex.getClass().getName());
        return ResponseEntity.status(500).body(new ApiError("IAM_INTERNAL_ERROR", "身份服务内部错误，请稍后以同一请求重试或联系管理员", trace, null, true));
    }

    private String trace(HttpServletRequest request) {
        String header = request.getHeader("X-Trace-Id");
        return header != null && TRACE.matcher(header).matches() ? header : UUID.randomUUID().toString();
    }
}
