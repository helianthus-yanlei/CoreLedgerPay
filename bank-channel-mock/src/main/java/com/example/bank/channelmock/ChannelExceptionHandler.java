package com.example.bank.channelmock;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/** A05 统一安全错误：不回显请求载荷/密文/明文收款引用/密钥；未预期异常只记录 traceId 与异常类型。 */
@RestControllerAdvice
public class ChannelExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ChannelExceptionHandler.class);
    private static final Pattern TRACE = Pattern.compile("[A-Za-z0-9._-]{1,64}");

    @ExceptionHandler(ChannelException.class)
    public ResponseEntity<Map<String, Object>> handleChannel(ChannelException ex, HttpServletRequest request) {
        return ResponseEntity.status(ex.getStatus()).body(body(ex.getCode(), ex.getMessage(), trace(request), ex.isRetryable()));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, Object>> unreadable(HttpServletRequest request) {
        return ResponseEntity.badRequest().body(body("INVALID_REQUEST", "请求体不是合法 JSON 或字段类型不匹配", trace(request), false));
    }

    @ExceptionHandler(RuntimeException.class)
    public ResponseEntity<Map<String, Object>> unexpected(RuntimeException ex, HttpServletRequest request) {
        String trace = trace(request);
        log.error("channel internal error traceId={} causeType={}", trace, ex.getClass().getName());
        return ResponseEntity.status(500).body(body("CHANNEL_INTERNAL_ERROR", "模拟渠道内部错误；请使用原 channelRequestNo 查单", trace, true));
    }

    private Map<String, Object> body(String code, String message, String traceId, boolean retryable) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", code);
        m.put("message", message);
        m.put("traceId", traceId);
        m.put("bizNo", null);
        m.put("retryable", retryable);
        return m;
    }

    private String trace(HttpServletRequest request) {
        String h = request.getHeader("X-Trace-Id");
        return h != null && TRACE.matcher(h).matches() ? h : UUID.randomUUID().toString();
    }
}
