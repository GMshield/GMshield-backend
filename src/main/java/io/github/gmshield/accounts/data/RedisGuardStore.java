package io.github.gmshield.accounts.data;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Repository;

/**
 * The guard's counters in Redis (Story 8.5). An attempt counter is a hash ({@code count}, {@code last} in epoch
 * milliseconds); one script judges every key of an attempt and counts on all of them or none, so attempts sent at once
 * cannot pass the threshold together; a give-back whose attempt was the last one sets the last time back to the epoch, so
 * it never starts a wait. A mail counter is a number whose time to live is set by its first mail only. The
 * day window is one sorted set, {@code gmshield:guard:mail-day}, scored by the send time in epoch milliseconds; its
 * members are that time and a random id, never anything about the mail, and one script adds a mail only while the day
 * is below its total. The template is looked up on first use, so the unit tests, which start without Redis, can still
 * create the application.
 */
@Repository
class RedisGuardStore implements GuardStore {

    static final String MAIL_DAY = "mail-day";
    static final Duration HOUR = Duration.ofHours(1);
    static final Duration DAY = Duration.ofHours(24);

    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> ATTEMPT = RedisScript.of("""
            local now = tonumber(ARGV[1])
            local threshold = tonumber(ARGV[2])
            local first = tonumber(ARGV[3])
            local forget = tonumber(ARGV[4])
            local longest = 0
            for _, key in ipairs(KEYS) do
                local count = tonumber(redis.call('HGET', key, 'count') or '0')
                if count >= threshold then
                    local last = tonumber(redis.call('HGET', key, 'last') or '0')
                    local wait = math.min(first * (2 ^ math.min(count - threshold, 30)), forget)
                    local left = last + wait - now
                    if left > longest then
                        longest = left
                    end
                end
            end
            if longest > 0 then
                return {0, math.ceil(longest)}
            end
            for _, key in ipairs(KEYS) do
                redis.call('HINCRBY', key, 'count', 1)
                redis.call('HSET', key, 'last', ARGV[1])
                redis.call('PEXPIRE', key, ARGV[4])
            end
            return {1, 0}
            """, List.class);
    private static final RedisScript<Long> RELEASE = RedisScript.of("""
            if redis.call('EXISTS', KEYS[1]) == 1 then
                local count = redis.call('HINCRBY', KEYS[1], 'count', -1)
                if count <= 0 then
                    redis.call('DEL', KEYS[1])
                elseif redis.call('HGET', KEYS[1], 'last') == ARGV[1] then
                    redis.call('HSET', KEYS[1], 'last', '0')
                end
            end
            return 1
            """, Long.class);
    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> MAILS_SINCE = RedisScript.of("""
            redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', ARGV[1])
            local count = redis.call('ZCARD', KEYS[1])
            local oldest = redis.call('ZRANGE', KEYS[1], 0, 0, 'WITHSCORES')
            if oldest[2] then
                return {count, tonumber(oldest[2])}
            end
            return {count, -1}
            """, List.class);
    private static final RedisScript<Long> RESERVE_MAIL = RedisScript.of("""
            redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', ARGV[2])
            if #KEYS > 1 then
                if redis.call('ZCARD', KEYS[1]) >= tonumber(ARGV[3]) then
                    return 2
                end
                local count = redis.call('INCR', KEYS[2])
                redis.call('PEXPIRE', KEYS[2], ARGV[5], 'NX')
                if count > tonumber(ARGV[4]) then
                    return 1
                end
            end
            redis.call('ZADD', KEYS[1], ARGV[1], ARGV[7])
            redis.call('PEXPIRE', KEYS[1], ARGV[6])
            return 0
            """, Long.class);

    /** Answers -1 when the mail was added, else the send time of the mail whose leaving makes room. */
    private static final RedisScript<Long> RESERVE_MAIL_BELOW = RedisScript.of("""
            redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', ARGV[2])
            local count = redis.call('ZCARD', KEYS[1])
            local total = tonumber(ARGV[3])
            if count < total then
                redis.call('ZADD', KEYS[1], ARGV[1], ARGV[5])
                redis.call('PEXPIRE', KEYS[1], ARGV[4])
                return -1
            end
            local leaving = redis.call('ZRANGE', KEYS[1], count - total, count - total, 'WITHSCORES')
            return tonumber(leaving[2])
            """, Long.class);

