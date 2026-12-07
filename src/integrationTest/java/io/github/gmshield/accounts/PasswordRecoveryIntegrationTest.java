package io.github.gmshield.accounts;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.gmshield.accounts.data.AccountRow;
import io.github.gmshield.accounts.data.AccountStore;
import io.github.gmshield.accounts.service.Account;
import io.github.gmshield.accounts.service.MailStandIn;
import io.github.gmshield.accounts.service.PasswordRecovery;
import io.github.gmshield.accounts.service.PasswordSignIn;
import io.github.gmshield.accounts.service.Sessions;
import io.github.gmshield.accounts.service.SignIn;
import io.github.gmshield.accounts.service.SignUp;
import io.github.gmshield.library.service.Language;
import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.shared.service.Ids;
import io.github.gmshield.vault.service.Vault;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Story 8.3 against a real PostgreSQL and Redis (test mode): the recovery link kept in Redis only as its keyed hash
 * with the account id and seal version, for 30 minutes; the reset's compare-and-set of the password hash, its audit
 * entry and the link taken once; an unconfirmed account confirmed by it, its confirmation row gone; and the end of
 * every session of the account in one Lua script (records, current and previous token pointers, and the set).
 */
@SpringBootTest(properties = {"GMSHIELD_MODE=test", "gmshield.jobs.sweep.enabled=false",
    "gmshield.materials.upload-sweep.enabled=false",
    "gmshield.materials.version-removal-sweep.enabled=false",
    "gmshield.library.deletion-sweep.enabled=false", "gmshield.exports.sweep.enabled=false",
    "gmshield.materials.index-retry-sweep.enabled=false",
    "gmshield.materials.index-count.enabled=false",
    "gmshield.files.dir=${java.io.tmpdir}/gmshield-deletion-it"})
