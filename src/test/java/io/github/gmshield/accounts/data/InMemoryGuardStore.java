package io.github.gmshield.accounts.data;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The guard's counters in memory (Story 8.5), under the Redis key names, for tests that run without Redis; a counter is
 * gone once its time to live has passed on the given clock, as Redis would drop it. Every method is synchronized, as
 * each Redis script is atomic.
 */
public class InMemoryGuardStore implements GuardStore {

    /** Key to the attempt counter Redis would hold. */
    public final Map<String, Failures> failures = new ConcurrentHashMap<>();
    /** Key to the mail count Redis would hold. */
    public final Map<String, Long> mails = new ConcurrentHashMap<>();
    /** The send times of the day window, oldest first. */
    public final List<Instant> day = new ArrayList<>();
    /** The incident mails reserved, by member, so a failed delivery can give its place back. */
    private final Map<String, Instant> reserved = new HashMap<>();
    private final Map<String, Instant> expiries = new ConcurrentHashMap<>();
    private final Clock clock;

    public InMemoryGuardStore(Clock clock) {
        this.clock = clock;
    }

    @Override
    public synchronized Optional<Failures> failures(String subject) {
        return Optional.ofNullable(failures.get(live(RedisKeys.guard(subject))));
    }

    @Override
    public synchronized Optional<Duration> attempt(List<String> subjects, Instant now, Limits limits) {
        Duration longest = Duration.ZERO;
        for (String subject : subjects) {
            Failures counted = failures.get(live(RedisKeys.guard(subject)));
            if (counted != null && counted.count() >= limits.threshold()) {
                Duration left = Duration.between(now, counted.lastFailure().plus(GuardStore.waitAfter(counted.count(), limits)));
                if (left.compareTo(longest) > 0) {
                    longest = left;
                }
            }
        }
        if (!longest.isZero()) {
            return Optional.of(longest);
        }
        for (String subject : subjects) {
            String key = RedisKeys.guard(subject);
            Failures before = failures.get(key);
            failures.put(key, new Failures(before == null ? 1 : before.count() + 1, now));
            expiries.put(key, clock.instant().plus(limits.forgetAfter()));
        }
        return Optional.empty();
    }

    @Override
    public synchronized void release(String subject, Instant countedAt) {
        String key = live(RedisKeys.guard(subject));
        Failures before = failures.get(key);
        if (before == null) {
            return;
        }
        if (before.count() <= 1) {
            failures.remove(key);
            expiries.remove(key);
        } else {
            // Truncated to milliseconds, as Redis keeps the time.
            boolean lastWasThis = before.lastFailure().toEpochMilli() == countedAt.toEpochMilli();
            failures.put(key, new Failures(before.count() - 1, lastWasThis ? Instant.EPOCH : before.lastFailure()));
        }
    }

    @Override
    public synchronized void clear(String subject) {
        String key = RedisKeys.guard(subject);
        failures.remove(key);
        expiries.remove(key);
    }

    @Override
    public synchronized MailWindow mailsSince(Instant since) {
        day.removeIf(sent -> !sent.isAfter(since));
        return new MailWindow(day.size(), day.isEmpty() ? null : day.getFirst());
    }

    @Override
    public synchronized MailVerdict reserveMail(String subject, Instant now, int perHour, int perDay) {
        day.removeIf(sent -> !sent.isAfter(now.minus(RedisGuardStore.DAY)));
        if (subject != null) {
            if (day.size() >= perDay) {
                return MailVerdict.DAY_FULL;
            }
            String key = live(RedisKeys.guard(subject));
            long count = mails.merge(key, 1L, Long::sum);
            expiries.putIfAbsent(key, clock.instant().plus(RedisGuardStore.HOUR));
            if (count > perHour) {
                return MailVerdict.ADDRESS_FULL;
            }
        }
        day.add(now);
        day.sort(null);
        return MailVerdict.RESERVED;
    }

    /** When above 0, the n-th next {@link #reserveMailBelow} fails, as an unreachable Redis would; then it is 0 again. */
    public volatile int incidentFailureIn;

    @Override
    public synchronized Reservation reserveMailBelow(Instant now, int total) {
        if (incidentFailureIn > 0 && --incidentFailureIn == 0) {
            throw new IllegalStateException("the guard store is unavailable");
        }
        day.removeIf(sent -> !sent.isAfter(now.minus(RedisGuardStore.DAY)));
        if (day.size() < total) {
            day.add(now);
            day.sort(null);
            String member = now.toEpochMilli() + ":" + UUID.randomUUID();
            reserved.put(member, now);
            return Reservation.reserved(member);
        }
        return Reservation.waitUntil(day.get(day.size() - total).plus(RedisGuardStore.DAY));
    }

    @Override
    public synchronized void releaseMail(String member) {
        Instant at = reserved.remove(member);
        if (at != null) {
            day.remove(at);
        }
    }

    /** Every key held now. */
    public synchronized List<String> keys() {
        List<String> keys = new ArrayList<>(failures.keySet());
        keys.addAll(mails.keySet());
        if (!day.isEmpty()) {
            keys.add(RedisKeys.guard(RedisGuardStore.MAIL_DAY));
        }
        return keys;
    }

    /** Forgets everything, as a new Redis would. */
    public synchronized void reset() {
        failures.clear();
        mails.clear();
        day.clear();
        reserved.clear();
        expiries.clear();
        incidentFailureIn = 0;
    }

    private String live(String key) {
        Instant expiresAt = expiries.get(key);
        if (expiresAt != null && !clock.instant().isBefore(expiresAt)) {
            failures.remove(key);
            mails.remove(key);
            expiries.remove(key);
        }
        return key;
    }
}
