package com.example.bank.payment;

import com.fasterxml.jackson.databind.JsonNode;

/** A05 支付模拟接口 DTO（payeeRef 为合成敏感收款引用，响应只回掩码）。 */
public final class PaymentDtos {
    private PaymentDtos() {
    }

    public record PaymentRequest(String channelRequestNo, String payeeRef, JsonNode amountFen, String currency) {
    }

    public record PaymentResult(String channelRequestNo, String status, String channelResultNo, String payeeRefMask,
                                Long amountFen, String currency) {
    }

    public record EnvelopeWire(String envelope) {
    }
}
