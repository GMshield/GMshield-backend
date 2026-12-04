package io.github.gmshield.accounts;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.gmshield.accounts.data.AccountRow;
import io.github.gmshield.accounts.data.AccountStore;
import io.github.gmshield.accounts.service.Account;
import io.github.gmshield.accounts.service.Accounts;
import io.github.gmshield.accounts.service.MailStandIn;
import io.github.gmshield.accounts.service.OutgoingMail;
import io.github.gmshield.accounts.service.PasswordSignIn;
import io.github.gmshield.accounts.service.Sessions;
import io.github.gmshield.accounts.service.SignIn;
import io.github.gmshield.accounts.service.SignUp;
import io.github.gmshield.library.service.Language;
import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.shared.service.Ids;
import io.github.gmshield.vault.service.Vault;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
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
 * Story 8.1 part A against a real PostgreSQL and Redis (test mode): V60's columns, check and partial unique index, and
 * a sign-up and its confirmation through {@link SignUp}: the unconfirmed row with only an Argon2id hash and ciphertexts,
 * no library and its first-run guidance open (Story 10.5), the link stored only as its keyed hash, then in one transaction the account active and confirmed
 * at seal version 2, the link gone and {@code account.confirmed} audited, and a session in Redis; the link works once.
 * Part B: the pending sign-up in Redis (only the account id, for one hour) and its resend. Story 8.2: password sign-in
 * by username and by address, found through their fingerprints in PostgreSQL, with its session in Redis; part B: a
 * Google sign-in linked to the password account at its address, the compare-and-set of the Google id (a stale seal
 * version, a Google id another row holds) and the linked row's seal.
 */
@SpringBootTest(properties = {"GMSHIELD_MODE=test", "gmshield.jobs.sweep.enabled=false",
    "gmshield.materials.upload-sweep.enabled=false",
    "gmshield.materials.version-removal-sweep.enabled=false",
    "gmshield.library.deletion-sweep.enabled=false", "gmshield.exports.sweep.enabled=false",
    "gmshield.materials.index-retry-sweep.enabled=false",
    "gmshield.materials.index-count.enabled=false",
    "gmshield.files.dir=${java.io.tmpdir}/gmshield-deletion-it"})
@ActiveProfiles("test-mode")
class SignUpIntegrationTest {

    /** The earlier signer's choice in the takeover tests; named without "password" so Gitleaks reads no secret. */
    private static final String INTRUDER_PHRASE = "Senha-Do-Intruso-9";

    private static final String PASSWORD = "Lanterna-Azul-77";
    private static final Pattern LINK = Pattern.compile("/confirm\\?token=([A-Za-z0-9_-]{43})");

    @Autowired
    private SignUp signUp;

    @Autowired
    private Accounts accounts;

    @Autowired
    private PasswordSignIn passwordSignIn;

    @Autowired
    private SignIn signIn;

    @Autowired
    private AccountStore store;

    @Autowired
    private Sessions sessions;

    @Autowired
    private MailStandIn outbox;

    @Autowired
    private Vault vault;

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private StringRedisTemplate redis;

    @Test
    void v60MakesTheGoogleColumnsNullableAndAddsThePasswordHashAndTheConfirmationTable() {
        List<Map<String, Object>> columns = jdbc.sql("select column_name, is_nullable, data_type from information_schema.columns"
                + " where table_name = 'account' and column_name in ('google_id', 'google_id_fingerprint', 'password_hash')"
                + " order by column_name").query().listOfRows();
        assertThat(columns).extracting(row -> row.get("column_name") + ":" + row.get("is_nullable") + ":" + row.get("data_type"))
                .containsExactly("google_id:YES:bytea", "google_id_fingerprint:YES:bytea", "password_hash:YES:text");
        assertThat(jdbc.sql("select indexdef from pg_indexes where indexname = 'account_password_email_fingerprint_key'")
                .query(String.class).single()).contains("UNIQUE").contains("(email_fingerprint)").contains("google_id IS NULL");
        assertThat(jdbc.sql("select indexdef from pg_indexes where indexname = 'account_email_fingerprint_idx'")
                .query(String.class).single()).doesNotContain("UNIQUE").contains("(email_fingerprint)").doesNotContain("WHERE");
        assertThat(jdbc.sql("select count(*) from information_schema.columns where table_name = 'account_confirmation'")
                .query(Long.class).single()).isEqualTo(4);
    }

