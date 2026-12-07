package io.github.gmshield.limits.data;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Repository;

/**
 * The counted events in Redis (Story 9.8). Per account and kind: a sorted set of subjects scored by time in epoch
 * milliseconds, and a hash of the limit that refused each. Both expire one window after their last event. Ids, minutes and
 * limit names only. The template is looked up on first use: the unit tests start without Redis.
 */
@Repository
class RedisAbuseEventStore implements AbuseEventStore {

    static final String PREFIX = "gmshield:limit:events:";

    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> COUNT = RedisScript.of("""
            local old = redis.call('ZRANGEBYSCORE', KEYS[1], '-inf', ARGV[2])
            for _, subject in ipairs(old) do
                redis.call('ZREM', KEYS[1], subject)
                redis.call('HDEL', KEYS[2], subject)
            end
            local added = redis.call('ZADD', KEYS[1], 'NX', ARGV[1], ARGV[4])
            if added == 1 then
                if ARGV[5] ~= '' then
                    redis.call('HSET', KEYS[2], ARGV[4], ARGV[5])
                end
                redis.call('PEXPIRE', KEYS[1], ARGV[3])
                redis.call('PEXPIRE', KEYS[2], ARGV[3])
            end
            local answer = {added, redis.call('ZCARD', KEYS[1])}
            local last = redis.call('ZRANGE', KEYS[1], -tonumber(ARGV[6]), -1, 'WITHSCORES')
            for i = 1, #last, 2 do
                answer[#answer + 1] = last[i + 1] .. ':' .. (redis.call('HGET', KEYS[2], last[i]) or '')
            end
            return answer
            """, List.class);

    private final ObjectProvider<StringRedisTemplate> redis;

    RedisAbuseEventStore(ObjectProvider<StringRedisTemplate> redis) {
        this.redis = redis;
    }

    @Override
    public boolean counted(Kind kind, UUID accountId, String subject) {
        return redis.getObject().opsForZSet().score(events(kind, accountId), subject) != null;
    }

    @Override
    public Count count(Kind kind, UUID accountId, String subject, String limit, Instant now, Duration window, int last) {
        List<?> answer = redis.getObject().execute(COUNT, List.of(events(kind, accountId), limits(kind, accountId)),
                Long.toString(now.toEpochMilli()), Long.toString(now.minus(window).toEpochMilli()),
                Long.toString(window.toMillis()), subject, limit == null ? "" : limit, Integer.toString(last));
        List<Event> events = new ArrayList<>();
        for (Object line : answer.subList(2, answer.size())) {
            String[] parts = line.toString().split(":", 2);
            events.add(new Event(Instant.ofEpochMilli(Long.parseLong(parts[0])), parts[1].isEmpty() ? null : parts[1]));
        }
        return new Count(number(answer.get(0)) == 1, number(answer.get(1)), events);
    }

    @Override
    public void clear(UUID accountId) {
        redis.getObject().delete(Arrays.stream(Kind.values())
                .flatMap(kind -> List.of(events(kind, accountId), limits(kind, accountId)).stream()).toList());
    }

    private static long number(Object value) {
        return ((Number) value).longValue();
    }

    private static String events(Kind kind, UUID accountId) {
        return PREFIX + kind.name().toLowerCase(Locale.ROOT) + ":" + accountId;
    }

    private static String limits(Kind kind, UUID accountId) {
        return events(kind, accountId) + ":limits";
    }
}
