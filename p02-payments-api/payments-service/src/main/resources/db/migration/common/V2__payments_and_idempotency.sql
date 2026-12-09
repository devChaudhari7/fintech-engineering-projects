-- V2: payments and idempotency records.

CREATE TABLE payment (
    id                       UUID                     PRIMARY KEY,
    -- The OAuth2 client that submitted the payment (the token's "azp" claim). Every read filters on it,
    -- so a client can never see another client's payments.
    client_id                VARCHAR(64)              NOT NULL,
    status                   VARCHAR(16)              NOT NULL,
    -- Why a payment was rejected, as a code: INSUFFICIENT_FUNDS, ACCOUNT_BLOCKED, UNPROCESSED_AT_EOD ...
    status_reason            VARCHAR(64),
    debtor_name              VARCHAR(140)             NOT NULL,
    debtor_iban              VARCHAR(34)              NOT NULL,
    debtor_bic               VARCHAR(11)              NOT NULL,
    creditor_name            VARCHAR(140)             NOT NULL,
    creditor_iban            VARCHAR(34)              NOT NULL,
    creditor_bic             VARCHAR(11)              NOT NULL,
    amount                   NUMERIC(21, 3)           NOT NULL,
    currency                 VARCHAR(3)               NOT NULL,
    remittance_information   VARCHAR(140),
    -- What the client asked for, and what the cut-off and the calendar made of it.
    requested_execution_date DATE                     NOT NULL,
    execution_date           DATE                     NOT NULL,
    correlation_id           VARCHAR(64),
    version                  BIGINT                   NOT NULL DEFAULT 0,
    created_at               TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at               TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT ck_payment_status CHECK (status IN ('RECEIVED', 'VALIDATED', 'BOOKED', 'REJECTED')),
    CONSTRAINT ck_payment_amount_positive CHECK (amount > 0),
    CONSTRAINT ck_payment_execution_not_before_requested CHECK (execution_date >= requested_execution_date)
);

-- The catch-up scheduler and the end-of-day job look for unfinished payments by status and date.
CREATE INDEX ix_payment_status_execution_date ON payment (status, execution_date);

CREATE TABLE idempotency_record (
    client_id       VARCHAR(64)              NOT NULL,
    idempotency_key VARCHAR(64)              NOT NULL,
    -- SHA-256 of the normalised request, in hex. "Same key, different body" is found by comparing it.
    request_hash    VARCHAR(64)              NOT NULL,
    -- IN_PROGRESS while the first request runs; COMPLETED once its response is stored below.
    state           VARCHAR(16)              NOT NULL,
    -- No foreign key to payment: the record is written first, in the same transaction, to claim the key
    -- before any work is done.
    payment_id      UUID,
    response_status INTEGER,
    response_body   VARCHAR(8000),
    created_at      TIMESTAMP WITH TIME ZONE NOT NULL,
    completed_at    TIMESTAMP WITH TIME ZONE,
    -- The primary key IS the protection against a race: two requests with the same key both try to
    -- insert this row, and the database lets exactly one of them succeed. A check in Java ("does the key
    -- exist?") cannot do that: both requests can pass the check before either one inserts.
    CONSTRAINT pk_idempotency_record PRIMARY KEY (client_id, idempotency_key),
    CONSTRAINT ck_idempotency_state CHECK (state IN ('IN_PROGRESS', 'COMPLETED')),
    CONSTRAINT ck_idempotency_completed_has_response
        CHECK (state = 'IN_PROGRESS' OR (response_status IS NOT NULL AND response_body IS NOT NULL))
);
