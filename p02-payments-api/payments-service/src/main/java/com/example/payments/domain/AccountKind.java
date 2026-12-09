package com.example.payments.domain;

/**
 * CUSTOMER: a client's account, identified by its IBAN. CLEARING: the bank's own technical account, one
 * per currency, that collects payments leaving the bank until the clearing system settles them.
 */
public enum AccountKind {
    CUSTOMER,
    CLEARING
}
