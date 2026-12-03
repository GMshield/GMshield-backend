package io.github.gmshield.limits.data;

import io.github.bucket4j.BucketConfiguration;
import io.github.bucket4j.ConsumptionProbe;
import io.github.bucket4j.TimeMeter;
import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The bucket of one counter (Story 9.4), the same in Redis and in the tests' memory. A bucket holds one minute of
 * requests and gets a sixth of them back every 10 seconds. Each request costs {@link #COST} units, so the sixth is exact
 * for any rate. A refused request therefore waits at most 10 seconds, and then has room for a whole page.
 */
final class RateBuckets {

    static final String PREFIX = "gmshield:limit:rate:";
    static final Duration STEP = Duration.ofSeconds(10);
    /** The steps of a minute. */
    static final long COST = 6;
    private static final Pattern SUBJECT = Pattern.compile("[0-9a-f-]{1,64}");

    private RateBuckets() {
    }

    static String key(RateStore.Kind kind, String subject) {
        if (subject == null || !SUBJECT.matcher(subject).matches()) {
            throw new IllegalArgumentException("a rate subject is an id or the hex of a keyed hash");
        }
        return PREFIX + (kind == RateStore.Kind.ACCOUNT ? "account:" : "address:") + subject;
    }

    static BucketConfiguration configuration(int perMinute) {
        return BucketConfiguration.builder()
                .addLimit(limit -> limit.capacity(perMinute * COST).refillIntervally(perMinute, STEP)).build();
    }

    static Optional<Duration> answer(ConsumptionProbe probe) {
        return probe.isConsumed() ? Optional.empty() : Optional.of(Duration.ofNanos(probe.getNanosToWaitForRefill()));
    }

    /** The wall clock, so every backend process reads the same time. */
    static TimeMeter time(Clock clock) {
        return new TimeMeter() {
            @Override
            public long currentTimeNanos() {
                return Math.multiplyExact(clock.millis(), 1_000_000L);
            }

            @Override
            public boolean isWallClockBased() {
                return true;
            }
        };
    }
}
