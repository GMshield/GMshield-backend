package io.github.gmshield.accounts.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.github.gmshield.accounts.data.AccountRow;
import io.github.gmshield.accounts.data.GuardStore;
import io.github.gmshield.accounts.data.InMemoryAccountStore;
import io.github.gmshield.accounts.data.InMemoryGuardStore;
import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.vault.service.TestVaults;
import io.github.gmshield.vault.service.Vault;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

/**
 * The guard of Story 8.5 on its own: the waits and their doubling, a refused attempt that costs no Argon2 verify and
 * does not count, the account and address keys, the limits on mails, the client address and the settings.
 */
class GuardTest {

    /** Low-entropy phrases, so Gitleaks reads no secret. */
    private static final String PHRASE = "aaaa bbbb cccc";
    private static final String WRONG = "aaaa bbbb dddd";

    private final Moving clock = new Moving(Instant.parse("2026-12-01T12:00:00Z"));
    private final AtomicInteger verifies = new AtomicInteger();
    private final Vault vault = TestVaults.countingPasswordVerifies(verifies);
    private final InMemoryAccountStore accounts = new InMemoryAccountStore();
    private final Accounts accountService = new Accounts(accounts, vault);
    private final InMemoryGuardStore store = new InMemoryGuardStore(clock);
    private final GuardSettings settings = new GuardSettings(5, Duration.ofMinutes(1), Duration.ofHours(24), 3, 400, 300);
    private final Guard guard = guard(settings);
    private final PasswordSignIn signIn = signIn();

    @Test
    void fiveFailuresStartAOneMinuteWaitInWhichEvenTheRightPasswordIsNotChecked() {
        account("mestre_ana", "ana@example.test");
        for (int i = 0; i < 5; i++) {
            assertCode(() -> signIn.signIn("mestre_ana", WRONG, null), "request.credentials_wrong");
        }

        verifies.set(0);
        long wait = retryAfter(() -> signIn.signIn("mestre_ana", PHRASE, null));
        assertThat(wait).isBetween(1L, 60L);
        assertThat(verifies).hasValue(0);
        // The same login whatever its case and spaces; a refused attempt does not count.
        assertThat(retryAfter(() -> signIn.signIn(" MESTRE_ANA ", PHRASE, null))).isEqualTo(wait);
        assertThat(store.failures.values()).singleElement().satisfies(failures -> assertThat(failures.count()).isEqualTo(5));

        clock.advance(Duration.ofSeconds(60));
        assertThat(signIn.signIn("mestre_ana", PHRASE, null).pending()).isPresent();
        assertThat(store.failures).isEmpty();
    }

    @Test
    void anotherLoginOfTheSameAccountIsItsOwnCounterSoALockLinksNoAddressToAnAccount() {
        account("mestre_alma", "alma@example.test");
        for (int i = 0; i < 5; i++) {
            assertCode(() -> signIn.signIn("mestre_alma", WRONG, null), "request.credentials_wrong");
        }
        assertCode(() -> signIn.signIn("mestre_alma", PHRASE, null), "request.too_many_attempts");
        assertCode(() -> signIn.signIn("alma@example.test", WRONG, null), "request.credentials_wrong");
        assertThat(signIn.signIn("alma@example.test", PHRASE, null).pending()).isPresent();
    }

