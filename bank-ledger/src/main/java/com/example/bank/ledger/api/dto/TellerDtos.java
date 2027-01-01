package com.example.bank.ledger.api.dto;

import com.example.bank.ledger.support.StrictFenDeserializer;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

import java.time.LocalDate;
import java.time.OffsetDateTime;

/** A02 柜员钱箱与班次 HTTP 契约。 */
public final class TellerDtos {

    private TellerDtos() {
    }

    public record CreateTillRequest(String tellerId, String currency, String requestNo) {
    }

    public record TillResponse(String tillId, String tellerId, String currency, String cashAccountId,
                               String cashAccountNo, String status, long cashBookFen, long cashFrozenFen,
                               long cashAvailableFen, String activeSessionId, boolean replayed,
                               OffsetDateTime createdAt) {
    }

    public record OpenSessionRequest(String tellerId, LocalDate bizDate, String requestNo) {
    }

    public record SessionResponse(String sessionId, String tillId, String tellerId, LocalDate bizDate,
                                  String status, OffsetDateTime openedAt, boolean replayed) {
    }

    public record CloseSessionRequest(String sessionId,
                                      @JsonDeserialize(using = StrictFenDeserializer.class) Long countedFen,
                                      String requestNo) {
    }

    public record CloseSessionResponse(String countId, String tillId, String sessionId, long countedFen,
                                       long bookFen, long differenceFen, String discrepancyId, String status,
                                       OffsetDateTime closedAt, boolean replayed) {
    }
}
