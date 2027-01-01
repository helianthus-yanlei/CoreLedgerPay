package com.example.bank.ledger.api.dto;

/** POST /v1/customers 请求体（字段见 docs/00-core.md 第 4 节）。 */
public record OpenCustomerRequest(
        String customerType,
        String credentialRef,
        String requestNo) {
}
