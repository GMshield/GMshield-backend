package io.github.gmshield.accounts.data;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Email-change links in memory, under the Redis key names and as the JSON Redis would hold, for tests that run without
 * Redis; a value is gone once its time to live has passed on the given clock, an account's newest link is the only one
 * that works, and {@link #take} is atomic.
 */
public class InMemoryEmailChangeStore implements EmailChangeStore {

    /** Key to the JSON string Redis would hold. */
    public final Map<String, String> values = new ConcurrentHashMap<>();
    public final Map<String, Duration> timesToLive = new ConcurrentHashMap<>();
    private final Map<UUID, String> newest = new ConcurrentHashMap<>();
    private final Map<String, Instant> expiries = new ConcurrentHashMap<>();
    private final Clock clock;

    public InMemoryEmailChangeStore(Clock clock) {
        this.clock = clock;
    }

    @Override
    public synchronized void save(byte[] linkHash, EmailChange change, Duration timeToLive) {
        String key = RedisKeys.emailChange(linkHash);
        String previous = newest.put(change.accountId(), key);
        if (previous != null && !previous.equals(key)) {
            remove(previous);
        }
        values.put(key, RedisEmailChangeStore.write(change));
        timesToLive.put(key, timeToLive);
        expiries.put(key, clock.instant().plus(timeToLive));
    }

    @Override
    public synchronized Optional<EmailChange> find(byte[] linkHash) {
        String key = live(RedisKeys.emailChange(linkHash));
        return newest(key, RedisEmailChangeStore.read(values.get(key)));
    }

    @Override
    public synchronized Optional<EmailChange> take(byte[] linkHash) {
        String key = live(RedisKeys.emailChange(linkHash));
        Optional<EmailChange> taken = RedisEmailChangeStore.read(values.get(key));
        remove(key);
        return newest(key, taken);
    }

    /** The key a link's hash is kept under. */
    public static String key(byte[] linkHash) {
        return RedisKeys.emailChange(linkHash);
    }

    private Optional<EmailChange> newest(String key, Optional<EmailChange> link) {
        return link.filter(found -> key.equals(newest.get(found.accountId())));
    }

    private void remove(String key) {
        values.remove(key);
        timesToLive.remove(key);
        expiries.remove(key);
    }

    private String live(String key) {
        Instant expiresAt = expiries.get(key);
        if (expiresAt != null && !clock.instant().isBefore(expiresAt)) {
            remove(key);
        }
        return key;
    }
}
