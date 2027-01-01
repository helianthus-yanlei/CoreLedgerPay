package com.example.bank.channelmock;

/** A05 模拟渠道安全错误（统一 code/message/retryable；不含载荷、明文或密钥）。 */
public class ChannelException extends RuntimeException {
    private final int status;
    private final String code;
    private final boolean retryable;

    public ChannelException(int status, String code, String message, boolean retryable) {
        super(message);
        this.status = status;
        this.code = code;
        this.retryable = retryable;
    }

    public int getStatus() { return status; }
    public String getCode() { return code; }
    public boolean isRetryable() { return retryable; }
}
