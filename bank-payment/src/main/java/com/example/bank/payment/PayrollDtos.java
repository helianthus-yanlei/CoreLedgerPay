package com.example.bank.payment;

import java.time.OffsetDateTime;
import java.util.List;

/** A06 API views. Only masks and aggregate counts leave the service; payee references never do. */
public final class PayrollDtos {
    private PayrollDtos() {
    }

    public record PayrollBatchResponse(
            String batchNo, String clientBatchNo, String status, String distributionStatus,
            int totalCount, long totalFen, String currency,
            int acceptedCount, int distributedCount, int pendingDistributionCount, int pendingPaymentCount,
            int paidCount, int failedCount, int unknownCount,
            boolean replayed, String queryUrl, String itemsUrl,
            OffsetDateTime acceptedAt, OffsetDateTime updatedAt) {
    }

    public record PayrollItemView(
            String itemNo, String status, long amountFen, String currency, String payeeRefMask,
            String failureReason, String voucherRef) {
    }

    public record PayrollItemsResponse(
            String batchNo, List<PayrollItemView> items, String nextCursor, boolean hasMore, int limit,
            String statusFilter) {
    }
}
