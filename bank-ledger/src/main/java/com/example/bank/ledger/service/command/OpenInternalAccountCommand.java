package com.example.bank.ledger.service.command;

/**
 * 开立银行内部科目账户命令（仅服务内调用，不经 HTTP 暴露）。
 * 用于内部记账的对应方科目，例如 1002 清算资金、1001 库存现金、2101 待清算应付。
 */
public record OpenInternalAccountCommand(
        String clientId,
        String subjectCode,
        String currency,
        String requestNo,
        String traceId) {
}
