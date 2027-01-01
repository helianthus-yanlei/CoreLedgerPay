package com.example.bank.ledger.api.dto;

/** POST /v1/accounts 请求体（字段见 docs/00-core.md 第 4 节）。 */
public record OpenAccountRequest(
        String customerId,
        String productCode,
        String currency,
        String requestNo) {
}
