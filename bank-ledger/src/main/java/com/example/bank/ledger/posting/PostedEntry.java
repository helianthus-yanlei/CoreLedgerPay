package com.example.bank.ledger.posting;

/** 已落库的记账分录。 */
public record PostedEntry(
        int lineNo,
        String accountId,
        String side,
        long amountFen,
        int sign,
        String currency) {
}
