package com.example.bank.ledger.posting;

/** 内部记账分录行：方向（DEBIT/CREDIT）、金额（分，恒正）、币种。 */
public record InternalPostingLine(
        String accountId,
        String side,
        long amountFen,
        String currency) {
}
