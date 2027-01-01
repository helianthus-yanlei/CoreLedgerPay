package com.example.bank.payment;

/** A05 支付适配安全错误（统一 code/message/traceId/bizNo/retryable；不含明文、密文、密钥）。 */
public class PaymentException extends RuntimeException {
    private final int status;
    private final String code;
    private final boolean retryable;

    public PaymentException(int status, String code, String message, boolean retryable) {
        super(message);
        this.status = status;
        this.code = code;
        this.retryable = retryable;
    }

    public int getStatus() { return status; }
    public String getCode() { return code; }
    public boolean isRetryable() { return retryable; }
}
