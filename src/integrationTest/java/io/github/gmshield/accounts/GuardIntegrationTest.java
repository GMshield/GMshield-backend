package io.github.gmshield.accounts;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.gmshield.accounts.data.GuardStore;
import io.github.gmshield.accounts.service.ClientAddress;
import io.github.gmshield.accounts.service.MailStandIn;
import io.github.gmshield.accounts.service.OutgoingMail;
import io.github.gmshield.accounts.service.PasswordRecovery;
import io.github.gmshield.accounts.service.PasswordSignIn;
import io.github.gmshield.accounts.service.SignIn;
import io.github.gmshield.accounts.service.SignUp;
import io.github.gmshield.library.service.Language;
import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.vault.service.Vault;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.ActiveProfiles;

/**
 * Story 8.5 against a real Redis (test mode): the guard's failure counters (one script, with their time to live), the
 * mail counters whose window starts at the first mail, the day window as a sorted set, and a locked sign-in through the
 * service, with every key under {@code gmshield:guard:} holding no address, login or IP.
 */
@SpringBootTest(properties = {"GMSHIELD_MODE=test", "gmshield.jobs.sweep.enabled=false",
    "gmshield.materials.upload-sweep.enabled=false",
    "gmshield.materials.version-removal-sweep.enabled=false",
    "gmshield.library.deletion-sweep.enabled=false", "gmshield.exports.sweep.enabled=false",
    "gmshield.materials.index-retry-sweep.enabled=false",
    "gmshield.materials.index-count.enabled=false",
    "gmshield.files.dir=${java.io.tmpdir}/gmshield-deletion-it"})
@ActiveProfiles("test-mode")
class GuardIntegrationTest {

    /** Low-entropy phrases, so Gitleaks reads no secret. */
    private static final String PHRASE = "aaaa bbbb cccc";
    private static final String WRONG = "aaaa bbbb dddd";
    private static final String DAY_KEY = "gmshield:guard:mail-day";
    private static final Pattern RECOVERY_LINK = Pattern.compile("/reset-password\\?token=([A-Za-z0-9_-]{43})");

    @Autowired
    private Vault vault;

    @Autowired
    private GuardStore store;

    @Autowired
    private StringRedisTemplate redis;

    @Autowired
    private SignUp signUp;

    @Autowired
    private PasswordSignIn passwordSignIn;

    @Autowired
    private PasswordRecovery recovery;

    @Autowired
    private MailStandIn outbox;

    @Test
    void anAttemptIsCheckedAndCountedOnEveryKeyInOneStepAndGivenBackOrForgotten() {
        String login = "it:login:" + UUID.randomUUID();
        String address = "it:address:" + UUID.randomUUID();
        Instant first = Instant.parse("2026-12-01T12:00:00Z");
        GuardStore.Limits limits = new GuardStore.Limits(2, Duration.ofMinutes(1), Duration.ofHours(24));
        assertThat(store.failures(login)).isEmpty();

        assertThat(store.attempt(List.of(login, address), first, limits)).isEmpty();
        assertThat(store.attempt(List.of(login, address), first.plusSeconds(5), limits)).isEmpty();
        assertThat(store.failures(login)).contains(new GuardStore.Failures(2, first.plusSeconds(5)));
        assertThat(store.failures(address)).contains(new GuardStore.Failures(2, first.plusSeconds(5)));
        assertThat(redis.getExpire("gmshield:guard:" + login, TimeUnit.SECONDS)).isBetween(86_000L, 86_400L);

        // Waiting: refused with what is left, and nothing counted on either key.
        assertThat(store.attempt(List.of(address), first.plusSeconds(25), limits)).contains(Duration.ofSeconds(40));
        assertThat(store.attempt(List.of("it:other:" + UUID.randomUUID(), login), first.plusSeconds(35), limits))
                .contains(Duration.ofSeconds(30));
        assertThat(store.failures(login).orElseThrow().count()).isEqualTo(2);

        // A unit given back for an older attempt keeps the last time; the last one gone forgets the key.
        store.release(address, first);
        assertThat(store.failures(address)).contains(new GuardStore.Failures(1, first.plusSeconds(5)));
        store.release(address, first);
        assertThat(redis.hasKey("gmshield:guard:" + address)).isFalse();
        store.release(address, first);
        assertThat(redis.hasKey("gmshield:guard:" + address)).isFalse();

        // Lock, wait it out, count a success and give it back: no new wait starts, so the next attempt is counted.
        Instant after = first.plusSeconds(65);
        assertThat(store.attempt(List.of(login), after, limits)).isEmpty();
        store.release(login, after);
        assertThat(store.failures(login)).contains(new GuardStore.Failures(2, Instant.EPOCH));
        assertThat(store.attempt(List.of(login), after.plusSeconds(1), limits)).isEmpty();

        store.clear(login);
        assertThat(store.failures(login)).isEmpty();
        assertThat(redis.hasKey("gmshield:guard:" + login)).isFalse();
    }

