package com.example.bank.contracts;

import java.util.UUID;

/**
 * A06 批次受理/补投事务消息协议。消息只携带批次引用和汇总数据，不包含付款账户、收款引用、
 * 凭据或任何可还原敏感信息；消费端以租户+batchNo读取本库唯一明细和任务。
 */
public record PayrollBatchEvent(
        String schemaVersion,
        String eventType,
        String eventId,
        String tenantId,
        String batchNo,
        String businessKey,
        String currency,
        int totalCount,
        long totalFen,
        String traceId,
        String occurredAt) {

    public static PayrollBatchEvent accepted(String eventId, String tenantId, String clientBatchNo, String batchNo,
                                             String currency, int totalCount, long totalFen, String traceId, String occurredAt) {
        return new PayrollBatchEvent(PayrollProtocol.SCHEMA_VERSION, PayrollProtocol.EVENT_ACCEPTED,
                eventId == null ? UUID.randomUUID().toString() : eventId, tenantId, batchNo,
                PayrollProtocol.businessKey(tenantId, clientBatchNo), currency, totalCount, totalFen, traceId, occurredAt);
    }

    public static PayrollBatchEvent redelivery(String eventId, String tenantId, String clientBatchNo, String batchNo,
                                               String currency, int totalCount, long totalFen, String traceId, String occurredAt) {
        return new PayrollBatchEvent(PayrollProtocol.SCHEMA_VERSION, PayrollProtocol.EVENT_REDELIVER,
                eventId == null ? UUID.randomUUID().toString() : eventId, tenantId, batchNo,
                PayrollProtocol.businessKey(tenantId, clientBatchNo), currency, totalCount, totalFen, traceId, occurredAt);
    }
}
