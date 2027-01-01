package com.example.bank.ledger.domain;

/**
 * A03-R1 P1-02：转账处理过程中出现未预期的内部异常。对客户端而言处理结果未知（可能已回滚，也可能已提交），
 * 必须返回统一、安全的 5xx 业务错误（code=TRANSFER_OUTCOME_UNKNOWN、traceId、原 bizNo），
 * 不泄露底层 SQL/异常细节，也不得断言失败并建议更换业务号；客户端应以原业务号 + 同一调用方查单或安全重试。
 */
public class TransferOutcomeUnknownException extends RuntimeException {

    private final String bizNo;
    private final String traceId;
    private final String causeType;

    public TransferOutcomeUnknownException(String bizNo, String traceId, String causeType) {
        super("transfer outcome unknown");
        this.bizNo = bizNo;
        this.traceId = traceId;
        this.causeType = causeType;
    }

    public String getBizNo() {
        return bizNo;
    }

    public String getTraceId() {
        return traceId;
    }

    public String getCauseType() {
        return causeType;
    }
}
