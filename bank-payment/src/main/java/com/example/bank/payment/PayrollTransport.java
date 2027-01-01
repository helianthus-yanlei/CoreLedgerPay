package com.example.bank.payment;

import com.example.bank.contracts.PayrollBatchEvent;

/** Transactional acceptance and same-key recovery transport abstraction. */
public interface PayrollTransport {
    PayrollTxOutcome sendInTransaction(PayrollAcceptanceContext context);

    void sendRedelivery(PayrollBatchEvent event);
}
