package io.github.gmshield.accounts.data;

import java.time.Instant;
import java.util.Collection;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** {@code account_activity} in memory. Scanned into every unit context. */
@Component
@Primary
@Profile("unit")
public class InMemoryAccountActivityStore implements AccountActivityStore {

    public final Map<UUID, Instant> times = new ConcurrentHashMap<>();
    /** How many times a row was written. */
    public final AtomicInteger writes = new AtomicInteger();
    /** When true, {@link #record} fails the way a lost database connection would. */
    public volatile boolean failing;

    @Override
    public synchronized boolean record(UUID accountId, Instant at, Instant storedUntil) {
        if (failing) {
            throw new IllegalStateException("the activity store is unavailable");
        }
        Instant stored = times.get(accountId);
        if (stored != null && stored.isAfter(storedUntil)) {
            return false;
        }
        times.put(accountId, at);
        writes.incrementAndGet();
        return true;
    }

    @Override
    public Map<UUID, Instant> of(Collection<UUID> accountIds) {
        Map<UUID, Instant> found = new java.util.HashMap<>(times);
        found.keySet().retainAll(accountIds);
        return found;
    }
}
