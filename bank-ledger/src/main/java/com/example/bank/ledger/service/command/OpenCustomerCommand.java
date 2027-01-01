package com.example.bank.ledger.service.command;

/** 开立客户档案命令（幂等键：clientId + CUSTOMER_OPEN + requestNo）。 */
public record OpenCustomerCommand(
        String clientId,
        String customerType,
        String credentialRef,
        String requestNo,
        String traceId) {
}
