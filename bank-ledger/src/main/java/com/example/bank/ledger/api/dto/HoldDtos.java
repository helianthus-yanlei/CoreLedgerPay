package com.example.bank.ledger.api.dto;

import com.example.bank.ledger.support.StrictFenDeserializer;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

import java.time.OffsetDateTime;

/** A02 人工冻结与解冻 HTTP 契约。 */
public final class HoldDtos {

    private HoldDtos() {
    }

    public record CreateHoldRequest(String holdNo, String accountId,
                                    @JsonDeserialize(using = StrictFenDeserializer.class) Long amountFen, String currency,
                                    String reason, String approvalRef) {
    }

    public record ReleaseHoldRequest(String requestNo, String reason, String approvalRef) {
    }

    public record HoldResponse(String holdNo, String accountId, long amountFen, String currency, String holdType,
                               String state, String reason, String approvalRef, boolean replayed,
                               OffsetDateTime createdAt, OffsetDateTime updatedAt) {
    }
}
