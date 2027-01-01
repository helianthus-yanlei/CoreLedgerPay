package com.example.bank.payment;

/** Result of the local transaction attached to an accepted half message. */
public enum PayrollTxOutcome {
    ACCEPTED, REPLAYED, REJECTED, UNKNOWN
}
