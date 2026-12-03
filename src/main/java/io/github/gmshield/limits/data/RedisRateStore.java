package io.github.gmshield.limits.data;

import io.github.bucket4j.TokensInheritanceStrategy;
import io.github.bucket4j.distributed.ExpirationAfterWriteStrategy;
import io.github.bucket4j.distributed.proxy.ProxyManager;
import io.github.bucket4j.redis.lettuce.Bucket4jLettuce;
import io.lettuce.core.RedisClient;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.codec.RedisCodec;
import io.lettuce.core.codec.StringCodec;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.stereotype.Repository;

/**
 * The request rates in Redis (Story 9.4): one Bucket4j bucket per key, changed by compare-and-set, so requests sent at
 * once cannot pass the rate together. Inside one process, requests for the same key take turns: hundreds of them
 * retrying against each other would run out of time. A key expires when its bucket would be full again. A newer backend process puts its
 * own rate into a bucket that still holds an older one. It uses a connection of its own from Spring's Lettuce client,
 * opened on first use, because the unit tests start without Redis.
 */
@Repository
class RedisRateStore implements RateStore {

    /** Waiting longer than this for Redis counts as a failure: the frontend gives up on a call after 2 s. */
    static final Duration TIMEOUT = Duration.ofSeconds(1);
    private static final int TURNS = 256;

    private final ObjectProvider<LettuceConnectionFactory> redis;
    private final Clock clock;
    /** Grows with each start, so the newest process's rates replace older ones. */
    private final long version;
    private final ReentrantLock connecting = new ReentrantLock();
    /** Keys share these fair locks by their hash. */
    private final ReentrantLock[] turns =
            Stream.generate(() -> new ReentrantLock(true)).limit(TURNS).toArray(ReentrantLock[]::new);
    private volatile StatefulRedisConnection<String, byte[]> connection;
    private volatile ProxyManager<String> buckets;

    RedisRateStore(ObjectProvider<LettuceConnectionFactory> redis, ObjectProvider<Clock> clock) {
        this.redis = redis;
        this.clock = clock.getIfAvailable(Clock::systemUTC);
        this.version = this.clock.millis();
    }

    @Override
    public Optional<Duration> take(Kind kind, String subject, int perMinute) {
        ProxyManager<String> open = buckets();
        String key = RateBuckets.key(kind, subject);
        ReentrantLock turn = turns[Math.floorMod(key.hashCode(), turns.length)];
        lock(turn, "too many requests wait for the same counter");
        try {
            return RateBuckets.answer(open.builder()
                    .withImplicitConfigurationReplacement(version, TokensInheritanceStrategy.PROPORTIONALLY)
                    .build(key, () -> RateBuckets.configuration(perMinute))
                    .tryConsumeAndReturnRemaining(RateBuckets.COST));
        } finally {
            turn.unlock();
        }
    }

    private ProxyManager<String> buckets() {
        if (buckets != null) {
            return buckets;
        }
        lock(connecting, "another request is still connecting");
        try {
            if (buckets == null) {
                connect();
            }
            return buckets;
        } finally {
            connecting.unlock();
        }
    }

    private static void lock(ReentrantLock lock, String timedOut) {
        boolean locked;
        try {
            locked = lock.tryLock(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while waiting", interrupted);
        }
        if (!locked) {
            throw new IllegalStateException(timedOut);
        }
    }

    private void connect() {
        RedisClient client = (RedisClient) redis.getObject().getRequiredNativeClient();
        connection = client.connect(RedisCodec.of(StringCodec.UTF8, ByteArrayCodec.INSTANCE));
        buckets = Bucket4jLettuce.casBasedBuilder(connection)
                .expirationAfterWrite(ExpirationAfterWriteStrategy.basedOnTimeForRefillingBucketUpToMax(Duration.ZERO))
                .clientClock(RateBuckets.time(clock))
                .requestTimeout(TIMEOUT)
                .build();
    }

    @PreDestroy
    void close() {
        if (connection != null) {
            connection.close();
        }
    }
}
