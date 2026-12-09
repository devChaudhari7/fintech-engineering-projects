package com.example.payments.processing;

import com.example.ledger.exception.CurrencyMismatchException;
import com.example.ledger.exception.InsufficientFundsException;
import com.example.ledger.model.Account;
import com.example.ledger.model.LedgerEntry;
import com.example.ledger.model.Money;
import com.example.payments.domain.AccountEntity;
import com.example.payments.domain.AccountKind;
import com.example.payments.domain.AccountRepository;
import com.example.payments.domain.LedgerEntryEntity;
import com.example.payments.domain.LedgerEntryRepository;
import com.example.payments.domain.Payment;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Instant;

/**
 * Writes one payment into the ledger, inside the caller's transaction: a debit entry on the debtor's
 * account, a credit entry on the creditor's account (or on the clearing account when the creditor is at
 * another bank), and the new balances. Every check runs before anything changes, so a rejected payment
 * leaves the ledger exactly as it was.
 */
@Component
public class Booking {

    private static final Logger log = LoggerFactory.getLogger(Booking.class);

    private final AccountRepository accounts;
    private final LedgerEntryRepository entries;

    public Booking(AccountRepository accounts, LedgerEntryRepository entries) {
        this.accounts = accounts;
        this.entries = entries;
    }

    /** Books a VALIDATED payment (it becomes BOOKED) or rejects it with an ISO 20022 reason (REJECTED). */
    public void book(Payment payment, Instant now) {
        Money amount = payment.money();
        AccountEntity debtor = accounts.findByAccountNumber(payment.getDebtorIban())
                .filter(a -> a.getKind() == AccountKind.CUSTOMER)
                .orElse(null);
        if (debtor == null) {
            reject(payment, RejectReason.AC01, now);
            return;
        }
        // A creditor account held here is credited directly ("on-us"). Any other IBAN is at another bank, so
        // the money goes to the clearing account of the currency until the clearing system settles it.
        AccountEntity creditor = accounts.findByAccountNumber(payment.getCreditorIban())
                .filter(a -> a.getKind() == AccountKind.CUSTOMER)
                .or(() -> accounts.findFirstByKindAndCurrencyOrderByIdAsc(AccountKind.CLEARING, payment.getCurrency()))
                .orElse(null);
        if (creditor == null) {
            reject(payment, RejectReason.AM03, now);
            return;
        }

        Account debited;
        Account credited;
        try {
            // The Project 1 rules decide: same currency on both sides, no overdraft. Nothing is stored yet.
            debited = debtor.toLedgerAccount().debit(amount);
            credited = creditor.toLedgerAccount().credit(amount);
        } catch (CurrencyMismatchException e) {
            reject(payment, RejectReason.AM03, now);
            return;
        } catch (InsufficientFundsException e) {
            reject(payment, RejectReason.AM04, now);
            return;
        }

        debtor.setBalance(debited.balance(), now);
        if (creditor.getKind() == AccountKind.CUSTOMER) {
            creditor.setBalance(credited.balance(), now);
        }
        // The clearing account's balance row is NOT updated per payment: every payment to another bank would
        // update that one row, so under load they would all collide on its version (a "hot account"). Its
        // ledger entries are complete; the end-of-day job adds them up.

        // Double entry: the two entries sum to zero. The payment id is the reference; "-1"/"-2" make each
        // entry_ref unique, so the database refuses a second booking of the same payment.
        String reference = payment.getId().toString();
        entries.save(LedgerEntryEntity.of(
                new LedgerEntry(reference + "-1", debited.id(), amount.negate(), now, reference), debtor));
        entries.save(LedgerEntryEntity.of(
                new LedgerEntry(reference + "-2", credited.id(), amount, now, reference), creditor));
        payment.markBooked(now);
        // Customer accounts print masked (****0115): no full account number in the log. The clearing account
        // is the bank's own, so its name is shown.
        Object to = creditor.getKind() == AccountKind.CLEARING ? creditor.getAccountNumber() : credited.id();
        log.info("payment {} booked: {} from {} to {}", payment.getId(), amount, debited.id(), to);
    }

    private static void reject(Payment payment, RejectReason reason, Instant now) {
        payment.reject(reason.statusReason(), now);
        log.info("payment {} rejected: {}", payment.getId(), reason.statusReason());
    }
}
