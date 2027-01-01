package com.example.bank.ledger.api.dto;

import java.time.OffsetDateTime;

/** 账户余额响应（GET /v1/accounts/{id}/balance），时间为带偏移的查询时刻。 */
public record BalanceResponse(
        String accountId,
        String currency,
        long bookFen,
        long frozenFen,
        long availableFen,
        OffsetDateTime queriedAt) {
}
