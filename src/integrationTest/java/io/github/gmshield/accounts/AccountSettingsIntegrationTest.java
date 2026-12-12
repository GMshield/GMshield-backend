package io.github.gmshield.accounts;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.gmshield.accounts.data.AccountRow;
import io.github.gmshield.accounts.data.AccountStore;
import io.github.gmshield.accounts.data.SignInMethod;
import io.github.gmshield.accounts.service.Account;
import io.github.gmshield.accounts.service.AccountSettings;
import io.github.gmshield.accounts.service.MailStandIn;
import io.github.gmshield.accounts.service.PasswordSignIn;
import io.github.gmshield.accounts.service.Sessions;
import io.github.gmshield.accounts.service.SignIn;
import io.github.gmshield.accounts.service.SignUp;
import io.github.gmshield.library.service.Language;
import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.shared.service.Ids;
import io.github.gmshield.vault.service.Vault;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;

/**
 * Story 8.4 part A against a real PostgreSQL and Redis (test mode): V61's nullable language and theme columns and their
 * checks, a preference change that keeps the other value and leaves the seal alone, and a password change: the
 * compare-and-set of the hash at the next seal version, its audit entry, every session of the account ended and a new
 * one started that carries the stored preferences. Story 10.5: V72's first-run state, {@code done} for a row written
 * without one, its check, and a change that leaves the other preferences and the seal alone.
 */
@SpringBootTest(properties = {"GMSHIELD_MODE=test", "gmshield.jobs.sweep.enabled=false",
    "gmshield.materials.upload-sweep.enabled=false",
    "gmshield.materials.version-removal-sweep.enabled=false",
    "gmshield.library.deletion-sweep.enabled=false", "gmshield.exports.sweep.enabled=false",
    "gmshield.materials.index-retry-sweep.enabled=false",
    "gmshield.materials.index-count.enabled=false",
    "gmshield.files.dir=${java.io.tmpdir}/gmshield-deletion-it"})
@ActiveProfiles("test-mode")
class AccountSettingsIntegrationTest {

    /** Low-entropy phrases, so Gitleaks reads no secret. */
    private static final String PHRASE = "Aaaa bbbb ccc1";
    private static final String NEW_PHRASE = "Aaaa bbbb ggg1";
    private static final Pattern CONFIRM_LINK = Pattern.compile("/confirm\\?token=([A-Za-z0-9_-]{43})");

    @Autowired
    private SignUp signUp;

    @Autowired
    private PasswordSignIn passwordSignIn;

