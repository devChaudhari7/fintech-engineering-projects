-- Events leave the service through an outbox; a reporting consumer counts them; the end-of-day job marks
-- payments that were still not finished at the end of their execution date.

-- Transactional outbox. A payment and its PaymentCreated event are written in the same transaction, so
-- either both exist or neither does. The relay publishes unpublished rows to Kafka, then sets published_at.
-- If it stops between the two, the event is sent again later: consumers must ignore duplicates.
CREATE TABLE outbox_event (
    id            UUID                     NOT NULL,    -- the event id: consumers de-duplicate on it
    aggregate_id  UUID                     NOT NULL,    -- the payment id: the Kafka message key
    event_type    VARCHAR(64)              NOT NULL,
    topic         VARCHAR(128)             NOT NULL,
    payload       VARCHAR(4000)            NOT NULL,    -- the event as JSON
    created_at    TIMESTAMP WITH TIME ZONE NOT NULL,
    published_at  TIMESTAMP WITH TIME ZONE,             -- NULL until Kafka has acknowledged it
    attempts      INTEGER                  NOT NULL DEFAULT 0,
    last_error    VARCHAR(500),
    CONSTRAINT pk_outbox_event PRIMARY KEY (id),
    CONSTRAINT ck_outbox_event_attempts CHECK (attempts >= 0)
);

-- The relay's question every half second: "what is not published yet, oldest first?"
CREATE INDEX ix_outbox_event_pending ON outbox_event (published_at, created_at);

-- The consumer's memory. Kafka delivers at least once, so the same event can arrive twice; the primary
-- key lets the first delivery in and makes the second a no-op.
CREATE TABLE processed_event (
    consumer      VARCHAR(64)              NOT NULL,
    event_id      UUID                     NOT NULL,
    processed_at  TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT pk_processed_event PRIMARY KEY (consumer, event_id)
);

-- What the reporting consumer builds: payments received per execution date and currency (from
-- PaymentCreated, so a payment rejected later is still counted). Adding one to a count is not idempotent,
-- which is exactly why the consumer needs processed_event.
CREATE TABLE payment_daily_totals (
    execution_date  DATE                     NOT NULL,
    currency        VARCHAR(3)               NOT NULL,
    payment_count   BIGINT                   NOT NULL,
    total_amount    NUMERIC(21, 3)           NOT NULL,
    updated_at      TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT pk_payment_daily_totals PRIMARY KEY (execution_date, currency),
    CONSTRAINT ck_payment_daily_totals_count CHECK (payment_count > 0),
    CONSTRAINT ck_payment_daily_totals_amount CHECK (total_amount > 0)
);

-- Written only by the end-of-day job, with plain SQL: the first business date at whose end the payment was
-- still RECEIVED or VALIDATED. The payment keeps its status (status_reason stays for rejections): a batch
-- job does not decide about money, it lists what a person must look at. The Payment entity does not map
-- this column, so an update by the service (which writes only the columns it maps) never erases the mark.
ALTER TABLE payment ADD COLUMN eod_unprocessed_on DATE;
