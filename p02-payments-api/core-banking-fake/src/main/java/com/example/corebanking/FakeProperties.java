package com.example.corebanking;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.Set;

/**
 * Settings from application.yml (prefix {@code fake}).
 *
 * @param chaos          how the fake behaves when it starts; change it later with {@code PUT /admin/chaos}
 * @param blockedAccounts accounts core banking reports as BLOCKED (for example a court order)
 * @param closedAccounts  accounts core banking reports as CLOSED
 * @param unknownAccounts accounts core banking has never heard of (answered with 404)
 */
@ConfigurationProperties(prefix = "fake")
public record FakeProperties(ChaosSettings chaos,
                             Set<String> blockedAccounts,
                             Set<String> closedAccounts,
                             Set<String> unknownAccounts) {

    public FakeProperties {
        chaos = chaos == null ? new ChaosSettings(0, 0, 0.0) : chaos;
        blockedAccounts = blockedAccounts == null ? Set.of() : Set.copyOf(blockedAccounts);
        closedAccounts = closedAccounts == null ? Set.of() : Set.copyOf(closedAccounts);
        unknownAccounts = unknownAccounts == null ? Set.of() : Set.copyOf(unknownAccounts);
    }
}
