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
 * Pending sign-ups as one JSON string per key ({@code SET ... EX}, then {@code GET}, which keeps the time to live):
 * {@code {"accountId": "...", "sealVersion": n}}. The template is looked up on first use, so the unit tests, which start without Redis,
 * can still create the application.
 */
@Repository
class RedisSignUpPendingStore implements SignUpPendingStore {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final ObjectProvider<StringRedisTemplate> redis;

    RedisSignUpPendingStore(ObjectProvider<StringRedisTemplate> redis) {
        this.redis = redis;
    }

    @Override
    public void save(byte[] pendingHash, Pending pending, Duration timeToLive) {
        redis.getObject().opsForValue().set(RedisKeys.signUpPending(pendingHash), write(pending), timeToLive);
    }

    @Override
    public Optional<Pending> find(byte[] pendingHash) {
        return Optional.ofNullable(redis.getObject().opsForValue().get(RedisKeys.signUpPending(pendingHash)))
                .map(RedisSignUpPendingStore::read);
    }

    static String write(Pending pending) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("accountId", pending.accountId().toString());
        value.put("sealVersion", pending.sealVersion());
        return JSON.writeValueAsString(value);
    }

    static Pending read(String stored) {
        JsonNode value = JSON.readTree(stored);
        return new Pending(UUID.fromString(value.path("accountId").asString()), value.path("sealVersion").asInt());
    }
}
