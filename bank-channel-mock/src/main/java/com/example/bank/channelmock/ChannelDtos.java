package com.example.bank.channelmock;

/** A05 模拟渠道 DTO。EnvelopeWire：签封报文外层；Stored：持久化幂等结果（仅掩码与摘要，绝无明文收款引用）。 */
public final class ChannelDtos {
    private ChannelDtos() {
    }

    public record EnvelopeWire(String envelope) {
    }

    public record Stored(String channelRequestNo, String digest, String channelResultNo, String status, long amountFen,
                         String currency, String payeeRefMask) {
    }
}
