package io.github.gmshield.accounts.data;

import java.time.Instant;
import java.util.Collection;
import java.util.Map;
import java.util.UUID;

/** The table {@code account_activity} (Story 9.5): when each account last made a signed-in request. */
public interface AccountActivityStore {

    /**
     * Stores {@code at} for the account when it has no time yet, or one at or before {@code storedUntil}; whether it was
     * written. Decided in one statement, so of two requests at once only one writes.
     */
    boolean record(UUID accountId, Instant at, Instant storedUntil);

    /** The time of each of these accounts; an account without one is left out. */
    Map<UUID, Instant> of(Collection<UUID> accountIds);
}
