package com.example.bank.payment;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/** A05 统一安全错误：不输出请求载荷、明文敏感引用、密文或密钥；异常泛化处理仅记录 trace 与异常类型。 */
@RestControllerAdvice
public class PaymentExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(PaymentExceptionHandler.class);
    private static final Pattern TRACE = Pattern.compile("[A-Za-z0-9._-]{1,64}");

    @ExceptionHandler(PaymentException.class)
    public ResponseEntity<Map<String, Object>> handlePayment(PaymentException ex, HttpServletRequest request) {
        String trace = trace(request);
        log.warn("PAYMENT_REJECT traceId={} status={} code={} message={}", trace, ex.getStatus(), ex.getCode(), ex.getMessage());
        return ResponseEntity.status(ex.getStatus()).body(body(ex.getCode(), ex.getMessage(), trace, ex.isRetryable()));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, Object>> unreadable(HttpServletRequest request) {
        return ResponseEntity.badRequest().body(body("INVALID_REQUEST", "请求体不是合法 JSON 或字段类型不匹配", trace(request), false));
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<Map<String, Object>> typeMismatch(HttpServletRequest request) {
        return ResponseEntity.badRequest().body(body("INVALID_REQUEST", "查询参数类型非法", trace(request), false));
    }

    @ExceptionHandler(RuntimeException.class)
    public ResponseEntity<Map<String, Object>> unexpected(RuntimeException ex, HttpServletRequest request) {
        String trace = trace(request);
        log.error("payment internal error traceId={} causeType={}", trace, ex.getClass().getName());
        return ResponseEntity.status(500).body(body("PAYMENT_INTERNAL_ERROR", "支付服务内部错误，结果未知；请按原 channelRequestNo 查单", trace, true));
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
