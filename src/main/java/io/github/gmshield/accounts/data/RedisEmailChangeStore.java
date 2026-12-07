package io.github.gmshield.accounts.data;

import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Email-change links as one JSON string per key ({@code SET ... PX}, {@code GET}, and {@code GETDEL} to use one):
 * {@code {"accountId": "...", "sealVersion": n, "email": "<Base64 ciphertext>"}}, beside the account's pointer to its
 * newest link (the link hash in hex, with the same time to live). Saving a link swaps the pointer in one step
 * ({@code SET ... GET PX}, so it never lives without its time to live) and removes the link it named. A value this version cannot read counts as absent. The template is looked up on first use,
 * so the unit tests, which start without Redis, can still create the application.
 */
@Repository
class RedisEmailChangeStore implements EmailChangeStore {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final ObjectProvider<StringRedisTemplate> redis;

    RedisEmailChangeStore(ObjectProvider<StringRedisTemplate> redis) {
        this.redis = redis;
    }

    @Override
    public void save(byte[] linkHash, EmailChange change, Duration timeToLive) {
        ValueOperations<String, String> values = redis.getObject().opsForValue();
        String hex = RedisKeys.hex(linkHash);
        String pointer = RedisKeys.emailChangeAccount(change.accountId());
        String previous = values.setGet(pointer, hex, timeToLive);
        if (previous != null && !previous.equals(hex)) {
            redis.getObject().delete(RedisKeys.EMAIL_CHANGE + previous);
        }
        values.set(RedisKeys.emailChange(linkHash), write(change), timeToLive);
    }

    @Override
    public Optional<EmailChange> find(byte[] linkHash) {
        return newest(linkHash, read(redis.getObject().opsForValue().get(RedisKeys.emailChange(linkHash))));
    }

    @Override
    public Optional<EmailChange> take(byte[] linkHash) {
        return newest(linkHash, read(redis.getObject().opsForValue().getAndDelete(RedisKeys.emailChange(linkHash))));
    }

    /** The link, while its account's pointer still names it. */
    private Optional<EmailChange> newest(byte[] linkHash, Optional<EmailChange> link) {
        if (link.isEmpty()) {
            return link;
        }
        String pointer = redis.getObject().opsForValue().get(RedisKeys.emailChangeAccount(link.get().accountId()));
        return RedisKeys.hex(linkHash).equals(pointer) ? link : Optional.empty();
    }

    static String write(EmailChange change) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("accountId", change.accountId().toString());
        value.put("sealVersion", change.sealVersion());
        value.put("email", Base64.getEncoder().encodeToString(change.email()));
        return JSON.writeValueAsString(value);
    }

    static Optional<EmailChange> read(String stored) {
        if (stored == null) {
            return Optional.empty();
        }
        try {
            JsonNode value = JSON.readTree(stored);
            if (!value.has("accountId") || !value.has("sealVersion") || !value.has("email")) {
                return Optional.empty();
            }
            return Optional.of(new EmailChange(UUID.fromString(value.path("accountId").asString()),
                    value.path("sealVersion").asInt(), Base64.getDecoder().decode(value.path("email").asString())));
        } catch (RuntimeException unreadable) {
            return Optional.empty();
        }
    }
}
