package com.example.payments.processing;

/**
 * Why a payment was rejected, as ISO 20022 status reason codes: the codes a pacs.002 status report
 * carries back to the sender. Banks and their clients already know them, so we do not invent our own.
 */
public enum RejectReason {
    AC01("debtor account is not held at this bank"), // IncorrectAccountNumber
    AC04("debtor account is closed"),                 // ClosedAccountNumber
    AC06("debtor account is blocked"),                // BlockedAccount
    AM03("currency not allowed for this account"),    // NotAllowedCurrency
    AM04("insufficient funds");                       // InsufficientFunds

    private final String text;

    RejectReason(String text) {
        this.text = text;
    }

    /** What the payment row and the API show, e.g. "AM04: insufficient funds" (fits the 64-character column). */
    public String statusReason() {
        return name() + ": " + text;
    }
}