    @Test
    void theTableRefusesAnAccountWithoutCredentialsAndASecondPasswordAccountForOneAddress() {
        byte[] email = random();
        // Neither a Google id nor a password hash.
        assertThatThrownBy(() -> insert(Ids.newId(), null, null, email, null))
                .isInstanceOf(DataIntegrityViolationException.class);
        // A Google id without its fingerprint.
        assertThatThrownBy(() -> insert(Ids.newId(), random(), null, email, "$argon2id$x"))
                .isInstanceOf(DataIntegrityViolationException.class);

        assertThat(store.insert(row(null, null, email, "$argon2id$a"))).isEqualTo(AccountStore.Insert.INSERTED);
        // A second password account with the address: the store's EMAIL_TAKEN, nothing written.
        assertThat(store.insert(row(null, null, email, "$argon2id$b"))).isEqualTo(AccountStore.Insert.EMAIL_TAKEN);
        // A Google account may share it: Story 8.2 links a Google sign-in to the password account instead of making
        // one, but an account made by a first Google sign-in before then keeps its own row.
        assertThat(store.insert(row(random(), random(), email, null))).isEqualTo(AccountStore.Insert.INSERTED);
        assertThat(store.findByEmailFingerprint(email)).hasSize(2);
    }

    @Test
    void anInsertTellsATakenUsernameFromATakenAddress() {
        byte[] heldByGoogle = random();
        byte[] heldByPassword = random();
        byte[] passwordEmail = random();
        assertThat(store.insert(row(random(), random(), random(), heldByGoogle, null))).isEqualTo(AccountStore.Insert.INSERTED);
        assertThat(store.insert(row(null, null, passwordEmail, heldByPassword, "$argon2id$a")))
                .isEqualTo(AccountStore.Insert.INSERTED);

        // A username held by a Google row or by a password row, at a new address.
        assertThat(store.insert(row(null, null, random(), heldByGoogle, "$argon2id$b")))
                .isEqualTo(AccountStore.Insert.USERNAME_TAKEN);
        assertThat(store.insert(row(null, null, random(), heldByPassword, "$argon2id$c")))
                .isEqualTo(AccountStore.Insert.USERNAME_TAKEN);
        // At the password row's address the taken address comes first, whatever the username: a free one, another
        // row's, or its own (the same new-address form sent twice), so the second answer is the uniform one.
        assertThat(store.insert(row(null, null, passwordEmail, random(), "$argon2id$e")))
                .isEqualTo(AccountStore.Insert.EMAIL_TAKEN);
        assertThat(store.insert(row(null, null, passwordEmail, heldByGoogle, "$argon2id$d")))
                .isEqualTo(AccountStore.Insert.EMAIL_TAKEN);
        assertThat(store.insert(row(null, null, passwordEmail, heldByPassword, "$argon2id$f")))
                .isEqualTo(AccountStore.Insert.EMAIL_TAKEN);
        // A Google row is never EMAIL_TAKEN: its username conflict stays USERNAME_TAKEN.
        assertThat(store.insert(row(random(), random(), passwordEmail, heldByPassword, null)))
                .isEqualTo(AccountStore.Insert.USERNAME_TAKEN);
        assertThat(store.findByEmailFingerprint(passwordEmail)).hasSize(1);
    }

