package io.github.gmshield.accounts.service;

import io.github.gmshield.accounts.data.AccountActivityStore;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Stores when an account last made a signed-in request (Story 9.5), at most once a minute whatever its sessions.
 * {@link Sessions} calls it outside any transaction, so a failure here ends nothing else: it is logged and the request
 * goes on.
 */
@Component
class AccountActivity {

    static final Duration INTERVAL = Duration.ofMinutes(1);
    private static final Logger log = LoggerFactory.getLogger(AccountActivity.class);

    private final AccountActivityStore store;

    AccountActivity(AccountActivityStore store) {
        this.store = store;
    }

    void seen(UUID accountId, Instant now) {
        try {
            store.record(accountId, now, now.minus(INTERVAL));
        } catch (RuntimeException failed) {
            // The type only: a message may quote a value.
            log.atWarn().addKeyValue("accountId", accountId).addKeyValue("errorType", failed.getClass().getName())
                    .log("account.activity_not_stored");
        }
    }
}
