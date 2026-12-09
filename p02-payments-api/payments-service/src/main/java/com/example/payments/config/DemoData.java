package com.example.payments.config;

import com.example.ledger.model.Money;
import com.example.payments.domain.AccountEntity;
import com.example.payments.domain.AccountKind;
import com.example.payments.domain.AccountRepository;
import com.example.payments.validation.Iban;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;

/**
 * Synthetic accounts for the demo stack (profile "demo"): made-up bank, made-up people, never real data.
 * They are not a Flyway migration, because the migration history should describe the schema of every
 * environment, and production has no demo accounts. Runs at startup and adds only what is missing, so a
 * restart changes nothing.
 *
 * <ul>
 *   <li>Accounts 1 to 39 at bank 99999, branch 00001 (BIC LEDGFRPPXXX), EUR 1,000,000.00 each, except:
 *       36 is held in USD (to see AM03) and 37 holds EUR 50.00 (to see AM04).</li>
 *   <li>Account 40 has a valid IBAN but is not held here (to see AC01).</li>
 *   <li>One clearing account per supported currency, for payments to other banks.</li>
 * </ul>
 */
@Component
@Profile("demo")
public class DemoData implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(DemoData.class);
    private static final int CUSTOMER_ACCOUNTS = 39;

    private final AccountRepository accounts;
    private final PaymentsProperties properties;
    private final Clock clock;

    public DemoData(AccountRepository accounts, PaymentsProperties properties, Clock clock) {
        this.accounts = accounts;
        this.properties = properties;
        this.clock = clock;
    }

    @Override
    public void run(ApplicationArguments args) {
        Instant now = clock.instant();
        int added = 0;
        for (int n = 1; n <= CUSTOMER_ACCOUNTS; n++) {
            Money opening = switch (n) {
                case 36 -> Money.of("1000000.00", "USD");
                case 37 -> Money.of("50.00", "EUR");
                default -> Money.of("1000000.00", "EUR");
            };
            added += addIfMissing(frenchIban(n), "Demo Customer %02d".formatted(n), AccountKind.CUSTOMER, opening, now);
        }
        for (String currency : properties.supportedCurrencies()) {
            added += addIfMissing("CLEARING" + currency, "Clearing " + currency, AccountKind.CLEARING,
                    Money.zero(Money.currency(currency)), now);
        }
        log.info("demo data: {} accounts added", added);
    }

    /**
     * The IBAN of demo account n. The French national check digits ("cle RIB") are
     * 97 - (89 x bank + 15 x branch + 3 x account) mod 97, and with a correct RIB key every French IBAN
     * has the check digits 76. Iban.parse checks the result again, so a wrong formula fails loudly.
     */
    public static String frenchIban(int n) {
        long bank = 99999;
        long branch = 1;
        long ribKey = 97 - (89 * bank + 15 * branch + 3L * n) % 97;
        return Iban.parse("FR76%05d%05d%011d%02d".formatted(bank, branch, n, ribKey)).value();
    }

    private int addIfMissing(String number, String owner, AccountKind kind, Money opening, Instant now) {
        if (accounts.findByAccountNumber(number).isPresent()) {
            return 0;
        }
        accounts.save(AccountEntity.open(number, owner, kind, opening, now));
        return 1;
    }
}
