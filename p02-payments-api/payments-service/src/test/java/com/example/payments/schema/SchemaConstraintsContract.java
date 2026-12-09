package com.example.payments.schema;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The database's own safety rules, checked by talking SQL to it directly.
 *
 * <p>An interface with default test methods, so the same checks run twice: on H2
 * ({@link SchemaOnH2Test}, fast) and on real PostgreSQL ({@link SchemaOnPostgresIT}). If a migration
 * used SQL that only one of them understands, one of the two would fail.
 *
 * <p>Account numbers here are technical ("SCHEMATEST01"): the database is shared with other tests that
 * seed the demo accounts, and an IBAN they use would collide.
 */
interface SchemaConstraintsContract {

    JdbcTemplate jdbc();

    @Test
    default void flywayAppliedTheMigrations() {
        Integer applied = jdbc().queryForObject(
                "select count(*) from flyway_schema_history where success = true and version in ('1', '2')", Integer.class);
        assertThat(applied).isEqualTo(2);
    }

    @Test
    default void aPaymentStatusOutsideTheLifeCycleIsRefused() {
        insertPayment(UUID.randomUUID(), "BOOKED", "10.00");
        assertThatThrownBy(() -> insertPayment(UUID.randomUUID(), "PAID", "10.00"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    default void aPaymentMovesMoney() {
        assertThatThrownBy(() -> insertPayment(UUID.randomUUID(), "RECEIVED", "0.00"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    default void anIdempotencyKeyCanBeClaimedOnlyOncePerClient() {
        insertIdempotencyRecord("client-a", "key-0001", "IN_PROGRESS");
        insertIdempotencyRecord("client-b", "key-0001", "IN_PROGRESS"); // another client may use the same key
        assertThatThrownBy(() -> insertIdempotencyRecord("client-a", "key-0001", "IN_PROGRESS"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    default void aCompletedIdempotencyRecordMustHoldItsResponse() {
        assertThatThrownBy(() -> insertIdempotencyRecord("client-a", "key-0002", "COMPLETED"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    private void insertPayment(UUID id, String status, String amount) {
        jdbc().update("""
                insert into payment (id, client_id, status, debtor_name, debtor_iban, debtor_bic, creditor_name,
                    creditor_iban, creditor_bic, amount, currency, requested_execution_date, execution_date,
                    created_at, updated_at)
                values (?, 'schema-test', ?, 'Alice', 'FR7699999000010000000000115', 'LEDGFRPPXXX', 'Bob',
                    'DE59999999990000001001', 'TESTDEFFXXX', ?, 'EUR', current_date, current_date,
                    current_timestamp, current_timestamp)""",
                id, status, new BigDecimal(amount));
    }

    private void insertIdempotencyRecord(String clientId, String key, String state) {
        jdbc().update("""
                insert into idempotency_record (client_id, idempotency_key, request_hash, state, created_at)
                values (?, ?, 'hash', ?, current_timestamp)""",
                clientId, key, state);
    }

    @Test
    default void aNegativeBalanceIsRefused() {
        assertThatThrownBy(() -> insertAccount("SCHEMATEST01", "-0.01"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    default void anAccountNumberCanExistOnlyOnce() {
        insertAccount("SCHEMATEST02", "10.00");
        assertThatThrownBy(() -> insertAccount("SCHEMATEST02", "20.00"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    default void aLedgerEntryMustMoveMoney() {
        long account = insertAccount("SCHEMATEST03", "10.00");
        assertThatThrownBy(() -> insertEntry("P-1-1", account, "0.00"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    default void theSamePostingCannotBeWrittenTwice() {
        long account = insertAccount("SCHEMATEST04", "10.00");
        insertEntry("P-2-1", account, "-5.00");
        assertThatThrownBy(() -> insertEntry("P-2-1", account, "-5.00"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    private long insertAccount(String number, String balance) {
        jdbc().update("""
                insert into account (account_number, owner_name, currency, balance, kind, created_at, updated_at)
                values (?, 'Schema Test', 'EUR', ?, 'CUSTOMER', current_timestamp, current_timestamp)""",
                number, new BigDecimal(balance));
        return jdbc().queryForObject("select id from account where account_number = ?", Long.class, number);
    }

    private void insertEntry(String ref, long accountId, String amount) {
        jdbc().update("""
                insert into ledger_entry (entry_ref, account_id, amount, currency, reference, posted_at)
                values (?, ?, ?, 'EUR', 'P', current_timestamp)""",
                ref, accountId, new BigDecimal(amount));
    }
}
