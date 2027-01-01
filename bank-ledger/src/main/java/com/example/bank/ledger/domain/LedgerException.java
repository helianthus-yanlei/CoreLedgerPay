package com.example.bank.ledger.domain;

/**
 * 账务服务的业务异常：携带 HTTP 状态、稳定业务码、业务号与可重试标记。
 */
public class LedgerException extends RuntimeException {

    private final int status;
    private final String code;
    private final String bizNo;
    private final boolean retryable;

    public LedgerException(int status, String code, String message, String bizNo, boolean retryable) {
        super(message);
        this.status = status;
        this.code = code;
        this.bizNo = bizNo;
        this.retryable = retryable;
    }

    public static LedgerException invalid(String message, String bizNo) {
        return new LedgerException(400, "INVALID_REQUEST", message, bizNo, false);
    }

    public static LedgerException invalid(String code, String message, String bizNo) {
        return new LedgerException(400, code, message, bizNo, false);
    }

    public static LedgerException amountOutOfRange(String message, String bizNo) {
        return new LedgerException(400, "AMOUNT_OUT_OF_RANGE", message, bizNo, false);
    }

    public static LedgerException notFound(String code, String message) {
        return new LedgerException(404, code, message, null, false);
    }

    public static LedgerException conflict(String message, String bizNo) {
        return new LedgerException(409, "IDEMPOTENCY_CONFLICT", message, bizNo, false);
    }

    public static LedgerException rejected(String code, String message, String bizNo) {
        return new LedgerException(422, code, message, bizNo, false);
    }

    public static LedgerException forbidden(String code, String message, String bizNo) {
        return new LedgerException(403, code, message, bizNo, false);
    }

    public int getStatus() {
        return status;
    }

    public String getCode() {
        return code;
    }

    public String getBizNo() {
        return bizNo;
    }

    public boolean isRetryable() {
        return retryable;
    }
}