@ActiveProfiles("test-mode")
class PasswordRecoveryIntegrationTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** Low-entropy phrases, so Gitleaks reads no secret. */
    private static final String PHRASE = "aaaa bbbb cccc";
    private static final String NEW_PHRASE = "aaaa bbbb eeee";
    private static final Pattern CONFIRM_LINK = Pattern.compile("/confirm\\?token=([A-Za-z0-9_-]{43})");
    private static final Pattern RECOVERY_LINK = Pattern.compile("/reset-password\\?token=([A-Za-z0-9_-]{43})");

    @Autowired
    private SignUp signUp;

    @Autowired
    private PasswordRecovery recovery;

    @Autowired
    private PasswordSignIn passwordSignIn;

    @Autowired
    private Sessions sessions;

    @Autowired
    private MailStandIn outbox;

    @Autowired
    private Vault vault;

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private AccountStore store;

    @Autowired
    private StringRedisTemplate redis;

    @Test
    void aResetReplacesTheHashOnceAndEndsEverySessionOfTheAccount() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String email = "it-rec-" + suffix + "@example.test";
        String username = "rec_" + suffix;
        Account answered = signUp.signUp(username, email, PHRASE, true, SignIn.TERMS_VERSION, Language.PT_BR, null);
        Sessions.Grant confirmed = signUp.confirm(link(CONFIRM_LINK, email), PHRASE);
        Sessions.Grant second = passwordSignIn.signIn(username, PHRASE, null).session().orElseThrow();
        // A renewed session has a previous token too.
        Sessions.Grant renewed = sessions.renew(second.token());
        String setKey = "gmshield:session:account:" + answered.id();
        Set<String> sessionIds = redis.opsForSet().members(setKey);
        assertThat(sessionIds).hasSize(2);
        List<String> keys = new ArrayList<>(List.of(setKey));
        for (String id : sessionIds) {
            String record = "gmshield:session:" + id;
            JsonNode session = JSON.readTree(redis.opsForValue().get(record));
            keys.add(record);
            keys.add("gmshield:session:token:" + session.path("currentHash").asString());
            if (session.has("previousHash")) {
                keys.add("gmshield:session:token:" + session.path("previousHash").asString());
            }
        }
        assertThat(keys).hasSize(6);
        assertThat(redis.countExistingKeys(keys)).isEqualTo(6);
        String oldHash = jdbc.sql("select password_hash from account where id = ?").param(answered.id())
                .query(String.class).single();

        recovery.request(email.toUpperCase(java.util.Locale.ROOT), Language.EN, null);

        String token = link(RECOVERY_LINK, email);
        String linkKey = "gmshield:recovery:" + HexFormat.of().formatHex(vault.tokenHash("password-recovery", token));
        assertThat(redis.opsForValue().get(linkKey))
                .isEqualTo("{\"accountId\":\"" + answered.id() + "\",\"sealVersion\":2}");
        assertThat(redis.getExpire(linkKey, TimeUnit.MILLISECONDS)).isBetween(1_700_000L, 1_800_000L);
        recovery.check(token);
        assertThat(redis.hasKey(linkKey)).isTrue();

        Sessions.Grant grant = recovery.reset(token, NEW_PHRASE);

        assertThat(sessions.account(grant.token()).id()).isEqualTo(answered.id());
        assertThat(redis.countExistingKeys(keys.subList(1, keys.size()))).isZero();
        // The set holds only the new session.
        assertThat(redis.opsForSet().members(setKey)).hasSize(1).doesNotContainAnyElementsOf(sessionIds);
        for (String old : new String[] {confirmed.token(), second.token(), renewed.token()}) {
            assertCode(() -> sessions.account(old), "session.required");
        }
        Map<String, Object> stored = jdbc.sql("select state, confirmed, password_hash, seal_version, terms_version"
                + " from account where id = ?").param(answered.id()).query().singleRow();
        assertThat(stored.get("terms_version")).isEqualTo(SignIn.TERMS_VERSION);
        assertThat(stored.get("seal_version")).isEqualTo(3);
        assertThat((String) stored.get("password_hash")).isNotEqualTo(oldHash).startsWith("$argon2id$");
        assertThat(vault.passwordMatches(NEW_PHRASE, (String) stored.get("password_hash"))).isTrue();
        assertThat(jdbc.sql("select details::text from audit_entry where action = 'account.password_reset' and account_id = ?")
                .param(answered.id()).query(String.class).single()).isEqualTo("{\"sealVersion\": 3}");
        assertThat(redis.hasKey(linkKey)).isFalse();
        assertCode(() -> recovery.reset(token, NEW_PHRASE), "request.recovery_invalid");
        assertCode(() -> passwordSignIn.signIn(username, PHRASE, null), "request.credentials_wrong");
        assertThat(passwordSignIn.signIn(email, NEW_PHRASE, null).session()).isPresent();
    }

    @Test
    void aResetOfAnUnconfirmedAccountConfirmsItAndRemovesItsConfirmationLink() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String email = "it-recu-" + suffix + "@example.test";
        Account answered = signUp.signUp("recu_" + suffix, email, PHRASE, true, SignIn.TERMS_VERSION, Language.PT_BR, null);
        String confirmation = link(CONFIRM_LINK, email);

        recovery.request(email, Language.PT_BR, null);
        Sessions.Grant grant = recovery.reset(link(RECOVERY_LINK, email), NEW_PHRASE);

        assertThat(sessions.account(grant.token()).id()).isEqualTo(answered.id());
        Map<String, Object> stored = jdbc.sql("select state, confirmed, seal_version, terms_version from account where id = ?")
                .param(answered.id()).query().singleRow();
        assertThat(stored.get("terms_version")).isEqualTo(SignIn.NO_TERMS_VERSION);
        assertThat(sessions.account(grant.token()).termsAccepted()).isFalse();
        assertThat(stored.get("state")).isEqualTo("active");
        assertThat(stored.get("confirmed")).isEqualTo(true);
        assertThat(stored.get("seal_version")).isEqualTo(2);
        assertThat(jdbc.sql("select count(*) from account_confirmation where account_id = ?").param(answered.id())
                .query(Long.class).single()).isZero();
        assertThat(jdbc.sql("select action from audit_entry where account_id = ?").param(answered.id())
                .query(String.class).list()).containsExactlyInAnyOrder("account.confirmed", "account.password_reset");
        assertCode(() -> signUp.confirm(confirmation, PHRASE), "request.confirmation_invalid");
    }

    @Test
    void aPasswordChangesOnlyAtTheExpectedSealVersion() {
        AccountRow row = new AccountRow(Ids.newId(), "ordinary", "unconfirmed", false, null, null, random(), random(),
                random(), random(), "$argon2id$a", "v", Instant.now(), 1, random());
        assertThat(store.insert(row)).isEqualTo(AccountStore.Insert.INSERTED);

        assertThat(store.updatePassword(row.withPassword("$argon2id$b", "active", true, 3, random()), 2)).isFalse();

        Map<String, Object> unchanged = jdbc.sql("select state, confirmed, password_hash, seal_version from account where id = ?")
                .param(row.id()).query().singleRow();
        assertThat(unchanged).containsEntry("state", "unconfirmed").containsEntry("confirmed", false)
                .containsEntry("password_hash", "$argon2id$a").containsEntry("seal_version", 1);

        byte[] seal = random();
        assertThat(store.updatePassword(row.withPassword("$argon2id$b", "active", true, 2, seal), 1)).isTrue();

        AccountRow stored = store.findById(row.id()).orElseThrow();
        assertThat(stored.state()).isEqualTo("active");
        assertThat(stored.confirmed()).isTrue();
        assertThat(stored.passwordHash()).isEqualTo("$argon2id$b");
        assertThat(stored.sealVersion()).isEqualTo(2);
        assertThat(stored.seal()).isEqualTo(seal);
        assertThat(stored.usernameFingerprint()).isEqualTo(row.usernameFingerprint());
    }

    private static byte[] random() {
        return HexFormat.of().parseHex(UUID.randomUUID().toString().replace("-", ""));
    }

    private String link(Pattern pattern, String email) {
        Matcher link = pattern.matcher(outbox.latest(email).orElseThrow().text());
        assertThat(link.find()).isTrue();
        return link.group(1);
    }

    private static void assertCode(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, String code) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ApiException.class,
                failure -> assertThat(failure.problem().code()).isEqualTo(code));
    }
}