    @Test
    void credentialsChangeOnlyAtTheExpectedSealVersionAndNeverToAnotherRowsUsername() {
        byte[] heldByOther = random();
        assertThat(store.insert(row(random(), random(), random(), heldByOther, null))).isEqualTo(AccountStore.Insert.INSERTED);
        AccountRow mine = row(null, null, random(), random(), "$argon2id$a");
        assertThat(store.insert(mine)).isEqualTo(AccountStore.Insert.INSERTED);
        Instant renewed = Instant.parse("2026-12-03T12:00:00Z");

        assertThat(store.updateCredentials(mine.withCredentials(random(), heldByOther, "$argon2id$b", "2026-12-03", renewed, 2, random()), 1))
                .isEqualTo(AccountStore.Update.USERNAME_TAKEN);
        assertThat(store.updateCredentials(mine.withCredentials(random(), random(), "$argon2id$b", "2026-12-03", renewed, 3, random()), 2))
                .isEqualTo(AccountStore.Update.STALE);
        // Its own username again is no conflict.
        AccountRow changed = mine.withCredentials(random(), mine.usernameFingerprint(), "$argon2id$b", "2026-12-03", renewed, 2,
                random());
        assertThat(store.updateCredentials(changed, 1)).isEqualTo(AccountStore.Update.UPDATED);
        AccountRow stored = store.findById(mine.id()).orElseThrow();
        assertThat(stored.passwordHash()).isEqualTo("$argon2id$b");
        assertThat(stored.sealVersion()).isEqualTo(2);
        assertThat(stored.termsVersion()).isEqualTo("2026-12-03");
        assertThat(stored.termsAcceptedAt()).isEqualTo(renewed);
    }

    @Test
    void aLaterSignUpOfAnUnconfirmedAddressTakesItAndOnlyTheLaterPasswordConfirms() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String email = "it-take-" + suffix + "@example.test";
        signUp.signUp("first_" + suffix, email, INTRUDER_PHRASE, true, SignIn.TERMS_VERSION, Language.EN, null);
        String firstToken = token(email);
        String owner = "owner_" + suffix;

        signUp.signUp(owner, email, PASSWORD, true, SignIn.TERMS_VERSION, Language.EN, null);

