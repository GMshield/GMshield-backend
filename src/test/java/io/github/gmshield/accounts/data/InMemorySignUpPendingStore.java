package io.github.gmshield.accounts.data;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Pending sign-ups in memory, under the Redis key names and as the JSON Redis would hold, for tests that run without
 * Redis; a value is gone once its time to live has passed on the given clock.
 */
public class InMemorySignUpPendingStore implements SignUpPendingStore {

    /** Key to the JSON string Redis would hold. */
    public final Map<String, String> values = new ConcurrentHashMap<>();
    public final Map<String, Duration> timesToLive = new ConcurrentHashMap<>();
    private final Map<String, Instant> expiries = new ConcurrentHashMap<>();
    private final Clock clock;

    public InMemorySignUpPendingStore(Clock clock) {
        this.clock = clock;
    }

    @Override
    public void save(byte[] pendingHash, Pending pending, Duration timeToLive) {
        String key = RedisKeys.signUpPending(pendingHash);
        values.put(key, RedisSignUpPendingStore.write(pending));
        timesToLive.put(key, timeToLive);
        expiries.put(key, clock.instant().plus(timeToLive));
    }

    @Override
    public Optional<Pending> find(byte[] pendingHash) {
        String key = RedisKeys.signUpPending(pendingHash);
        Instant expiresAt = expiries.get(key);
        if (expiresAt == null || !clock.instant().isBefore(expiresAt)) {
            values.remove(key);
            return Optional.empty();
        }
        return Optional.ofNullable(values.get(key)).map(RedisSignUpPendingStore::read);
    }

    /** The key a pending token's hash is kept under. */
    public static String key(byte[] pendingHash) {
        return RedisKeys.signUpPending(pendingHash);
    }
}
