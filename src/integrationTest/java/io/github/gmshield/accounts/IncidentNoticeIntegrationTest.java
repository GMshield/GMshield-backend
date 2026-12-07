package io.github.gmshield.accounts;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import io.github.gmshield.accounts.data.GuardStore;
import io.github.gmshield.accounts.data.IncidentNoticeStore;
import io.github.gmshield.accounts.service.AccountBlocks;
import io.github.gmshield.accounts.service.Accounts;
import io.github.gmshield.accounts.service.IncidentNotices;
import io.github.gmshield.accounts.service.MailStandIn;
import io.github.gmshield.accounts.service.OutgoingMail;
import io.github.gmshield.accounts.service.TestAccounts;
import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.shared.service.Ids;
import io.github.gmshield.shared.service.OwnerContext;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Story 10.3 on PostgreSQL and Redis (test mode): one shown notice at a time (V70's partial unique index), the rounds of
 * its mails to the outbox until every account is handled, each counted in the guard's day window, the incident share of
 * that window in one Redis script, and a withdrawal that waits for the mail being sent (the row's lock).
 */
@SpringBootTest(properties = {"GMSHIELD_MODE=test", "gmshield.jobs.sweep.enabled=false",
    "gmshield.materials.upload-sweep.enabled=false", "gmshield.materials.version-removal-sweep.enabled=false",
    "gmshield.library.deletion-sweep.enabled=false", "gmshield.exports.sweep.enabled=false",
    "gmshield.materials.index-retry-sweep.enabled=false",
    "gmshield.materials.index-count.enabled=false", "gmshield.accounts.block-sweep.enabled=false",
    "gmshield.accounts.incident-mail.enabled=false", "gmshield.files.dir=${java.io.tmpdir}/gmshield-incident-it"})
@ActiveProfiles("test-mode")
class IncidentNoticeIntegrationTest {

    @Autowired
    private Accounts accounts;
    @Autowired
    private IncidentNotices notices;
    @Autowired
    private IncidentNoticeStore store;
    @Autowired
    private GuardStore guard;
    @Autowired
    private MailStandIn outbox;
    @Autowired
    private PlatformTransactionManager transactions;
    @Autowired
    private JdbcClient jdbc;
    @Autowired
    private AccountBlocks blocks;
    @Autowired
    private StringRedisTemplate redis;

    /** The guard's day window, shared with every other test of the database and Redis. */
    private static final String MAIL_DAY = "gmshield:guard:mail-day";
    /** The window's members before the test: the ones added here are taken out again afterwards. */
    private Set<String> windowBefore = Set.of();

    private final List<UUID> created = new ArrayList<>();
    private UUID actor;

    @BeforeEach
    void administrator() {
        Set<String> members = redis.opsForZSet().range(MAIL_DAY, 0, -1);
        windowBefore = members == null ? Set.of() : Set.copyOf(members);
        jdbc.sql("delete from incident_notice").update();
        actor = account();
        TestAccounts.allowlist(accounts, actor);
    }

    /** The database is shared by every test: no notice may stay shown. */
    @AfterEach
    void removeWhatWasMade() {
        jdbc.sql("delete from incident_notice").update();
        created.forEach(id -> jdbc.sql("delete from account where id = ?").param(id).update());
        // The mails reserved here stay out of the day total of the account-mail tests that follow.
        Set<String> members = redis.opsForZSet().range(MAIL_DAY, 0, -1);
        if (members != null) {
            members.stream().filter(member -> !windowBefore.contains(member))
                    .forEach(member -> redis.opsForZSet().remove(MAIL_DAY, member));
        }
    }

    @Test
    void oneNoticeIsShownAtATimeAndItsMailsReachEveryConfirmedAccountOnce() {
        UUID ana = account();
        UUID bea = account();
        UUID unconfirmed = Ids.newId();
        OwnerContext.runAs(unconfirmed, () -> TestAccounts.unconfirmed(accounts, unconfirmed));
        created.add(unconfirmed);
        // Blocked accounts get the mail too: the SQL rule is confirmed, and active or blocked.
        blocks.block(actor, bea);
        long active = count("confirmed and state = 'active'");
        long blocked = count("confirmed and state = 'blocked'");
        assertThat(blocked).isPositive();
        long windowBefore = window();

        IncidentNotices.Notice published = notices.publish(actor, "Aviso <b>", "Notice <b>", true);
        assertThat(published.mail().total()).isEqualTo(active + blocked);

        assertThat(notices.shown()).map(IncidentNotices.Notice::id).contains(published.id());
        assertThat(codeOf(() -> notices.publish(actor, "Outro", "Other", false))).isEqualTo("request.notice_published");
        assertThat(jdbc.sql("select count(*) from incident_notice").query(Long.class).single()).isEqualTo(1L);
        assertThat(published.mail().total()).isGreaterThanOrEqualTo(3);

        IncidentNotices.Mail mail = published.mail();
        for (int round = 0; round < 200 && !mail.state().equals(IncidentNotices.STATE_FINISHED); round++) {
            notices.sendRound();
            mail = notices.latest().orElseThrow().mail();
            assertThat(mail.state()).as("the incident share of the day is not used up").isNotEqualTo("waiting");
        }

        assertThat(mail.state()).isEqualTo(IncidentNotices.STATE_FINISHED);
        assertThat(mail.sent()).isGreaterThanOrEqualTo(3).isLessThanOrEqualTo(mail.total());
        for (UUID id : List.of(actor, ana, bea)) {
            OutgoingMail got = outbox.latest(address(id)).orElseThrow();
            assertThat(got.kind()).isEqualTo(OutgoingMail.INCIDENT);
            assertThat(got.text()).contains("Aviso <b>").contains("Notice <b>");
            assertThat(got.html()).contains("Aviso &lt;b&gt;").doesNotContain("<b>");
        }
        assertThat(outbox.latest(address(unconfirmed))).isEmpty();
        assertThat(window()).isEqualTo(windowBefore + mail.sent());
        Map<String, Object> row = jdbc.sql("select mail_state, mail_sent, mail_cursor, mail_wait_until from incident_notice")
                .query().singleRow();
        assertThat(row.get("mail_state")).isEqualTo("finished");
        assertThat(((Number) row.get("mail_sent")).intValue()).isEqualTo(mail.sent());
        assertThat(row.get("mail_wait_until")).isNull();

        notices.withdraw(actor, published.id());
        notices.withdraw(actor, published.id());
        assertThat(notices.shown()).isEmpty();
        assertThat(notices.publish(actor, "Novo", "New", false).mail()).isNull();
    }

    @Test
    void aWithdrawalWaitsForTheMailBeingSent() throws Exception {
        UUID id = notices.publish(actor, "Aviso", "Notice", true).id();
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<Void> mailing = CompletableFuture.runAsync(() -> OwnerContext.runAs(id, () ->
                new TransactionTemplate(transactions).executeWithoutResult(status -> {
                    assertThat(store.lock(id)).isPresent();
                    locked.countDown();
                    await(release);
                })));
        assertThat(locked.await(30, TimeUnit.SECONDS)).isTrue();

        CompletableFuture<Void> withdrawal = CompletableFuture.runAsync(() -> notices.withdraw(actor, id));

        assertThat(catchThrowableOfType(TimeoutException.class, () -> withdrawal.get(1, TimeUnit.SECONDS))).isNotNull();
        release.countDown();
        mailing.get(30, TimeUnit.SECONDS);
        withdrawal.get(30, TimeUnit.SECONDS);
        IncidentNotices.Notice withdrawn = notices.latest().orElseThrow();
        assertThat(withdrawn.withdrawnAt()).isNotNull();
        assertThat(withdrawn.mail().state()).isEqualTo(IncidentNotices.STATE_STOPPED);
    }

    @Test
    void theIncidentShareAddsAMailOnlyBelowItsTotalAndAnswersWhenTheWindowHasRoom() {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        long count = window();
        int total = (int) count + 2;

        assertThat(guard.reserveMailBelow(now, total).isReserved()).isTrue();
        assertThat(guard.reserveMailBelow(now.plusMillis(1), total).isReserved()).isTrue();
        Instant oldest = guard.mailsSince(now.minus(Duration.ofHours(24))).oldest();
        assertThat(guard.reserveMailBelow(now.plusMillis(2), total).room()).isEqualTo(oldest.plus(Duration.ofHours(24)));

        assertThat(window()).isEqualTo(count + 2);
    }

    @Test
    void withMoreMailsInTheWindowThanTheShareTheAnswerIsWhenEnoughOfThemHaveLeft() {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        for (int i = 0; i < 3; i++) {
            assertThat(guard.reserveMailBelow(now.plusMillis(i), (int) window() + 1).isReserved()).isTrue();
        }
        long count = window();
        int total = (int) count - 2;
        Set<ZSetOperations.TypedTuple<String>> leaving = redis.opsForZSet().rangeWithScores(MAIL_DAY, count - total,
                count - total);
        long leavingAt = leaving.iterator().next().getScore().longValue();

        GuardStore.Reservation answer = guard.reserveMailBelow(now.plusMillis(3), total);

        assertThat(answer.isReserved()).isFalse();
        assertThat(answer.room()).isEqualTo(Instant.ofEpochMilli(leavingAt).plus(Duration.ofHours(24)));
        assertThat(window()).isEqualTo(count);
    }

    @Test
    void aMailWhoseDeliveryFailedGivesItsPlaceInTheWindowBack() {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        long count = window();
        GuardStore.Reservation reserved = guard.reserveMailBelow(now, (int) count + 1);
        assertThat(reserved.isReserved()).isTrue();
        assertThat(window()).isEqualTo(count + 1);

        guard.releaseMail(reserved.member());
        guard.releaseMail(reserved.member());

        assertThat(window()).isEqualTo(count);
        assertThat(guard.reserveMailBelow(now.plusMillis(1), (int) count + 1).isReserved()).isTrue();
    }

    private long count(String where) {
        return jdbc.sql("select count(*) from account where " + where).query(Long.class).single();
    }

    private long window() {
        return guard.mailsSince(Instant.now().minus(Duration.ofHours(24))).count();
    }

    private UUID account() {
        UUID id = TestAccounts.ordinary(accounts, Ids.newId());
        created.add(id);
        return id;
    }

    private static String address(UUID id) {
        return "t" + id.toString().replace("-", "") + "@example.test";
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(30, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static String codeOf(Runnable work) {
        ApiException refused = catchThrowableOfType(ApiException.class, work::run);
        return refused == null ? "ok" : refused.problem().code();
    }
}
