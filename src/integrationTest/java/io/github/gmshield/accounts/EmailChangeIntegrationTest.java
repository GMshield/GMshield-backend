package io.github.gmshield.accounts;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.gmshield.accounts.data.AccountRow;
import io.github.gmshield.accounts.data.AccountStore;
import io.github.gmshield.accounts.data.EmailChangeStore;
import io.github.gmshield.accounts.service.Account;
import io.github.gmshield.accounts.service.EmailChange;
import io.github.gmshield.accounts.service.MailStandIn;
import io.github.gmshield.accounts.service.PasswordSignIn;
import io.github.gmshield.accounts.service.Sessions;
import io.github.gmshield.accounts.service.SignIn;
import io.github.gmshield.accounts.service.SignUp;
import io.github.gmshield.library.service.Language;
import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.shared.service.Ids;
import io.github.gmshield.shared.service.OwnerContext;
import io.github.gmshield.vault.service.Vault;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Story 8.4 part B against a real PostgreSQL and Redis (test mode): the compare-and-set of the address at the expected
 * seal version and V60's partial unique index met by it, the link kept in Redis only as its keyed hash beside the
 * account's pointer to its newest link, and a whole change: request, check, confirmation, audit entry, the notice to the
 * old address, sign-in by the new address only and the sessions renewing.
 */
@SpringBootTest(properties = {"GMSHIELD_MODE=test", "gmshield.jobs.sweep.enabled=false",
    "gmshield.materials.upload-sweep.enabled=false",
    "gmshield.materials.version-removal-sweep.enabled=false",
    "gmshield.library.deletion-sweep.enabled=false", "gmshield.exports.sweep.enabled=false",
    "gmshield.materials.index-retry-sweep.enabled=false",
    "gmshield.materials.index-count.enabled=false",
    "gmshield.files.dir=${java.io.tmpdir}/gmshield-deletion-it"})
@ActiveProfiles("test-mode")
class EmailChangeIntegrationTest {

    /** A low-entropy phrase, so Gitleaks reads no secret. */
    private static final String PHRASE = "aaaa bbbb cccc";
    private static final Pattern CONFIRM_LINK = Pattern.compile("/confirm\\?token=([A-Za-z0-9_-]{43})");
    private static final Pattern EMAIL_LINK = Pattern.compile("/confirm-email\\?token=([A-Za-z0-9_-]{43})");

    @Autowired
    private SignUp signUp;

    @Autowired
    private PasswordSignIn passwordSignIn;

    @Autowired
    private EmailChange emailChange;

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
    private EmailChangeStore links;

    @Autowired
    private StringRedisTemplate redis;

    @Autowired
    private PlatformTransactionManager transactions;

    @Test
    void anAddressChangesOnlyAtTheExpectedSealVersionAndNeverToAnotherPasswordAccountsAddress() {
        AccountRow row = passwordRow();
        AccountRow other = passwordRow();
        assertThat(store.insert(row)).isEqualTo(AccountStore.Insert.INSERTED);
        assertThat(store.insert(other)).isEqualTo(AccountStore.Insert.INSERTED);
        byte[] fingerprint = random();

        assertThat(store.updateEmail(row.withEmail(random(), fingerprint, 3, random()), 2)).isFalse();
        assertThat(store.findById(row.id()).orElseThrow().emailFingerprint()).isEqualTo(row.emailFingerprint());
        // The partial unique index: another password account's fingerprint is refused, not thrown.
        assertThat(store.updateEmail(row.withEmail(random(), other.emailFingerprint(), 2, random()), 1)).isFalse();
        AccountRow kept = store.findById(row.id()).orElseThrow();
        assertThat(kept.email()).isEqualTo(row.email());
        assertThat(kept.emailFingerprint()).isEqualTo(row.emailFingerprint());
        assertThat(kept.sealVersion()).isEqualTo(1);

        assertThat(store.updateEmail(row.withEmail(random(), fingerprint, 2, random()), 1)).isTrue();
        AccountRow stored = store.findById(row.id()).orElseThrow();
        assertThat(stored.emailFingerprint()).isEqualTo(fingerprint);
        assertThat(stored.sealVersion()).isEqualTo(2);
        assertThat(stored.passwordHash()).isEqualTo(row.passwordHash());
    }

    @Test
    void aLinkIsKeptAsItsHashForADayAndANewerOneReplacesIt() {
        UUID account = Ids.newId();
        byte[] first = vault.tokenHash("email-change", "first-" + account);
        byte[] second = vault.tokenHash("email-change", "second-" + account);
        EmailChangeStore.EmailChange change = new EmailChangeStore.EmailChange(account, 1, new byte[] {1, 2, 3});
        String firstKey = "gmshield:email-change:" + HexFormat.of().formatHex(first);
        String pointer = "gmshield:email-change:account:" + account;

        links.save(first, change, Duration.ofHours(24));

        assertThat(redis.getExpire(firstKey, TimeUnit.SECONDS)).isBetween(86_000L, 86_400L);
        assertThat(redis.getExpire(pointer, TimeUnit.SECONDS)).isBetween(86_000L, 86_400L);
        assertThat(redis.opsForValue().get(pointer)).isEqualTo(HexFormat.of().formatHex(first));
        assertThat(links.find(first)).contains(change);

        EmailChangeStore.EmailChange newer = new EmailChangeStore.EmailChange(account, 1, new byte[] {4});
        links.save(second, newer, Duration.ofHours(24));

        assertThat(redis.hasKey(firstKey)).isFalse();
        assertThat(links.find(first)).isEmpty();
        assertThat(links.take(first)).isEmpty();
        assertThat(links.find(second)).contains(newer);
        // A link the account's pointer does not name is dead even when its key is there.
        redis.opsForValue().set(firstKey, "{\"accountId\":\"" + account + "\",\"sealVersion\":1,\"email\":\"AQID\"}",
                Duration.ofHours(1));
        assertThat(links.find(first)).isEmpty();
        assertThat(links.take(first)).isEmpty();
        assertThat(links.find(second)).contains(newer);
        assertThat(links.take(second)).contains(newer);
        assertThat(links.take(second)).isEmpty();
    }