        String token = token(email);
        assertCode(() -> signUp.confirm(firstToken, INTRUDER_PHRASE), "request.confirmation_invalid");
        assertCode(() -> signUp.confirm(token, INTRUDER_PHRASE), "request.password_wrong");
        Sessions.Grant grant = signUp.confirm(token, PASSWORD);
        assertThat(accounts.byId(sessions.account(grant.token()).id()).orElseThrow().username()).isEqualTo(owner);
        assertThat(jdbc.sql("select seal_version from account where username_fingerprint = ?")
                .param(vault.fingerprint("account", "username", owner.toLowerCase(Locale.ROOT))).query(Integer.class)
                .single()).isEqualTo(3);
    }

    @Test
    void aSignUpThenItsLinkMakeAnActiveAccountWithASessionOnce() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String email = "it-" + suffix + "@example.test";
        String username = "it_" + suffix;

        signUp.signUp(username, email, PASSWORD, true, SignIn.TERMS_VERSION, Language.EN, null);

        AccountRow row = store.findByEmailFingerprint(vault.fingerprint("account", "email", email.toLowerCase(Locale.ROOT)))
                .getFirst();
        Map<String, Object> stored = jdbc.sql("select state, confirmed, google_id, google_id_fingerprint, password_hash,"
                + " seal_version, first_run from account where id = ?").param(row.id()).query().singleRow();
        assertThat(stored.get("state")).isEqualTo("unconfirmed");
        assertThat(stored.get("confirmed")).isEqualTo(false);
        assertThat(stored.get("google_id")).isNull();
        assertThat(stored.get("google_id_fingerprint")).isNull();
        assertThat((String) stored.get("password_hash")).startsWith("$argon2id$v=19$m=19456,t=2,p=1$");
        assertThat(vault.passwordMatches(PASSWORD, (String) stored.get("password_hash"))).isTrue();
        // Story 10.5: no starter library; the first-run guidance is open.
        assertThat(stored.get("first_run")).isEqualTo("open");
        assertThat(jdbc.sql("select count(*) from system where owner_id = ?").param(row.id()).query(Long.class).single())
                .isZero();
        assertThat(jdbc.sql("select count(*) from campaign where owner_id = ?").param(row.id()).query(Long.class).single())
                .isZero();
        OutgoingMail mail = outbox.latest(email).orElseThrow();
        assertThat(mail.subject()).isEqualTo("Confirm your address on GMshield");
        Matcher link = LINK.matcher(mail.text());
        assertThat(link.find()).isTrue();
        String token = link.group(1);
        Map<String, Object> confirmation = jdbc.sql("select token_hash, expires_at from account_confirmation"
                + " where account_id = ?").param(row.id()).query().singleRow();
        assertThat((byte[]) confirmation.get("token_hash")).isEqualTo(vault.tokenHash("account-confirmation", token));
        assertThat(((java.sql.Timestamp) confirmation.get("expires_at")).toInstant())
                .isBetween(Instant.now().plus(23, ChronoUnit.HOURS), Instant.now().plus(25, ChronoUnit.HOURS));

        // A wrong password leaves everything as it was.
        assertCode(() -> signUp.confirm(token, "Outra-Senha-Longa-3"), "request.password_wrong");
        assertThat(jdbc.sql("select count(*) from account_confirmation where account_id = ?").param(row.id())
                .query(Long.class).single()).isEqualTo(1);

        Sessions.Grant grant = signUp.confirm(token, PASSWORD);

        assertThat(sessions.account(grant.token()).id()).isEqualTo(row.id());
        Map<String, Object> active = jdbc.sql("select state, confirmed, seal_version, password_hash from account where id = ?")
                .param(row.id()).query().singleRow();
        assertThat(active.get("state")).isEqualTo("active");
        assertThat(active.get("confirmed")).isEqualTo(true);
        assertThat(active.get("seal_version")).isEqualTo(2);
        assertThat(active.get("password_hash")).isEqualTo(stored.get("password_hash"));
        assertThat(accounts.byId(row.id()).orElseThrow().username()).isEqualTo(username);
        assertThat(jdbc.sql("select count(*) from account_confirmation where account_id = ?").param(row.id())
                .query(Long.class).single()).isZero();
        assertThat(jdbc.sql("select details::text from audit_entry where action = 'account.confirmed' and account_id = ?")
                .param(row.id()).query(String.class).single()).isEqualTo("{\"sealVersion\": 2}");

        assertCode(() -> signUp.confirm(token, PASSWORD), "request.confirmation_invalid");
        // A sign-up of the address now gets the "account exists" mail and changes nothing.
        signUp.signUp("other_" + suffix, email.toUpperCase(Locale.ROOT), "Outra-Senha-Longa-3", true, SignIn.TERMS_VERSION, Language.PT_BR, null);
        assertThat(outbox.latest(email).orElseThrow().kind()).isEqualTo("account_exists");
        assertThat(jdbc.sql("select count(*) from account where email_fingerprint = ?").param(row.emailFingerprint())
                .query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void aPendingSignUpIsKeptInRedisForAnHourAndItsResendReplacesTheLink() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String email = "it-resend-" + suffix + "@example.test";
        String username = "resend_" + suffix;
        Account answered = signUp.signUp(username, email, PASSWORD, true, SignIn.TERMS_VERSION, Language.PT_BR, null);
        UUID accountId = answered.id();
        String firstToken = token(email);

        String pending = signUp.pending(answered);

        assertThat(pending).matches("[A-Za-z0-9_-]{43}");
        String key = "gmshield:sign-up:pending:" + HexFormat.of().formatHex(vault.tokenHash("sign-up-pending", pending));
        assertThat(redis.opsForValue().get(key)).isEqualTo("{\"accountId\":\"" + accountId + "\",\"sealVersion\":1}");
        long before = redis.getExpire(key, TimeUnit.MILLISECONDS);
        assertThat(before).isBetween(3_500_000L, 3_600_000L);

        signUp.resend(pending, Language.EN);

        String token = token(email);
        assertThat(token).isNotEqualTo(firstToken);
        assertThat(outbox.latest(email).orElseThrow().text()).contains("Hello, " + username + "!");
        // The resend read the pending without extending it: a SET again would put it back to a full hour, above the
        // milliseconds left before the resend.
        assertThat(redis.getExpire(key, TimeUnit.MILLISECONDS)).isPositive().isLessThanOrEqualTo(before);
        assertCode(() -> signUp.confirm(firstToken, PASSWORD), "request.confirmation_invalid");
        Sessions.Grant grant = signUp.confirm(token, PASSWORD);
        assertThat(sessions.account(grant.token()).id()).isEqualTo(accountId);

        // Once confirmed, the same pending sends the "account exists" mail; an unknown one is invalid.
        signUp.resend(pending, Language.EN);
        assertThat(outbox.latest(email).orElseThrow().kind()).isEqualTo("account_exists");
        assertCode(() -> signUp.resend("A".repeat(43), Language.EN), "request.pending_invalid");
        redis.delete(key);
        assertCode(() -> signUp.resend(pending, Language.EN), "request.pending_invalid");
    }

    @Test
    void aPasswordSignsInByUsernameOrAddressWhateverTheirCase() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String email = "it-signin-" + suffix + "@example.test";
        String username = "Entra_" + suffix;
        // A low-entropy phrase, so Gitleaks reads no secret.
        String phrase = "aaaa bbbb cccc";
        Account answered = signUp.signUp(username, email, phrase, true, SignIn.TERMS_VERSION, Language.PT_BR, null);
        String firstToken = token(email);

        // Unconfirmed: the right password gets a pending, kept in Redis, that sends the link again.
        PasswordSignIn.Outcome unconfirmed = passwordSignIn.signIn(email.toUpperCase(Locale.ROOT), phrase, null);
        assertThat(unconfirmed.session()).isEmpty();
        String pending = unconfirmed.pending().orElseThrow();
        String key = "gmshield:sign-up:pending:" + HexFormat.of().formatHex(vault.tokenHash("sign-up-pending", pending));
        assertThat(redis.opsForValue().get(key)).isEqualTo("{\"accountId\":\"" + answered.id() + "\",\"sealVersion\":1}");
        signUp.resend(pending, Language.PT_BR);
        String token = token(email);
        assertThat(token).isNotEqualTo(firstToken);
        signUp.confirm(token, phrase);

        for (String login : new String[] {username, username.toLowerCase(Locale.ROOT), " " + email.toUpperCase(Locale.ROOT)}) {
            Sessions.Grant grant = passwordSignIn.signIn(login, phrase, null).session().orElseThrow();
            assertThat(sessions.account(grant.token()).id()).as(login).isEqualTo(answered.id());
        }
        assertThat(accounts.byUsername(username.toUpperCase(Locale.ROOT)).orElseThrow().id()).isEqualTo(answered.id());
        assertCode(() -> passwordSignIn.signIn(username, "aaaa bbbb dddd", null), "request.credentials_wrong");
        assertCode(() -> passwordSignIn.signIn("ninguem_" + suffix, phrase, null), "request.credentials_wrong");
        assertCode(() -> passwordSignIn.signIn("ninguem-" + suffix + "@example.test", phrase, null), "request.credentials_wrong");
    }

    @Test
    void theGoogleIdChangesOnlyAtTheExpectedSealVersionAndNeverToAnotherRowsGoogleId() {
        byte[] heldByOther = random();
        assertThat(store.insert(row(random(), heldByOther, random(), null))).isEqualTo(AccountStore.Insert.INSERTED);
        AccountRow mine = row(null, null, random(), "$argon2id$a");
        assertThat(store.insert(mine)).isEqualTo(AccountStore.Insert.INSERTED);

        assertThat(store.updateGoogle(mine.withGoogle(random(), heldByOther, "active", true, null, 2, random()), 1))
                .isEqualTo(AccountStore.GoogleUpdate.GOOGLE_ID_TAKEN);
        assertThat(store.updateGoogle(mine.withGoogle(random(), random(), "active", true, null, 3, random()), 2))
                .isEqualTo(AccountStore.GoogleUpdate.STALE);
        byte[] fingerprint = random();
        assertThat(store.updateGoogle(mine.withGoogle(random(), fingerprint, "active", true, null, 2, random()), 1))
                .isEqualTo(AccountStore.GoogleUpdate.UPDATED);
        AccountRow stored = store.findById(mine.id()).orElseThrow();
        assertThat(stored.googleIdFingerprint()).isEqualTo(fingerprint);
        assertThat(stored.state()).isEqualTo("active");
        assertThat(stored.confirmed()).isTrue();
        assertThat(stored.passwordHash()).isNull();
        assertThat(stored.sealVersion()).isEqualTo(2);
    }

    @Test
    void aGoogleSignInAtAConfirmedPasswordAccountsAddressLinksItAndThePasswordStillSignsIn() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String email = "it-link-" + suffix + "@gmail.com";
        String username = "link_" + suffix;
        // A low-entropy phrase, so Gitleaks reads no secret.
        String phrase = "aaaa bbbb cccc";
        Account answered = signUp.signUp(username, email, phrase, true, SignIn.TERMS_VERSION, Language.PT_BR, null);
        Sessions.Grant confirmed = signUp.confirm(token(email), phrase);
        String sub = "it-link-" + suffix;

        SignIn.Outcome outcome = googleCallback(sub, email.toUpperCase(Locale.ROOT), Language.EN);

        Sessions.Grant grant = outcome.session().orElseThrow();
        assertThat(sessions.account(grant.token()).id()).isEqualTo(answered.id());
        // Linked at seal version 3, then Google's spelling of the address at 4; the confirmation's session must renew.
        Map<String, Object> stored = jdbc.sql("select state, confirmed, google_id_fingerprint, password_hash, seal_version,"
                + " terms_version from account where id = ?").param(answered.id()).query().singleRow();
        assertThat(stored.get("state")).isEqualTo("active");
        assertThat(stored.get("confirmed")).isEqualTo(true);
        assertThat((byte[]) stored.get("google_id_fingerprint")).isEqualTo(vault.fingerprint("account", "google_id", sub));
        assertThat((String) stored.get("password_hash")).startsWith("$argon2id$");
        assertThat(stored.get("seal_version")).isEqualTo(4);
        assertThat(stored.get("terms_version")).isEqualTo(SignIn.TERMS_VERSION);
        assertCode(() -> sessions.account(confirmed.token()), "session.renewal_required");
        // The linked row's seal verifies, with both the Google id and the password hash.
        Account linked = accounts.byId(answered.id()).orElseThrow();
        assertThat(linked.googleId()).isEqualTo(sub);
        assertThat(linked.username()).isEqualTo(username);
        assertThat(jdbc.sql("select details::text from audit_entry where action = 'account.google_linked' and account_id = ?")
                .param(answered.id()).query(String.class).single()).isEqualTo("{\"sealVersion\": 3}");
        OutgoingMail notice = outbox.latest(email).orElseThrow();
        assertThat(notice.kind()).isEqualTo("google_linked");
        assertThat(notice.subject()).isEqualTo("Your account now also signs in with Google");

        Sessions.Grant byPassword = passwordSignIn.signIn(username, phrase, null).session().orElseThrow();
        assertThat(sessions.account(byPassword.token()).id()).isEqualTo(answered.id());
        Sessions.Grant again = googleCallback(sub, email, Language.EN).session().orElseThrow();
        assertThat(sessions.account(again.token()).id()).isEqualTo(answered.id());
    }

    @Test
    void aGoogleSignInAtAnUnconfirmedAddressTakesTheAccountAndRemovesItsPasswordAndLink() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String email = "it-squat-" + suffix + "@gmail.com";
        Account answered = signUp.signUp("squat_" + suffix, email, INTRUDER_PHRASE, true, SignIn.TERMS_VERSION, Language.PT_BR, null);
        String link = token(email);

        Sessions.Grant grant = googleCallback("it-squat-" + suffix, email, Language.PT_BR).session().orElseThrow();

        assertThat(sessions.account(grant.token()).id()).isEqualTo(answered.id());
        Map<String, Object> stored = jdbc.sql("select state, confirmed, password_hash, seal_version, terms_version"
                + " from account where id = ?").param(answered.id()).query().singleRow();
        assertThat(stored.get("terms_version")).isEqualTo(SignIn.NO_TERMS_VERSION);
        assertThat(sessions.account(grant.token()).termsAccepted()).isFalse();
        assertThat(stored.get("state")).isEqualTo("active");
        assertThat(stored.get("confirmed")).isEqualTo(true);
        assertThat(stored.get("password_hash")).isNull();
        assertThat(stored.get("seal_version")).isEqualTo(2);
        assertThat(jdbc.sql("select count(*) from account_confirmation where account_id = ?").param(answered.id())
                .query(Long.class).single()).isZero();
        assertThat(jdbc.sql("select action from audit_entry where account_id = ? order by at, action")
                .param(answered.id()).query(String.class).list())
                .containsExactlyInAnyOrder("account.google_linked", "account.confirmed");
        assertThat(accounts.byId(answered.id()).orElseThrow().active()).isTrue();
        assertCode(() -> passwordSignIn.signIn(email, INTRUDER_PHRASE, null), "request.credentials_wrong");
        assertCode(() -> signUp.confirm(link, INTRUDER_PHRASE), "request.confirmation_invalid");
        assertThat(outbox.latest(email).orElseThrow().subject()).isEqualTo("Sua conta agora entra com Google");
    }

    /** A Google sign-in through test mode's stand-in, with this identity. */
    private SignIn.Outcome googleCallback(String sub, String email, Language language) {
        SignIn.Started started = signIn.start();
        Matcher state = Pattern.compile("[?&]state=([^&]+)").matcher(started.authorizationUrl());
        assertThat(state.find()).isTrue();
        return signIn.callback(started.attemptToken(), java.net.URLDecoder.decode(state.group(1),
                java.nio.charset.StandardCharsets.UTF_8), "stand-in." + sub + "." + email, null, language);
    }

    private void insert(UUID id, byte[] googleId, byte[] googleIdFingerprint, byte[] emailFingerprint, String passwordHash) {
        jdbc.sql("insert into account (id, tier, state, confirmed, google_id, google_id_fingerprint, email,"
                        + " email_fingerprint, username, username_fingerprint, password_hash, terms_version, terms_accepted_at,"
                        + " seal_version, seal) values (:id, 'ordinary', 'unconfirmed', false, :googleId, :googleIdFingerprint,"
                        + " :email, :emailFingerprint, :username, :usernameFingerprint, :passwordHash, 'v', now(), 1, :seal)")
                .param("id", id)
                .param("googleId", googleId, java.sql.Types.BINARY)
                .param("googleIdFingerprint", googleIdFingerprint, java.sql.Types.BINARY)
                .param("email", random())
                .param("emailFingerprint", emailFingerprint)
                .param("username", random())
                .param("usernameFingerprint", random())
                .param("passwordHash", passwordHash, java.sql.Types.VARCHAR)
                .param("seal", random())
                .update();
    }

    private static AccountRow row(byte[] googleId, byte[] googleIdFingerprint, byte[] emailFingerprint, String passwordHash) {
        return row(googleId, googleIdFingerprint, emailFingerprint, random(), passwordHash);
    }

    private static AccountRow row(byte[] googleId, byte[] googleIdFingerprint, byte[] emailFingerprint,
                                  byte[] usernameFingerprint, String passwordHash) {
        return new AccountRow(Ids.newId(), "ordinary", "unconfirmed", false, googleId, googleIdFingerprint, random(),
                emailFingerprint, random(), usernameFingerprint, passwordHash, "v", Instant.now(), 1, random());
    }

    private String token(String email) {
        Matcher link = LINK.matcher(outbox.latest(email).orElseThrow().text());
        assertThat(link.find()).isTrue();
        return link.group(1);
    }

    private static void assertCode(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, String code) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ApiException.class,
                failure -> assertThat(failure.problem().code()).isEqualTo(code));
    }

    private static byte[] random() {
        return HexFormat.of().parseHex(UUID.randomUUID().toString().replace("-", ""));
    }
}