    @Test
    void twentyAttemptsAtOnceOnOneLoginCheckAtMostFivePasswords() throws Exception {
        account("mestre_rui", "rui@example.test");
        verifies.set(0);
        ExecutorService pool = Executors.newFixedThreadPool(20);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<String>> answers = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            answers.add(pool.submit(() -> {
                go.await();
                try {
                    signIn.signIn("mestre_rui", WRONG, ClientAddress.of("203.0.113.30"));
                    return "signed in";
                } catch (ApiException refused) {
                    return refused.problem().code();
                }
            }));
        }
        go.countDown();
        List<String> codes = new ArrayList<>();
        for (Future<String> answer : answers) {
            codes.add(answer.get(30, TimeUnit.SECONDS));
        }
        pool.shutdown();
        assertThat(codes).filteredOn("request.credentials_wrong"::equals).hasSize(5);
        assertThat(codes).filteredOn("request.too_many_attempts"::equals).hasSize(15);
        assertThat(verifies).hasValue(5);
    }

    @Test
    void eachFailurePastTheThresholdDoublesTheWaitUpToTheForgetAfterTime() {
        account("mestre_bia", "bia@example.test");
        for (int i = 0; i < 5; i++) {
            assertCode(() -> signIn.signIn("mestre_bia", WRONG, null), "request.credentials_wrong");
        }
        clock.advance(Duration.ofMinutes(1));
        assertCode(() -> signIn.signIn("mestre_bia", WRONG, null), "request.credentials_wrong");
        assertThat(retryAfter(() -> signIn.signIn("mestre_bia", PHRASE, null))).isEqualTo(120);
        clock.advance(Duration.ofMinutes(2));
        assertCode(() -> signIn.signIn("mestre_bia", WRONG, null), "request.credentials_wrong");
        assertThat(retryAfter(() -> signIn.signIn("mestre_bia", PHRASE, null))).isEqualTo(240);

        assertThat(guard.waitAfter(5)).isEqualTo(Duration.ofMinutes(1));
        assertThat(guard.waitAfter(8)).isEqualTo(Duration.ofMinutes(8));
        assertThat(guard.waitAfter(20)).isEqualTo(Duration.ofHours(24));
        assertThat(guard.waitAfter(10_000)).isEqualTo(Duration.ofHours(24));
    }

    @Test
    void aCounterIsForgottenADayAfterItsLastFailure() {
        for (int i = 0; i < 5; i++) {
            assertCode(() -> signIn.signIn("ninguem", WRONG, null), "request.credentials_wrong");
        }
        assertCode(() -> signIn.signIn("ninguem", WRONG, null), "request.too_many_attempts");
        clock.advance(Duration.ofHours(24));
        assertCode(() -> signIn.signIn("ninguem", WRONG, null), "request.credentials_wrong");
        assertThat(store.failures.values()).singleElement().satisfies(failures -> assertThat(failures.count()).isEqualTo(1));
    }

    @Test
    void aLoginThatNamesNoAccountGetsTheSameAnswersAndWaitsWithoutItsTextInAKey() {
        for (int i = 0; i < 5; i++) {
            assertCode(() -> signIn.signIn("Ninguem_Aqui", WRONG, null), "request.credentials_wrong");
        }
        verifies.set(0);
        assertThat(retryAfter(() -> signIn.signIn(" ninguem_aqui ", PHRASE, null))).isBetween(1L, 60L);
        assertThat(verifies).hasValue(0);
        assertThat(store.keys()).singleElement().asString().startsWith("gmshield:guard:sign-in:login:")
                .doesNotContainIgnoringCase("ninguem");
    }

    @Test
    void failuresFromOneAddressAcrossLoginsLockThatAddressForEveryLoginAndASuccessGivesBackOnlyItsOwnUnit() {
        account("mestre_caio", "caio@example.test");
        ClientAddress client = ClientAddress.of("203.0.113.7");
        for (int i = 0; i < 4; i++) {
            String login = "ninguem_" + i;
            assertCode(() -> signIn.signIn(login, WRONG, client), "request.credentials_wrong");
        }
        // The right password of an owned account gives back its own unit only: the address stays at 4.
        assertThat(signIn.signIn("mestre_caio", PHRASE, client).pending()).isPresent();
        assertCode(() -> signIn.signIn("mestre_caio", WRONG, client), "request.credentials_wrong");

        verifies.set(0);
        assertCode(() -> signIn.signIn("mestre_caio", PHRASE, client), "request.too_many_attempts");
        assertCode(() -> signIn.signIn("outro", PHRASE, client), "request.too_many_attempts");
        assertThat(verifies).hasValue(0);
        // Another address, or none, is not held back.
        assertThat(signIn.signIn("mestre_caio", PHRASE, ClientAddress.of("203.0.113.8")).pending()).isPresent();
        assertThat(signIn.signIn("mestre_caio", PHRASE, null).pending()).isPresent();
        assertThat(String.join(" ", store.keys())).doesNotContain("203.0.113").doesNotContain("cb007107")
                .doesNotContain("caio").doesNotContain("ninguem");
    }

    @Test
    void anOverLongPasswordCountsOnTheLoginAndTheAddress() {
        ClientAddress client = ClientAddress.of("203.0.113.9");
        verifies.set(0);
        assertCode(() -> signIn.signIn("mestre_longo", "a".repeat(513), client), "request.credentials_wrong");
        assertThat(verifies).hasValue(0);
        assertThat(store.failures).hasSize(2).allSatisfy((key, failures) -> assertThat(failures.count()).isEqualTo(1));
        assertThat(store.failures.keySet()).anySatisfy(key -> assertThat(key).startsWith("gmshield:guard:sign-in:login:"))
                .anySatisfy(key -> assertThat(key).startsWith("gmshield:guard:sign-in:address:"));
    }

    @Test
    void aDeletingAccountsRightPasswordIsAnsweredAsWrongAndKeepsCountingToTheLock() {
        Account account = account("mestre_ida", "ida@example.test");
        AccountRow row = accounts.findById(account.id()).orElseThrow();
        HexFormat hex = HexFormat.of();
        accounts.put(row.withState(Account.STATE_DELETING, row.confirmed(), row.sealVersion() + 1, vault.seal("account",
                row.id(), row.tier(), Account.STATE_DELETING, "", hex.formatHex(row.usernameFingerprint()),
                hex.formatHex(row.emailFingerprint()), Boolean.toString(row.confirmed()),
                Integer.toString(row.sealVersion() + 1), row.passwordHash())));
        for (int i = 0; i < 5; i++) {
            assertCode(() -> signIn.signIn("mestre_ida", PHRASE, null), "request.credentials_wrong");
        }
        assertCode(() -> signIn.signIn("mestre_ida", PHRASE, null), "request.too_many_attempts");
    }

    @Test
    void aSuccessAfterThreeFailuresClearsTheLoginCounter() {
        account("mestre_davi", "davi@example.test");
        for (int i = 0; i < 3; i++) {
            assertCode(() -> signIn.signIn("mestre_davi", WRONG, null), "request.credentials_wrong");
        }
        assertThat(signIn.signIn("mestre_davi", PHRASE, null).pending()).isPresent();
        assertThat(store.failures).isEmpty();
    }

    @Test
    void theCurrentPasswordCountsOnTheAccountsOwnKeyAndAResetClearsItAndBothLogins() {
        Account account = account("mestre_eva", "eva@example.test");
        for (int i = 0; i < 5; i++) {
            guard.checkCurrentPassword(account.id());
            guard.currentPasswordFailed(account.id());
        }
        assertCode(() -> guard.checkCurrentPassword(account.id()), "request.too_many_attempts");
        // Sign-in reads the login keys only.
        assertThat(signIn.signIn("mestre_eva", PHRASE, null).pending()).isPresent();
        clock.advance(Duration.ofMinutes(1));
        guard.checkCurrentPassword(account.id());
        guard.currentPasswordMatched(account.id());
        assertThat(store.failures).isEmpty();

        for (int i = 0; i < 5; i++) {
            guard.checkCurrentPassword(account.id());
            assertCode(() -> signIn.signIn("mestre_eva", WRONG, null), "request.credentials_wrong");
            assertCode(() -> signIn.signIn("EVA@example.test", WRONG, null), "request.credentials_wrong");
        }
        assertThat(store.failures).hasSize(3);
        guard.accountReset(account);
        assertThat(store.failures).isEmpty();
    }

    @Test
    void requestsCountPerAddressAndKindNotWithoutAnAddressAndARefusedOneGivesItsUnitBack() {
        ClientAddress client = ClientAddress.of("2001:db8:1:2:aaaa::1");
        for (int i = 0; i < 5; i++) {
            guard.checkRequest(Guard.SIGN_UP, client);
        }
        // The same /64 is the same address; recovery has its own counter; no address counts nothing.
        long wait = retryAfter(() -> guard.checkRequest(Guard.SIGN_UP, ClientAddress.of("2001:db8:1:2:bbbb::9")));
        assertThat(wait).isEqualTo(60);
        ClientAddress other = ClientAddress.of("2001:db8:1:3::1");
        guard.requestRefused(Guard.SIGN_UP, other, guard.checkRequest(Guard.SIGN_UP, other));
        guard.requestRefused(Guard.RECOVERY, client, guard.checkRequest(Guard.RECOVERY, client));
        assertThat(guard.checkRequest(Guard.SIGN_UP, null)).isNull();
        guard.requestRefused(Guard.SIGN_UP, null, null);
        assertThat(store.failures).hasSize(1);
        clock.advance(Duration.ofMinutes(1));
        // Given back after the wait, the count is 5 again but no new wait starts: the next request is counted.
        guard.requestRefused(Guard.SIGN_UP, client, guard.checkRequest(Guard.SIGN_UP, client));
        assertThat(store.failures.values()).singleElement().satisfies(counted -> assertThat(counted.count()).isEqualTo(5));
        guard.checkRequest(Guard.SIGN_UP, client);
        assertThat(retryAfter(() -> guard.checkRequest(Guard.SIGN_UP, client))).isEqualTo(120);
    }

    @Test
    void aSuccessAfterAWaitedOutLockGivesBackItsUnitWithoutStartingANewWait() {
        account("mestre_luz", "luz@example.test");
        ClientAddress client = ClientAddress.of("203.0.113.40");
        for (int i = 0; i < 5; i++) {
            String login = "ninguem_luz_" + i;
            assertCode(() -> signIn.signIn(login, WRONG, client), "request.credentials_wrong");
        }
        assertCode(() -> signIn.signIn("mestre_luz", PHRASE, client), "request.too_many_attempts");
        clock.advance(Duration.ofMinutes(1));
        assertThat(signIn.signIn("mestre_luz", PHRASE, client).pending()).isPresent();
        // The address is back at 5, but the success started no wait: the next attempt is checked (and counted).
        assertCode(() -> signIn.signIn("outro_luz", WRONG, client), "request.credentials_wrong");
        assertThat(retryAfter(() -> signIn.signIn("outro_luz", PHRASE, client))).isEqualTo(120);
    }

    @Test
    void anAddressGetsThreeMailsAnHourAndNoticesAreExempt() {
        assertThat(mail(OutgoingMail.RECOVERY, "Fia@example.test")).isTrue();
        assertThat(mail(OutgoingMail.CONFIRMATION, "fia@example.test")).isTrue();
        assertThat(mail(OutgoingMail.ACCOUNT_EXISTS, " fia@EXAMPLE.test")).isTrue();
        assertThat(mail(OutgoingMail.RECOVERY, "fia@example.test")).isFalse();
        assertThat(mail(OutgoingMail.PASSWORD_CHANGED, "fia@example.test")).isTrue();
        assertThat(mail(OutgoingMail.EMAIL_CHANGED, "fia@example.test")).isTrue();
        assertThat(mail(OutgoingMail.GOOGLE_LINKED, "fia@example.test")).isTrue();
        assertThat(mail(OutgoingMail.RECOVERY, "gil@example.test")).isTrue();
        // Seven sent, counted toward the day; the one held back is not.
        assertThat(store.day).hasSize(7);
        assertThat(String.join(" ", store.keys())).doesNotContainIgnoringCase("fia").doesNotContain("example");

        clock.advance(Duration.ofHours(1));
        assertThat(mail(OutgoingMail.RECOVERY, "fia@example.test")).isTrue();
    }

    @Test
    void atTheDayTotalRequestsWaitForTheOldestMailToLeaveAndOnlyNoticesGoOut() {
        Guard small = guard(new GuardSettings(5, Duration.ofMinutes(1), Duration.ofHours(24), 3, 4, 4));
        Instant first = clock.instant();
        assertThat(small.mayMail("a@example.test", OutgoingMail.RECOVERY)).isTrue();
        clock.advance(Duration.ofHours(3));
        for (String to : new String[] {"b@example.test", "c@example.test", "d@example.test"}) {
            assertThat(small.mayMail(to, OutgoingMail.RECOVERY)).isTrue();
        }

        assertThatThrownBy(small::checkMailDay).isInstanceOfSatisfying(ApiException.class, refused -> {
            assertThat(refused.problem().status()).isEqualTo(429);
            assertThat(refused.problem().code()).isEqualTo("request.mail_limit");
            assertThat(refused.problem().params()).containsEntry("retryAfterSeconds", 21L * 3600);
        });
        assertThat(small.mayMail("e@example.test", OutgoingMail.CONFIRMATION)).isFalse();
        assertThat(small.mayMail("e@example.test", OutgoingMail.PASSWORD_CHANGED)).isTrue();

        clock.set(first.plus(Duration.ofHours(24)));
        // The first mail left the window, but the notice took its place.
        assertThatThrownBy(small::checkMailDay).isInstanceOf(ApiException.class);
        clock.set(first.plus(Duration.ofHours(27)));
        small.checkMailDay();
    }

    @Test
    void theGuardedMailerSendsOnlyWhatTheGuardLetsThroughCountsAReservedMailOnceAndNeverThrows() {
        AtomicInteger sent = new AtomicInteger();
        Mailer mailer = new GuardedMailer(mail -> sent.incrementAndGet(), guard);
        for (int i = 0; i < 4; i++) {
            mailer.send(new OutgoingMail(OutgoingMail.RECOVERY, "hal@example.test", "s", "t", "h"));
        }
        assertThat(sent).hasValue(3);
        // A mail reserved by its flow goes straight through, counted once.
        assertThat(guard.mayMail("hugo@example.test", OutgoingMail.RECOVERY)).isTrue();
        mailer.send(new OutgoingMail(OutgoingMail.RECOVERY, "hugo@example.test", "s", "t", "h").asReserved());
        assertThat(sent).hasValue(4);
        assertThat(store.mails.values()).contains(1L);
        assertThat(store.day).hasSize(4);

        Guard failing = mock(Guard.class);
        when(failing.mayMail(any(), any())).thenThrow(new IllegalStateException("redis down"));
        new GuardedMailer(mail -> sent.incrementAndGet(), failing)
                .send(new OutgoingMail(OutgoingMail.RECOVERY, "ivo@example.test", "s", "t", "h"));
        assertThat(sent).hasValue(4);
    }

    @Test
    void aClientAddressIsALiteralIpAndAnIpv6AddressCountsByItsSlash64() {
        assertThat(ClientAddress.of("203.0.113.7")).isEqualTo(ClientAddress.of(" 203.0.113.7 "))
                .isEqualTo(ClientAddress.of("::ffff:203.0.113.7")).isNotEqualTo(ClientAddress.of("203.0.113.8"));
        assertThat(ClientAddress.of("2001:db8::1")).isEqualTo(ClientAddress.of("2001:0DB8:0:0:ffff::2"))
                .isNotEqualTo(ClientAddress.of("2001:db8:0:1::1"));
        for (String value : new String[] {null, "", "localhost", "example.test", "fe80::1%eth0", "203.0.113.7, 10.0.0.1",
                "203.0.113", "999.1.1.1", "1.2.3.4.5", "::g", "abc"}) {
            assertThat(ClientAddress.of(value)).as(value).isNull();
        }
        assertThat(ClientAddress.of("203.0.113.7")).hasToString("ClientAddress[hidden]");
    }

    @Test
    void incidentMailsUseTheirShareOfTheDayTotalAndLeaveTheRestToTheMailsOfAccounts() {
        Guard small = guard(new GuardSettings(5, Duration.ofMinutes(1), Duration.ofHours(24), 3, 6, 3));
        Instant first = clock.instant();
        assertThat(small.mayMail("a@example.test", OutgoingMail.RECOVERY)).isTrue();
        clock.advance(Duration.ofHours(2));
        Instant second = clock.instant();
        // No limit per address: the same share whoever the mail goes to.
        assertThat(small.mayMailIncident().isReserved()).isTrue();
        clock.advance(Duration.ofHours(1));
        assertThat(small.mayMailIncident().isReserved()).isTrue();

        // Three mails in the window: the share is used, until the oldest leaves.
        assertThat(small.mayMailIncident().room()).isEqualTo(first.plus(Duration.ofHours(24)));
        assertThat(store.day).hasSize(3);
        // The mails of accounts still have the rest of the day.
        assertThat(small.mayMail("b@example.test", OutgoingMail.RECOVERY)).isTrue();
        assertThat(small.mayMailIncident().room()).isEqualTo(second.plus(Duration.ofHours(24)));

        clock.set(second.plus(Duration.ofHours(24)));
        assertThat(small.mayMailIncident().isReserved()).isTrue();
    }

    @Test
    void anIncidentMailWhoseDeliveryFailedGivesItsPlaceBack() {
        Guard small = guard(new GuardSettings(5, Duration.ofMinutes(1), Duration.ofHours(24), 3, 6, 2));
        GuardStore.Reservation kept = small.mayMailIncident();
        GuardStore.Reservation failed = small.mayMailIncident();
        assertThat(small.mayMailIncident().isReserved()).isFalse();

        small.releaseIncidentMail(failed.member());
        assertThat(store.day).hasSize(1);
        // Given back twice, or one never reserved, it changes nothing.
        small.releaseIncidentMail(failed.member());
        small.releaseIncidentMail("0:unknown");
        assertThat(store.day).hasSize(1);
        assertThat(small.mayMailIncident().isReserved()).isTrue();
        assertThat(kept.member()).isNotEqualTo(failed.member());
    }

    @Test
    void settingsOutOfRangeAreRefusedByNameOnly() {
        for (Runnable bad : new Runnable[] {
            () -> new GuardSettings(0, Duration.ofMinutes(1), Duration.ofHours(24), 3, 400, 300),
            () -> new GuardSettings(5, Duration.ZERO, Duration.ofHours(24), 3, 400, 300),
            () -> new GuardSettings(5, Duration.ofHours(2), Duration.ofHours(1), 3, 400, 300),
            () -> new GuardSettings(5, Duration.ofMinutes(1), Duration.ofHours(24), 0, 400, 300),
            () -> new GuardSettings(5, Duration.ofMinutes(1), Duration.ofHours(24), 3, 2, 2),
            () -> new GuardSettings(5, Duration.ofMinutes(1), Duration.ofHours(24), 3, 5000, 300),
            () -> new GuardSettings(5, Duration.ofNanos(999_999), Duration.ofHours(24), 3, 400, 300),
            () -> new GuardSettings(5, Duration.ofNanos(1), Duration.ofNanos(999_999), 3, 400, 300),
            () -> new GuardSettings(5, Duration.ofMinutes(1), Duration.ofDays(30).plusMillis(1), 3, 400, 300),
            () -> new GuardSettings(5, Duration.ofMinutes(1), Duration.ofHours(24), 3, 400, 0),
            () -> new GuardSettings(5, Duration.ofMinutes(1), Duration.ofHours(24), 3, 400, 401)}) {
            assertThatThrownBy(bad::run).isInstanceOf(IllegalStateException.class)
                    .hasMessageStartingWith("setting.invalid: GMSHIELD_GUARD_");
        }
        assertThat(new GuardSettings(5, Duration.ofMillis(1), Duration.ofDays(30), 3, 400, 300).forgetAfter())
                .isEqualTo(Duration.ofDays(30));
        assertThat(Guard.seconds(Duration.ofMillis(1))).isEqualTo(1);
        assertThat(Guard.seconds(Duration.ofMillis(60_001))).isEqualTo(61);
    }

    // --- helpers ---

    private boolean mail(String kind, String to) {
        return guard.mayMail(to, kind);
    }

    private Guard guard(GuardSettings guardSettings) {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("clock", clock);
        return new Guard(store, guardSettings, vault, beans.getBeanProvider(Clock.class));
    }

    private PasswordSignIn signIn() {
        SignUp signUp = mock(SignUp.class);
        when(signUp.open()).thenReturn(true);
        when(signUp.pending(any())).thenReturn("pending");
        return new PasswordSignIn(signUp, accountService, null, guard, TestAccounts.noAutomaticBlocks());
    }

    /** An unconfirmed password account: the right password answers a pending token. */
    private Account account(String username, String email) {
        return accountService.createPassword(UUID.randomUUID(), email, username, vault.hashPassword(PHRASE),
                SignIn.TERMS_VERSION, clock.instant()).orElseThrow();
    }

    private static long retryAfter(Runnable attempt) {
        try {
            attempt.run();
        } catch (ApiException refused) {
            assertThat(refused.problem().status()).isEqualTo(429);
            assertThat(refused.problem().code()).isEqualTo("request.too_many_attempts");
            return ((Number) refused.problem().params().get("retryAfterSeconds")).longValue();
        }
        throw new AssertionError("not refused");
    }

    private static void assertCode(Runnable attempt, String code) {
        assertThatThrownBy(attempt::run).isInstanceOfSatisfying(ApiException.class,
                refused -> assertThat(refused.problem().code()).isEqualTo(code));
    }

    /** A clock the test moves. */
    private static final class Moving extends Clock {
        private volatile Instant now;

        Moving(Instant now) {
            this.now = now;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        void set(Instant instant) {
            now = instant;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
