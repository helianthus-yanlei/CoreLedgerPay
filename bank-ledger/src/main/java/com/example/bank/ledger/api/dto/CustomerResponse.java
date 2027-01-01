package com.example.bank.ledger.api.dto;

import java.time.OffsetDateTime;

/** 客户响应：不回显证件引用。replayed=true 表示本次为同一业务号的重放。 */
public record CustomerResponse(
        String customerId,
        String customerType,
        String status,
        boolean replayed,
        OffsetDateTime createdAt,
        String credentialMask) {
}
