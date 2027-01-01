package com.example.bank.ledger.api.dto;

import java.time.OffsetDateTime;

/**
 * 账户响应（金额单位：分）。availableFen = bookFen - frozenFen。
 * accountNo 为对外掩码展示（保留前 2 位与后 4 位，其余为 *），完整账号不在任何 HTTP 响应中出现；
 * 后续操作统一使用 accountId。
 */
public record AccountResponse(
        String accountId,
        String accountNo,
        String ownerType,
        String customerId,
        String productCode,
        String currency,
        String subjectCode,
        String normalSide,
        long bookFen,
        long frozenFen,
        long availableFen,
        String status,
        long version,
        boolean replayed,
        OffsetDateTime createdAt) {
}
