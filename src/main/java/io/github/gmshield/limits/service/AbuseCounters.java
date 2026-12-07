package io.github.gmshield.limits.service;

import io.github.gmshield.accounts.service.AccountCounters;
import io.github.gmshield.limits.data.AbuseEventStore;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** Starts an account's counted events again (Story 9.8), when {@code accounts} ends or lifts its block. */
@Component
class AbuseCounters implements AccountCounters {

    private final AbuseEventStore store;

    AbuseCounters(AbuseEventStore store) {
        this.store = store;
    }

    @Override
    public void clear(UUID accountId) {
        store.clear(accountId);
    }
}
