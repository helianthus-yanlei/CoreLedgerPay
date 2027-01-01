package com.example.bank.payment;

/** Read-only payer-account verification through the trusted ledger API. */
public interface LedgerAccountClient {
    AccountSnapshot getAccount(String bearerToken, String accountId);

    record AccountSnapshot(String accountId, String currency, String status) {
    }
}
