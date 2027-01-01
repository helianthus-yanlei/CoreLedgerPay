package com.example.bank.ledger.api.dto;

/** 统一错误响应（docs/00-core.md 错误约定：code、message、traceId、bizNo、retryable）。 */
public record ErrorResponse(
        String code,
        String message,
        String traceId,
        String bizNo,
        boolean retryable) {
}
