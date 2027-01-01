package com.example.bank.ledger.service.command;

/** 零余额开户命令（幂等键：clientId + ACCOUNT_OPEN + requestNo）。 */
public record OpenAccountCommand(
        String clientId,
        String customerId,
        String productCode,
        String currency,
        String requestNo,
        String traceId) {
}