    @Autowired
    private AccountSettings settings;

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
    void preferencesAreNullUntilChosenKeepTheOtherValueAndLeaveTheSealAlone() {
        AccountRow row = passwordRow();
        assertThat(store.insert(row)).isEqualTo(AccountStore.Insert.INSERTED);
        assertThat(store.findById(row.id()).orElseThrow().language()).isNull();
        assertThat(store.findById(row.id()).orElseThrow().theme()).isNull();

        assertThat(store.updatePreferences(row.id(), null, "dark")).isTrue();
        assertThat(store.updatePreferences(row.id(), "en", null)).isTrue();

        AccountRow stored = store.findById(row.id()).orElseThrow();
        assertThat(stored.language()).isEqualTo("en");
        assertThat(stored.theme()).isEqualTo("dark");
        assertThat(stored.sealVersion()).isEqualTo(row.sealVersion());
        assertThat(stored.seal()).isEqualTo(row.seal());
        assertThat(store.updatePreferences(Ids.newId(), "en", "dark")).isFalse();
        // The checks hold only the offered values.
        assertThatThrownBy(() -> store.updatePreferences(row.id(), null, "pink"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> store.updatePreferences(row.id(), "fr", null))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(store.findById(row.id()).orElseThrow().theme()).isEqualTo("dark");
    }

    @Test
    void theFirstRunIsDoneUnlessWrittenOpenChangesAloneAndHoldsOnlyItsThreeValues() {
        // A row written without it, as every account from before V72 and the reserved one: done.
        AccountRow earlier = passwordRow();
        assertThat(store.insert(earlier)).isEqualTo(AccountStore.Insert.INSERTED);
        assertThat(jdbc.sql("select first_run from account where id = ?").param(earlier.id()).query(String.class).single())
                .isEqualTo("done");
        AccountRow row = passwordRow().withFirstRun(AccountRow.FIRST_RUN_OPEN);
        assertThat(store.insert(row)).isEqualTo(AccountStore.Insert.INSERTED);
        assertThat(store.findById(row.id()).orElseThrow().firstRun()).isEqualTo("open");
        assertThat(store.updatePreferences(row.id(), "en", "dark")).isTrue();

        assertThat(store.updatePreferences(row.id(), null, null, "skipped")).isTrue();

        AccountRow stored = store.findById(row.id()).orElseThrow();
        assertThat(stored.firstRun()).isEqualTo("skipped");
        assertThat(stored.language()).isEqualTo("en");
        assertThat(stored.theme()).isEqualTo("dark");
        assertThat(stored.sealVersion()).isEqualTo(row.sealVersion());
        assertThat(stored.seal()).isEqualTo(row.seal());
        assertThat(store.updatePreferences(row.id(), null, null, "done")).isTrue();
        assertThat(store.updatePreferences(row.id(), null, null, "open")).isTrue();
        assertThat(store.findById(row.id()).orElseThrow().firstRun()).isEqualTo("open");
        assertThatThrownBy(() -> store.updatePreferences(row.id(), null, null, "x"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(store.findById(row.id()).orElseThrow().firstRun()).isEqualTo("open");
        // Nothing of it is audited.
        assertThat(jdbc.sql("select count(*) from audit_entry where account_id = ?").param(row.id()).query(Long.class)
                .single()).isZero();
    }

    @Test
    void theTermsAreRecordedOncePerVersionAndLeaveTheSealAlone() {
        AccountRow row = passwordRow();
        assertThat(store.insert(row)).isEqualTo(AccountStore.Insert.INSERTED);
        Instant first = Instant.parse("2026-12-03T12:00:00Z");

        assertThat(store.updateTerms(row.id(), "2027-01-01", first)).isTrue();
        assertThat(store.updateTerms(row.id(), "2027-01-01", first.plusSeconds(60))).isFalse();

        AccountRow stored = store.findById(row.id()).orElseThrow();
        assertThat(stored.termsVersion()).isEqualTo("2027-01-01");
        assertThat(stored.termsAcceptedAt()).isEqualTo(first);
        assertThat(stored.sealVersion()).isEqualTo(row.sealVersion());
        assertThat(stored.seal()).isEqualTo(row.seal());
        assertThat(store.updateTerms(Ids.newId(), "2027-01-01", first)).isFalse();
    }

    @Test
    void aPasswordChangesOnlyAtTheExpectedSealVersionAndKeepsThePreferences() {
        AccountRow row = passwordRow();
        assertThat(store.insert(row)).isEqualTo(AccountStore.Insert.INSERTED);
        assertThat(store.updatePreferences(row.id(), "en", "light")).isTrue();
        AccountRow current = store.findById(row.id()).orElseThrow();

        assertThat(store.updatePassword(current.withPassword("$argon2id$b", "active", true, 3, random()), 2)).isFalse();
        assertThat(store.findById(row.id()).orElseThrow().passwordHash()).isEqualTo("$argon2id$a");

        assertThat(store.updatePassword(current.withPassword("$argon2id$b", "active", true, 2, random()), 1)).isTrue();
        AccountRow stored = store.findById(row.id()).orElseThrow();
        assertThat(stored.passwordHash()).isEqualTo("$argon2id$b");
        assertThat(stored.sealVersion()).isEqualTo(2);
        assertThat(stored.language()).isEqualTo("en");
        assertThat(stored.theme()).isEqualTo("light");
    }

    @Test
    void aChangeReplacesTheHashAuditsItEndsEverySessionAndStartsOneWithThePreferences() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String email = "it-chg-" + suffix + "@example.test";
        String username = "chg_" + suffix;
        Account answered = signUp.signUp(username, email, PHRASE, true, SignIn.TERMS_VERSION, Language.PT_BR, null);
        Sessions.Grant confirmed = signUp.confirm(link(email), PHRASE);
        Sessions.Grant other = passwordSignIn.signIn(username, PHRASE, null).session().orElseThrow();
        Account account = sessions.account(confirmed.token());
        settings.storePreferences(account, null, "dark", null);
        String setKey = "gmshield:session:account:" + answered.id();
        assertThat(redis.opsForSet().members(setKey)).hasSize(2);

        Sessions.SignedIn asking = sessions.signedIn(confirmed.token());
        assertThat(asking.method()).isEqualTo(SignInMethod.PASSWORD);
        Sessions.Grant grant = settings.changePassword(asking.account(), asking.method(), PHRASE, NEW_PHRASE,
                Language.EN);

        // F15: the new session is signed in as the asking one was, and Redis holds the method with it.
        assertThat(sessions.signedIn(grant.token()).method()).isEqualTo(SignInMethod.PASSWORD);
        assertThat(redis.opsForSet().members(setKey)).singleElement().satisfies(sessionId ->
                assertThat(redis.opsForValue().get("gmshield:session:" + sessionId))
                        .contains("\"signInMethod\":\"password\""));
        assertThat(grant.theme()).isEqualTo("dark");
        assertThat(grant.language()).isNull();
        assertThat(sessions.account(grant.token()).id()).isEqualTo(answered.id());
        assertThat(redis.opsForSet().members(setKey)).hasSize(1);
        for (String old : new String[] {confirmed.token(), other.token()}) {
            assertCode(() -> sessions.account(old), "session.required");
        }
        Map<String, Object> stored = jdbc.sql("select state, password_hash, seal_version, theme from account where id = ?")
                .param(answered.id()).query().singleRow();
        assertThat(stored.get("state")).isEqualTo("active");
        assertThat(stored.get("seal_version")).isEqualTo(3);
        assertThat(stored.get("theme")).isEqualTo("dark");
        assertThat(vault.passwordMatches(NEW_PHRASE, (String) stored.get("password_hash"))).isTrue();
        assertThat(jdbc.sql("select details::text from audit_entry where action = 'account.password_changed'"
                        + " and account_id = ?").param(answered.id()).query(String.class).single())
                .isEqualTo("{\"sealVersion\": 3}");
        assertThat(outbox.latest(email).orElseThrow().kind()).isEqualTo("password_changed");
        assertCode(() -> passwordSignIn.signIn(username, PHRASE, null), "request.credentials_wrong");
        assertThat(passwordSignIn.signIn(email, NEW_PHRASE, null).session().orElseThrow().theme()).isEqualTo("dark");
    }

    private static AccountRow passwordRow() {
        return new AccountRow(Ids.newId(), "ordinary", "active", true, null, null, random(), random(), random(), random(),
                "$argon2id$a", "v", Instant.now(), 1, random());
    }

    private static byte[] random() {
        return HexFormat.of().parseHex(UUID.randomUUID().toString().replace("-", ""));
    }

    private String link(String email) {
        Matcher link = CONFIRM_LINK.matcher(outbox.latest(email).orElseThrow().text());
        assertThat(link.find()).isTrue();
        return link.group(1);
    }

    private static void assertCode(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, String code) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ApiException.class,
                failure -> assertThat(failure.problem().code()).isEqualTo(code));
    }
}