    @Test
    void twentyAttemptsAtOnceCountAtMostTheThreshold() throws Exception {
        String login = "it:burst:" + UUID.randomUUID();
        GuardStore.Limits limits = new GuardStore.Limits(5, Duration.ofMinutes(1), Duration.ofHours(24));
        Instant now = Instant.now();
        List<CompletableFuture<Boolean>> attempts = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            attempts.add(CompletableFuture.supplyAsync(() -> store.attempt(List.of(login), now, limits).isEmpty()));
        }
        long counted = 0;
        for (CompletableFuture<Boolean> attempt : attempts) {
            counted += attempt.get(30, TimeUnit.SECONDS) ? 1 : 0;
        }
        assertThat(counted).isEqualTo(5);
        assertThat(store.failures(login).orElseThrow().count()).isEqualTo(5);
        store.clear(login);
    }

    @Test
    void aMailIsReservedOnlyBelowItsHourAndTheDayAndANoticeOnlyCountsTowardTheDay() {
        String subject = "it:mail:" + UUID.randomUUID();
        Instant now = Instant.now();
        long before = store.mailsSince(now.minus(Duration.ofHours(24))).count();
        assertThat(store.reserveMail(subject, now, 2, 2000)).isEqualTo(GuardStore.MailVerdict.RESERVED);
        Long ttl = redis.getExpire("gmshield:guard:" + subject, TimeUnit.MILLISECONDS);
        assertThat(ttl).isBetween(3_500_000L, 3_600_000L);
        assertThat(store.reserveMail(subject, now, 2, 2000)).isEqualTo(GuardStore.MailVerdict.RESERVED);
        assertThat(store.reserveMail(subject, now, 2, 2000)).isEqualTo(GuardStore.MailVerdict.ADDRESS_FULL);
        assertThat(redis.getExpire("gmshield:guard:" + subject, TimeUnit.MILLISECONDS)).isLessThanOrEqualTo(ttl);
        assertThat(store.reserveMail(null, now, 2, 2000)).isEqualTo(GuardStore.MailVerdict.RESERVED);

        GuardStore.MailWindow after = store.mailsSince(now.minus(Duration.ofHours(24)));
        assertThat(after.count()).as("two mails and the notice; the held one is not added").isEqualTo(before + 3);
        assertThat(after.oldest()).isNotNull().isBeforeOrEqualTo(now).isAfter(now.minus(Duration.ofHours(24)));
        // At the day total, a mail is held and not added; a notice still is.
        long total = after.count();
        assertThat(store.reserveMail("it:mail:" + UUID.randomUUID(), now, 3, (int) total))
                .isEqualTo(GuardStore.MailVerdict.DAY_FULL);
        assertThat(store.mailsSince(now.minus(Duration.ofHours(24))).count()).isEqualTo(total);
        assertThat(redis.getExpire(DAY_KEY, TimeUnit.SECONDS)).isBetween(86_000L, 86_400L);
        // Members are a send time and a random id only.
        assertThat(redis.opsForZSet().range(DAY_KEY, 0, -1)).allSatisfy(member ->
                assertThat(member).matches("\\d+:[0-9a-f-]{36}"));
        redis.delete("gmshield:guard:" + subject);
    }

    @Test
    void fiveWrongPasswordsLockTheAccountAndTheAddressWithoutAnythingIdentifyingInAKey() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String username = "guard_" + suffix;
        String email = "it-guard-" + suffix + "@example.test";
        signUp.signUp(username, email, PHRASE, true, SignIn.TERMS_VERSION, Language.PT_BR, null);
        ClientAddress client = ClientAddress.of("192.0.2.77");
        for (int i = 0; i < 5; i++) {
            assertCode(() -> passwordSignIn.signIn(username, WRONG, client), "request.credentials_wrong");
        }
        assertThatThrownBy(() -> passwordSignIn.signIn(email, PHRASE, client)).isInstanceOfSatisfying(ApiException.class,
                refused -> {
                    assertThat(refused.problem().status()).isEqualTo(429);
                    assertThat(refused.problem().code()).isEqualTo("request.too_many_attempts");
                    assertThat((Long) refused.problem().params().get("retryAfterSeconds")).isBetween(1L, 60L);
                });
        assertCode(() -> passwordSignIn.signIn("someone_" + suffix, PHRASE, client), "request.too_many_attempts");
        // Recovery counts on its own key. The confirmation's count is forgotten, as an hour later: then exactly three
        // recovery mails go out, and the fourth request neither mails nor replaces the third link.
        redis.delete("gmshield:guard:mail:" + HexFormat.of().formatHex(vault.tokenHash("guard-mail", email)));
        List<String> links = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            recovery.request(email, Language.PT_BR, client);
            OutgoingMail latest = outbox.latest(email).orElseThrow();
            assertThat(latest.kind()).isEqualTo(OutgoingMail.RECOVERY);
            Matcher link = RECOVERY_LINK.matcher(latest.text());
            assertThat(link.find()).isTrue();
            links.add(link.group(1));
        }
        assertThat(links.subList(0, 3)).doesNotHaveDuplicates();
        assertThat(links.get(3)).isEqualTo(links.get(2));

        Set<String> keys = redis.keys("gmshield:guard:*");
        assertThat(keys).isNotEmpty().allSatisfy(key -> assertThat(key)
                .doesNotContain(suffix).doesNotContain("192.0.2.77").doesNotContain("c000024d"));
        assertThat(keys).anySatisfy(key -> assertThat(key).startsWith("gmshield:guard:sign-in:login:"))
                .anySatisfy(key -> assertThat(key).startsWith("gmshield:guard:sign-in:address:"))
                .anySatisfy(key -> assertThat(key).startsWith("gmshield:guard:recovery:address:"))
                .anySatisfy(key -> assertThat(key).startsWith("gmshield:guard:mail:"));
        // Other integration tests sign in from no address: leave none of this address's counters behind.
        redis.delete(keys.stream().filter(key -> key.contains(":address:")).toList());
    }

    private static void assertCode(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, String code) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ApiException.class,
                failure -> assertThat(failure.problem().code()).isEqualTo(code));
    }
}
