package io.github.gmshield.accounts.data;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Recovery links as one JSON string per key ({@code SET ... PX}, {@code GET}, and {@code GETDEL} to use one):
 * {@code {"accountId": "...", "sealVersion": n}}. A value this version cannot read counts as absent. The template is
 * looked up on first use, so the unit tests, which start without Redis, can still create the application.
 */
@Repository
class RedisRecoveryStore implements RecoveryStore {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final ObjectProvider<StringRedisTemplate> redis;

    RedisRecoveryStore(ObjectProvider<StringRedisTemplate> redis) {
        this.redis = redis;
    }

    @Override
    public void save(byte[] linkHash, Recovery recovery, Duration timeToLive) {
        redis.getObject().opsForValue().set(RedisKeys.recovery(linkHash), write(recovery), timeToLive);
    }

    @Override
    public Optional<Recovery> find(byte[] linkHash) {
        return read(redis.getObject().opsForValue().get(RedisKeys.recovery(linkHash)));
    }

    @Override
    public Optional<Recovery> take(byte[] linkHash) {
        return read(redis.getObject().opsForValue().getAndDelete(RedisKeys.recovery(linkHash)));
    }

    static String write(Recovery recovery) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("accountId", recovery.accountId().toString());
        value.put("sealVersion", recovery.sealVersion());
        return JSON.writeValueAsString(value);
    }

    static Optional<Recovery> read(String stored) {
        if (stored == null) {
            return Optional.empty();
        }
        try {
            JsonNode value = JSON.readTree(stored);
            if (!value.has("accountId") || !value.has("sealVersion")) {
                return Optional.empty();
            }
            return Optional.of(new Recovery(UUID.fromString(value.path("accountId").asString()),
                    value.path("sealVersion").asInt()));
        } catch (RuntimeException unreadable) {
            return Optional.empty();
        }
    }
}
