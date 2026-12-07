package io.github.gmshield.accounts.data;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.gmshield.shared.service.Ids;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** What the Redis stores write: hashed key names under gmshield:, and values without a token. */
class RedisValuesTest {

    private final byte[] hash = new byte[32];

    @Test
    void keysAreTheHexOfTheTokenHashUnderTheirPrefix() {
        hash[0] = (byte) 0xab;
        UUID account = Ids.newId();

        assertThat(RedisKeys.signIn(hash)).isEqualTo("gmshield:sign-in:ab" + "0".repeat(62));
        assertThat(RedisKeys.sessionToken(hash)).isEqualTo("gmshield:session:token:ab" + "0".repeat(62));
        assertThat(RedisKeys.session(account)).isEqualTo("gmshield:session:" + account);
        assertThat(RedisKeys.accountSessions(account)).isEqualTo("gmshield:session:account:" + account);
        assertThatThrownBy(() -> RedisKeys.signIn(new byte[16])).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void attemptsRoundTrip() {
        Instant expires = Instant.ofEpochSecond(1_800_000_000L);
        UUID account = Ids.newId();
        SignInAttempt started = SignInAttempt.started(expires);
        SignInAttempt identified = SignInAttempt.identified(expires, account, new byte[] {1, 2}, new byte[] {3});

        assertThat(RedisSignInAttemptStore.read(RedisSignInAttemptStore.write(started))).isEqualTo(started);
        assertThat(RedisSignInAttemptStore.read(RedisSignInAttemptStore.write(identified))).isEqualTo(identified);
        assertThat(RedisSignInAttemptStore.write(identified))
                .isEqualTo("{\"stage\":\"IDENTIFIED\",\"expiresAt\":1800000000,\"accountId\":\"" + account
                        + "\",\"googleId\":\"AQI=\",\"email\":\"Aw==\"}");
        assertThat(identified.toString()).doesNotContain("AQI=");
        assertThatThrownBy(() -> SignInAttempt.identified(expires, null, new byte[1], new byte[1]))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void sessionsRoundTrip() {
        Instant created = Instant.ofEpochMilli(1_800_000_000_123L);
        UUID id = Ids.newId();
        UUID account = Ids.newId();
        hash[0] = 0x01;
        Session started = Session.started(id, account, 3, created, hash, SignInMethod.GOOGLE);
        byte[] next = new byte[32];
        next[31] = 0x02;
        Session renewed = started.seen(created.plusSeconds(30), true)
                .renewed(next, 4, created.plusSeconds(900), created.plusSeconds(960));

        assertThat(RedisSessionStore.read(RedisSessionStore.write(started))).contains(started);
        assertThat(RedisSessionStore.read(RedisSessionStore.write(renewed))).contains(renewed);
        // F15: a renewal keeps how the session was signed in.
        assertThat(renewed.signInMethod()).isEqualTo(SignInMethod.GOOGLE);
        // Ids, times, flags, hashes and the sign-in method only: the JSON a session's key holds.
        assertThat(RedisSessionStore.write(renewed)).isEqualTo("{\"id\":\"" + id + "\",\"accountId\":\"" + account
                + "\",\"sealVersion\":4,\"createdAt\":1800000000123,\"lastSeenAt\":1800000900123,\"version\":3,"
                + "\"currentHash\":\"" + "0".repeat(62) + "02\",\"currentUsed\":false,\"signInMethod\":\"google\","
                + "\"previousHash\":\"01" + "0".repeat(62) + "\",\"overlapUntil\":1800000960123}");
        assertThat(renewed.toString()).doesNotContain("0".repeat(62));
    }

    @Test
    void aSessionStoredBeforeF15OrWithAnUnknownMethodCountsAsPassword() {
        hash[0] = 0x03;
        Session google = Session.started(Ids.newId(), Ids.newId(), 1, Instant.EPOCH, hash, SignInMethod.GOOGLE);
        String stored = RedisSessionStore.write(google);

        assertThat(RedisSessionStore.read(stored.replace(",\"signInMethod\":\"google\"", "")))
                .hasValueSatisfying(old -> assertThat(old.signInMethod()).isEqualTo(SignInMethod.PASSWORD));
        for (String other : new String[] {"\"GOOGLE\"", "\"\"", "null", "1", "true", "{}"}) {
            assertThat(RedisSessionStore.read(stored.replace("\"google\"", other))).as(other)
                    .hasValueSatisfying(read -> assertThat(read.signInMethod()).isEqualTo(SignInMethod.PASSWORD));
        }
        assertThat(RedisSessionStore.read(stored)).contains(google);
        Session password = Session.started(Ids.newId(), Ids.newId(), 1, Instant.EPOCH, hash, SignInMethod.PASSWORD);
        assertThat(RedisSessionStore.write(password)).contains("\"signInMethod\":\"password\"");
        assertThat(RedisSessionStore.read(RedisSessionStore.write(password))).contains(password);
        assertThatThrownBy(() -> Session.started(Ids.newId(), Ids.newId(), 1, Instant.EPOCH, hash, null))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void aStory19RecordOrADamagedValueIsNoSession() {
        // What Story 1.9 wrote under gmshield:session:<hex>: no id, no times of 1.10, no hashes.
        String story19 = "{\"accountId\":\"" + Ids.newId() + "\",\"sealVersion\":1,\"createdAt\":1800000000}";

        for (String stored : new String[] {story19, "", "not json", "[]", "{\"id\":\"x\"}", null,
                RedisSessionStore.write(Session.started(Ids.newId(), Ids.newId(), 1, Instant.EPOCH, hash, SignInMethod.PASSWORD))
                        .replace("\"currentHash\":\"", "\"currentHash\":\"zz")}) {
            assertThat(RedisSessionStore.read(stored)).as(String.valueOf(stored)).isEmpty();
        }
    }

    @Test
    void emailChangesRoundTripWithTheAddressOnlyAsCiphertext() {
        UUID account = Ids.newId();
        hash[0] = (byte) 0xcd;
        EmailChangeStore.EmailChange change = new EmailChangeStore.EmailChange(account, 4, new byte[] {1, 2, 3});

        assertThat(RedisKeys.emailChange(hash)).isEqualTo("gmshield:email-change:cd" + "0".repeat(62));
        assertThat(RedisKeys.emailChangeAccount(account)).isEqualTo("gmshield:email-change:account:" + account);
        assertThat(RedisEmailChangeStore.write(change))
                .isEqualTo("{\"accountId\":\"" + account + "\",\"sealVersion\":4,\"email\":\"AQID\"}");
        assertThat(RedisEmailChangeStore.read(RedisEmailChangeStore.write(change))).contains(change);
        assertThat(change.toString()).doesNotContain("AQID").contains("3 bytes");
        for (String stored : new String[] {null, "", "not json", "{\"accountId\":\"" + account + "\",\"sealVersion\":1}",
                "{\"accountId\":\"x\",\"sealVersion\":1,\"email\":\"AQID\"}"}) {
            assertThat(RedisEmailChangeStore.read(stored)).as(String.valueOf(stored)).isEmpty();
        }
    }
}
