package com.example.payments.schema;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The database's own safety rules, checked by talking SQL to it directly.
 *
 * <p>An interface with default test methods, so the same checks run twice: on H2
 * ({@link SchemaOnH2Test}, fast) and on real PostgreSQL ({@link SchemaOnPostgresIT}). If a migration
 * used SQL that only one of them understands, one of the two would fail.
 */
interface SchemaConstraintsContract {

    JdbcTemplate jdbc();

    @Test
    default void flywayAppliedTheMigrations() {
        Integer applied = jdbc().queryForObject(
                "select count(*) from flyway_schema_history where success = true and version = '1'", Integer.class);
        assertThat(applied).isEqualTo(1);
    }

    @Test
    default void aNegativeBalanceIsRefused() {
        assertThatThrownBy(() -> insertAccount("FR7699999000010000000000115", "-0.01"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    default void anAccountNumberCanExistOnlyOnce() {
        insertAccount("FR7699999000010000000000212", "10.00");
        assertThatThrownBy(() -> insertAccount("FR7699999000010000000000212", "20.00"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    default void aLedgerEntryMustMoveMoney() {
        long account = insertAccount("FR7699999000010000000000309", "10.00");
        assertThatThrownBy(() -> insertEntry("P-1-1", account, "0.00"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    default void theSamePostingCannotBeWrittenTwice() {
        long account = insertAccount("FR7699999000010000000000406", "10.00");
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
