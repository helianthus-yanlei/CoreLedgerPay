package com.example.bank.payment;

import com.example.bank.contracts.PayrollBatchEvent;

import java.time.Instant;
import java.util.UUID;

/** Per-call local transaction context. It contains synthetic business data and is never persisted as a whole. */
public final class PayrollAcceptanceContext {
    private final UpstreamPayrollAdapter.UpstreamBatch batch;
    private final String tenantId;
    private final String fingerprint;
    private final String batchNo;
    private final String businessKey;
    private final String traceId;
    private final String eventId;
    private final String occurredAt;
    private String transactionId;
    private PayrollTxOutcome outcome = PayrollTxOutcome.UNKNOWN;
    private String rejectCode;
    private String rejectMessage;

    public PayrollAcceptanceContext(UpstreamPayrollAdapter.UpstreamBatch batch, String tenantId, String fingerprint,
                                    String traceId, Instant now) {
        this.batch = batch;
        this.tenantId = tenantId;
        this.fingerprint = fingerprint;
        this.batchNo = com.example.bank.contracts.PayrollProtocol.batchNo(tenantId, batch.clientBatchNo());
        this.businessKey = com.example.bank.contracts.PayrollProtocol.businessKey(tenantId, batch.clientBatchNo());
        this.traceId = traceId;
        this.eventId = UUID.randomUUID().toString();
        this.occurredAt = now.toString();
    }

    public UpstreamPayrollAdapter.UpstreamBatch getBatch() { return batch; }
    public String getTenantId() { return tenantId; }
    public String getFingerprint() { return fingerprint; }
    public String getBatchNo() { return batchNo; }
    public String getBusinessKey() { return businessKey; }
    public String getTraceId() { return traceId; }
    public String getTransactionId() { return transactionId; }
    public String transactionId() { return transactionId; }
    public String businessKey() { return businessKey; }
    public String eventId() { return eventId; }
    public void setTransactionId(String transactionId) { this.transactionId = transactionId; }
    public PayrollTxOutcome outcome() { return outcome; }
    public void outcome(PayrollTxOutcome outcome) { this.outcome = outcome; }
    public String rejectCode() { return rejectCode; }
    public String rejectMessage() { return rejectMessage; }
    public void reject(String code, String message) { this.rejectCode = code; this.rejectMessage = message; }

    public PayrollBatchEvent event() {
        return new PayrollBatchEvent(com.example.bank.contracts.PayrollProtocol.SCHEMA_VERSION,
                com.example.bank.contracts.PayrollProtocol.EVENT_ACCEPTED, eventId, tenantId, batchNo, businessKey,
                batch.currency(), batch.totalCount(), batch.totalFen(), traceId, occurredAt);
    }
}
