package io.github.gmshield.limits.service;

import io.github.gmshield.accounts.service.ClientAddress;
import io.github.gmshield.accounts.service.ClientAddressHashes;
import io.github.gmshield.accounts.service.Sessions;
import io.github.gmshield.limits.data.RateStore;
import io.github.gmshield.limits.data.RateStore.Kind;
import io.github.gmshield.shared.service.ApiException;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * The request rates (Story 9.4, AD-18): each request counts for the visitor address it came from, then for the account
 * of its session token. The address is judged first, so a request refused for the account still counts for the address,
 * and one refused for the address does not count for the account. Without an address only the account is counted; a
 * token that belongs to no session counts for the address only. A failing Redis refuses nothing: the request goes on and
 * {@code limit.rate_unavailable} is logged. Logs hold the account id and which count refused, never an address or its hash.
 */
@Service
public class RequestRates {

    private static final Logger log = LoggerFactory.getLogger(RequestRates.class);

    private final RateStore store;
    private final RequestRateSettings settings;
    private final ClientAddressHashes hashes;
    private final Sessions sessions;
    private final AbuseEvents events;

    RequestRates(RateStore store, RequestRateSettings settings, ClientAddressHashes hashes, Sessions sessions,
                 AbuseEvents events) {
        this.events = events;
        this.store = store;
        this.settings = settings;
        this.hashes = hashes;
        this.sessions = sessions;
    }

    /** Counts a request, or refuses it with {@code limit.request_rate}. */
    public void count(ClientAddress client, String sessionToken) {
        if (client != null) {
            Optional<Duration> wait;
            try {
                wait = store.take(Kind.ADDRESS, hashes.forRates(client), settings.addressPerMinute());
            } catch (RuntimeException failed) {
                unavailable(Kind.ADDRESS, failed);
                return;
            }
            if (wait.isPresent()) {
                throw refused(Kind.ADDRESS, accountForTheLog(sessionToken), wait.get());
            }
        }
        Optional<UUID> account;
        Optional<Duration> wait = Optional.empty();
        try {
            account = sessions.accountIdOf(sessionToken);
            if (account.isPresent()) {
                wait = store.take(Kind.ACCOUNT, account.get().toString(), settings.accountPerMinute());
            }
        } catch (RuntimeException failed) {
            unavailable(Kind.ACCOUNT, failed);
            return;
        }
        if (wait.isPresent()) {
            account.ifPresent(events::rateRefused);
            throw refused(Kind.ACCOUNT, account, wait.get());
        }
    }

    private Optional<UUID> accountForTheLog(String sessionToken) {
        try {
            return sessions.accountIdOf(sessionToken);
        } catch (RuntimeException failed) {
            return Optional.empty();
        }
    }

    private static ApiException refused(Kind kind, Optional<UUID> account, Duration wait) {
        // Whole seconds, rounded up, so a visitor who waits this long is served.
        long seconds = Math.max(1, wait.plusSeconds(1).minusNanos(1).toSeconds());
        var line = log.atInfo().addKeyValue("limit", LimitProblems.REQUEST_RATE).addKeyValue("count", word(kind))
                .addKeyValue("retryAfterSeconds", seconds);
        if (account.isPresent()) {
            line = line.addKeyValue("accountId", account.get());
        }
        line.log("limit.refused");
        return LimitProblems.requestRate(seconds);
    }

    private static void unavailable(Kind kind, RuntimeException failed) {
        log.atWarn().setCause(failed).addKeyValue("count", word(kind)).log("limit.rate_unavailable");
    }

    private static String word(Kind kind) {
        return kind == Kind.ACCOUNT ? "account" : "address";
    }
}
