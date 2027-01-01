package com.example.bank.iam;

/** 统一错误响应（code、message、traceId、bizNo、retryable）。 */
public record ApiError(String code, String message, String traceId, String bizNo, boolean retryable) {
}
