package com.example.bank.iam;

/** IAM 业务错误（统一响应 code/message/traceId/retryable；不含底层细节）。 */
public class IamException extends RuntimeException {
    private final int status;
    private final String code;
    private final String traceId;
    private final boolean retryable;

    public IamException(int status, String code, String message, String traceId, boolean retryable) {
        super(message);
        this.status = status;
        this.code = code;
        this.traceId = traceId;
        this.retryable = retryable;
    }
    public int getStatus() { return status; }
    public String getCode() { return code; }
    public String getTraceId() { return traceId; }
    public boolean isRetryable() { return retryable; }
}
