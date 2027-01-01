package com.example.bank.ledger.api.dto;

import com.example.bank.ledger.support.StrictFenDeserializer;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

import java.time.LocalDate;
import java.time.OffsetDateTime;

/** A03 行内转账 HTTP 契约（00-core 第 4 节：transferNo、payerAccountId、payeeRef、amountFen、currency）。 */
public final class TransferDtos {

    private TransferDtos() {
    }

    public record TransferRequest(String transferNo, String payerAccountId, String payeeRef,
                                  @JsonDeserialize(using = StrictFenDeserializer.class) Long amountFen,
                                  String currency) {
    }

    /** 行内转账成功结果；payeeAccountId 为按 payeeRef 解析出的收款账户 ID（对外均为合成 accountId，不含账号全号）。 */
    public record TransferResponse(String transferNo, String status, String journalNo, LocalDate bizDate,
                                   String payerAccountId, String payeeAccountId, long amountFen, String currency,
                                   boolean replayed, OffsetDateTime recordedAt) {
    }
}
