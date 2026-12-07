package io.github.gmshield.accounts.data;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Recovery links in memory, under the Redis key names and as the JSON Redis would hold, for tests that run without
 * Redis; a value is gone once its time to live has passed on the given clock, and {@link #take} is atomic.
 */
public class InMemoryRecoveryStore implements RecoveryStore {

    /** Key to the JSON string Redis would hold. */
    public final Map<String, String> values = new ConcurrentHashMap<>();
    public final Map<String, Duration> timesToLive = new ConcurrentHashMap<>();
    private final Map<String, Instant> expiries = new ConcurrentHashMap<>();
    private final Clock clock;

    public InMemoryRecoveryStore(Clock clock) {
        this.clock = clock;
    }

    @Override
    public synchronized void save(byte[] linkHash, Recovery recovery, Duration timeToLive) {
        String key = RedisKeys.recovery(linkHash);
        values.put(key, RedisRecoveryStore.write(recovery));
        timesToLive.put(key, timeToLive);
        expiries.put(key, clock.instant().plus(timeToLive));
    }

    @Override
    public synchronized Optional<Recovery> find(byte[] linkHash) {
        String key = live(RedisKeys.recovery(linkHash));
        return RedisRecoveryStore.read(values.get(key));
    }

    @Override
    public synchronized Optional<Recovery> take(byte[] linkHash) {
        String key = live(RedisKeys.recovery(linkHash));
        Optional<Recovery> taken = RedisRecoveryStore.read(values.remove(key));
        timesToLive.remove(key);
        expiries.remove(key);
        return taken;
    }

    /** The key a link's hash is kept under. */
    public static String key(byte[] linkHash) {
        return RedisKeys.recovery(linkHash);
    }

    private String live(String key) {
        Instant expiresAt = expiries.get(key);
        if (expiresAt != null && !clock.instant().isBefore(expiresAt)) {
            values.remove(key);
            timesToLive.remove(key);
            expiries.remove(key);
        }
        return key;
    }
}
