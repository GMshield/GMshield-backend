package io.github.gmshield.limits.data;

import io.github.bucket4j.Bucket;
import io.github.bucket4j.local.LocalBucket;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** The request rates in memory (Story 9.4), with Redis's keys and the same buckets, for tests that run without Redis. */
public class InMemoryRateStore implements RateStore {

    private final Map<String, LocalBucket> buckets = new ConcurrentHashMap<>();
    private final Clock clock;
    /** While true, every call fails as it does when Redis is down. */
    public volatile boolean failing;

    public InMemoryRateStore(Clock clock) {
        this.clock = clock;
    }

    @Override
    public Optional<Duration> take(Kind kind, String subject, int perMinute) {
        if (failing) {
            throw new IllegalStateException("redis is down");
        }
        return RateBuckets.answer(buckets.computeIfAbsent(RateBuckets.key(kind, subject), key -> Bucket.builder()
                .addLimit(RateBuckets.configuration(perMinute).getBandwidths()[0])
                .withCustomTimePrecision(RateBuckets.time(clock)).build())
                .tryConsumeAndReturnRemaining(RateBuckets.COST));
    }

    public Set<String> keys() {
        return buckets.keySet();
    }

    public void reset() {
        failing = false;
        buckets.clear();
    }
}
