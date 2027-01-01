package com.example.bank.ledger.api.dto;

import com.example.bank.ledger.support.StrictFenDeserializer;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

import java.time.LocalDate;
import java.time.OffsetDateTime;

/** A02 柜面现金存取、交付确认与交易查询 HTTP 契约。 */
public final class CashDtos {

    private CashDtos() {
    }

    public record CashSlipRequest(String slipNo, String accountId,
                                  @JsonDeserialize(using = StrictFenDeserializer.class) Long amountFen, String sessionId,
                                  String authorizationRef) {
    }

    public record DeliveryConfirmRequest(String requestNo, String outcome, String confirmationRef) {
    }

    public record CashSlipResponse(String slipNo, String slipType, String journalNo, LocalDate bizDate,
                                   String status, String deliveryState, String deliveryConfirmedRef,
                                   boolean manualReviewRequired, String discrepancyId, String deliveryExplanation,
                                   String accountId, String sessionId, String tillId, long amountFen,
                                   String currency, boolean replayed, OffsetDateTime createdAt) {
    }

    public record TransactionResponse(String bizNo, String businessType, String status, String journalNo,
                                      LocalDate bizDate, String deliveryState, String deliveryConfirmedRef,
                                      boolean manualReviewRequired, String discrepancyId, String deliveryExplanation,
                                      String originalJournalNo, String reversalJournalNo) {
    }
}
