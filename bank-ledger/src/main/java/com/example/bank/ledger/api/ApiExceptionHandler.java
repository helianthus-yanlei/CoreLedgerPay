package com.example.bank.ledger.api;

import com.example.bank.ledger.api.dto.ErrorResponse;
import com.example.bank.ledger.domain.LedgerException;
import com.example.bank.ledger.domain.TransferOutcomeUnknownException;
import com.example.bank.ledger.support.RequestIds;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.UUID;
import java.util.regex.Pattern;

/** 统一错误响应：只处理本模块定义的业务异常与不可读请求体；其余框架异常保持 Spring Boot 默认语义。 */
@RestControllerAdvice
public class ApiExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);
    private static final Pattern TRACE = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final String TRACE_HEADER = "X-Trace-Id";

    @ExceptionHandler(LedgerException.class)
    public ResponseEntity<ErrorResponse> handleLedgerException(LedgerException ex, HttpServletRequest request) {
        String traceId = resolveTrace(request);
        if (ex.getStatus() >= 500) {
            log.error("ledger error traceId={} code={}", traceId, ex.getCode(), ex);
        }
        return ResponseEntity.status(ex.getStatus())
                .body(new ErrorResponse(ex.getCode(), ex.getMessage(), traceId, ex.getBizNo(), ex.isRetryable()));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ErrorResponse> handleUnreadableBody(HttpMessageNotReadableException ex,
                                                              HttpServletRequest request) {
        return ResponseEntity.badRequest()
                .body(new ErrorResponse("INVALID_REQUEST", "请求体不是合法 JSON 或字段类型不匹配",
                        resolveTrace(request), null, false));
    }

    /**
     * A03-R1 P1-02：转账处理过程中未预期的内部异常（事务已回滚或结果未知）。返回统一、安全的 5xx 业务错误：
     * 稳定错误码、可追踪 traceId、原业务号与 retryable；不回显底层 SQL/异常消息，不断言失败、不建议更换业务号。
     */
    @ExceptionHandler(TransferOutcomeUnknownException.class)
    public ResponseEntity<ErrorResponse> handleTransferOutcomeUnknown(TransferOutcomeUnknownException ex) {
        log.error("transfer outcome unknown traceId={} bizNoPresent={} causeType={}",
                ex.getTraceId(), ex.getBizNo() != null, ex.getCauseType());
        return ResponseEntity.status(500)
                .body(new ErrorResponse("TRANSFER_OUTCOME_UNKNOWN",
                        "转账处理发生内部异常，结果未知；请使用原业务号与同一调用方查询交易结果，确认未入账后再以原业务号安全重试，切勿更换业务号",
                        ex.getTraceId(), ex.getBizNo(), true));
    }

    private String resolveTrace(HttpServletRequest request) {
        String header = request.getHeader(TRACE_HEADER);
        if (header != null && TRACE.matcher(header).matches()) {
            return header;
        }
        return UUID.randomUUID().toString();
    }
}
