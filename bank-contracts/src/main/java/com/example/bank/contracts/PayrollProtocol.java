package com.example.bank.contracts;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

/**
 * A06 代发跨服务协议常量与确定性标识。
 * 业务键只由认证租户和企业批次号派生；同一请求即使换 traceId/nonce 仍落到同一业务键。
 */
public final class PayrollProtocol {

    public static final String SCHEMA_VERSION = "A06-PAYROLL-1";
    public static final String TOPIC = "BANK_PAYROLL_BATCH_V1";
    public static final String PRODUCER_GROUP = "bank-payment-payroll-tx-v1";
    public static final String CONSUMER_GROUP = "bank-payment-payroll-distributor-v1";
    public static final String TAG = "PAYROLL_BATCH";
    public static final String EVENT_ACCEPTED = "BATCH_ACCEPTED";
    public static final String EVENT_REDELIVER = "BATCH_REDELIVER";

    private PayrollProtocol() {
    }

    public static String batchNo(String tenantId, String clientBatchNo) {
        if (tenantId == null || tenantId.isBlank() || clientBatchNo == null || clientBatchNo.isBlank()) {
            throw new IllegalArgumentException("tenantId/clientBatchNo required");
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(("payroll-batch\n" + tenantId + "\n" + clientBatchNo).getBytes(StandardCharsets.UTF_8));
            return "PB-" + HexFormat.of().withUpperCase().formatHex(digest).substring(0, 24);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public static String businessKey(String tenantId, String clientBatchNo) {
        if (tenantId == null || tenantId.isBlank() || clientBatchNo == null || clientBatchNo.isBlank()) {
            throw new IllegalArgumentException("tenantId/clientBatchNo required");
        }
        return tenantId + "#" + clientBatchNo;
    }
}