    @Test
    void aConfirmedChangeMovesTheAccountAuditsItNoticesTheOldAddressAndTheSessionsRenew() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String email = "it-mail-" + suffix + "@example.test";
        String newEmail = "it-mail-novo-" + suffix + "@example.test";
        String username = "mail_" + suffix;
        Account answered = signUp.signUp(username, email, PHRASE, true, SignIn.TERMS_VERSION, Language.PT_BR, null);
        Sessions.Grant session = signUp.confirm(link(CONFIRM_LINK, email), PHRASE);

        emailChange.request(sessions.account(session.token()), newEmail, PHRASE, "en");

        String token = link(EMAIL_LINK, newEmail);
        String key = "gmshield:email-change:" + HexFormat.of().formatHex(vault.tokenHash("email-change", token));
        assertThat(redis.opsForValue().get(key)).contains(answered.id().toString()).doesNotContain(newEmail)
                .doesNotContain(token);
        emailChange.check(token);
        assertThat(jdbc.sql("select seal_version from account where id = ?").param(answered.id())
                .query(Integer.class).single()).isEqualTo(2);

        emailChange.confirm(token, "en");

        Map<String, Object> stored = jdbc.sql("select email_fingerprint, seal_version from account where id = ?")
                .param(answered.id()).query().singleRow();
        assertThat(stored.get("seal_version")).isEqualTo(3);
        assertThat((byte[]) stored.get("email_fingerprint"))
                .isEqualTo(vault.fingerprint("account", "email", newEmail.toLowerCase(Locale.ROOT)));
        assertThat(jdbc.sql("select details::text from audit_entry where action = 'account.email_changed'"
                        + " and account_id = ?").param(answered.id()).query(String.class).single())
                .isEqualTo("{\"sealVersion\": 3}");
        assertThat(redis.hasKey(key)).isFalse();
        assertThat(outbox.latest(email).orElseThrow().kind()).isEqualTo("email_changed");
        assertCode(() -> sessions.account(session.token()), "session.renewal_required");
        assertThat(passwordSignIn.signIn(newEmail, PHRASE, null).session()).isPresent();
        assertCode(() -> passwordSignIn.signIn(email, PHRASE, null), "request.credentials_wrong");
        assertCode(() -> emailChange.confirm(token, "en"), "request.email_change_invalid");
    }

    @Test
    void anAddressAnotherPasswordAccountTakesDuringTheConfirmationMeetsTheUniqueIndexAndChangesNothing()
            throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String email = "it-race-" + suffix + "@example.test";
        String newEmail = "it-race-novo-" + suffix + "@example.test";
        Account answered = signUp.signUp("race_" + suffix, email, PHRASE, true, SignIn.TERMS_VERSION, Language.PT_BR, null);
        Sessions.Grant session = signUp.confirm(link(CONFIRM_LINK, email), PHRASE);
        emailChange.request(sessions.account(session.token()), newEmail, PHRASE, "pt-BR");
        String token = link(EMAIL_LINK, newEmail);
        byte[] before = jdbc.sql("select email_fingerprint from account where id = ?").param(answered.id())
                .query(byte[].class).single();
        byte[] taken = vault.fingerprint("account", "email", newEmail.toLowerCase(Locale.ROOT));
        // Another password account takes the address in a transaction still open when the confirmation reads the
        // address (it sees nothing) and writes it (it waits on the unique index); it commits while the write waits.
        CountDownLatch inserted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AccountRow other = passwordRow().withEmail(random(), taken, 1, random());
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try {
            Future<?> taker = threads.submit(() -> OwnerContext.runAs(other.id(), () -> new TransactionTemplate(transactions)
                    .executeWithoutResult(status -> {
                assertThat(store.insert(other)).isEqualTo(AccountStore.Insert.INSERTED);
                inserted.countDown();
                try {
                    assertThat(release.await(30, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                }
            })));
            assertThat(inserted.await(30, TimeUnit.SECONDS)).isTrue();
            Future<?> confirm = threads.submit(() -> assertCode(() -> emailChange.confirm(token, "pt-BR"),
                    "request.email_change_invalid"));
            Thread.sleep(1500);
            release.countDown();
            taker.get(30, TimeUnit.SECONDS);
            confirm.get(30, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            threads.shutdownNow();
        }

        Map<String, Object> stored = jdbc.sql("select email_fingerprint, seal_version from account where id = ?")
                .param(answered.id()).query().singleRow();
        assertThat((byte[]) stored.get("email_fingerprint")).isEqualTo(before);
        assertThat(stored.get("seal_version")).isEqualTo(2);
        assertThat(jdbc.sql("select count(*) from audit_entry where action = 'account.email_changed' and account_id = ?")
                .param(answered.id()).query(Integer.class).single()).isZero();
        assertThat(jdbc.sql("select count(*) from account where email_fingerprint = ?").param(taken)
                .query(Integer.class).single()).isEqualTo(1);
    }

    private static AccountRow passwordRow() {
        return new AccountRow(Ids.newId(), "ordinary", "active", true, null, null, random(), random(), random(), random(),
                "$argon2id$a", "v", Instant.now(), 1, random());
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