    private final ObjectProvider<StringRedisTemplate> redis;

    RedisGuardStore(ObjectProvider<StringRedisTemplate> redis) {
        this.redis = redis;
    }

    @Override
    public Optional<Failures> failures(String subject) {
        List<Object> values = redis.getObject().opsForHash().multiGet(RedisKeys.guard(subject), List.of("count", "last"));
        return read(values.get(0), values.get(1));
    }

    @Override
    public Optional<Duration> attempt(List<String> subjects, Instant now, Limits limits) {
        List<String> keys = subjects.stream().map(RedisKeys::guard).toList();
        List<?> answer = redis.getObject().execute(ATTEMPT, keys, Long.toString(now.toEpochMilli()),
                Long.toString(limits.threshold()), Long.toString(limits.firstWait().toMillis()),
                Long.toString(limits.forgetAfter().toMillis()));
        return ((Number) answer.get(0)).longValue() == 1 ? Optional.empty()
                : Optional.of(Duration.ofMillis(((Number) answer.get(1)).longValue()));
    }

    @Override
    public void release(String subject, Instant countedAt) {
        redis.getObject().execute(RELEASE, List.of(RedisKeys.guard(subject)), Long.toString(countedAt.toEpochMilli()));
    }

    @Override
    public void clear(String subject) {
        redis.getObject().delete(RedisKeys.guard(subject));
    }

    @Override
    public MailWindow mailsSince(Instant since) {
        List<?> answer = redis.getObject().execute(MAILS_SINCE, List.of(RedisKeys.guard(MAIL_DAY)),
                Long.toString(since.toEpochMilli()));
        long oldest = ((Number) answer.get(1)).longValue();
        return new MailWindow(((Number) answer.get(0)).longValue(), oldest < 0 ? null : Instant.ofEpochMilli(oldest));
    }

    @Override
    public MailVerdict reserveMail(String subject, Instant now, int perHour, int perDay) {
        List<String> keys = new ArrayList<>(List.of(RedisKeys.guard(MAIL_DAY)));
        if (subject != null) {
            keys.add(RedisKeys.guard(subject));
        }
        long millis = now.toEpochMilli();
        Long verdict = redis.getObject().execute(RESERVE_MAIL, keys, Long.toString(millis),
                Long.toString(now.minus(DAY).toEpochMilli()), Integer.toString(perDay), Integer.toString(perHour),
                Long.toString(HOUR.toMillis()), Long.toString(DAY.toMillis()), millis + ":" + UUID.randomUUID());
        return verdict == null ? MailVerdict.DAY_FULL : MailVerdict.values()[verdict.intValue()];
    }

    @Override
    public Reservation reserveMailBelow(Instant now, int total) {
        long millis = now.toEpochMilli();
        String member = millis + ":" + UUID.randomUUID();
        Long answer = redis.getObject().execute(RESERVE_MAIL_BELOW, List.of(RedisKeys.guard(MAIL_DAY)),
                Long.toString(millis), Long.toString(now.minus(DAY).toEpochMilli()), Integer.toString(total),
                Long.toString(DAY.toMillis()), member);
        if (answer != null && answer < 0) {
            return Reservation.reserved(member);
        }
        return Reservation.waitUntil(answer == null ? now.plus(DAY) : Instant.ofEpochMilli(answer).plus(DAY));
    }

    @Override
    public void releaseMail(String member) {
        redis.getObject().opsForZSet().remove(RedisKeys.guard(MAIL_DAY), member);
    }

    /** A counter as stored; one this version cannot read counts as absent. */
    static Optional<Failures> read(Object count, Object last) {
        if (count == null || last == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(new Failures(Long.parseLong(count.toString()),
                    Instant.ofEpochMilli(Long.parseLong(last.toString()))));
        } catch (NumberFormatException unreadable) {
            return Optional.empty();
        }
    }
}
