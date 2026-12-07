package io.github.gmshield.accounts.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.gmshield.accounts.data.AccountActivityStore;
import io.github.gmshield.accounts.data.SignInMethod;
import io.github.gmshield.administration.service.AccountReads;
import io.github.gmshield.administration.service.ServerReads;
import io.github.gmshield.jobs.service.JobCounts;
import io.github.gmshield.limits.service.UsageFigures;
import io.github.gmshield.limits.service.UsageLimits;
import io.github.gmshield.materials.service.Uploads;
import io.github.gmshield.shared.service.Ids;
import io.github.gmshield.shared.service.OwnerContext;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;

/**
 * Story 9.5 on PostgreSQL (test mode, with {@code UsageLimitsIntegrationTest}'s context): the list of accounts, the write
 * of an account's activity and its cascade, what accounts use, and the counts of jobs. Accounts of this class are created
 * in the year 2100, so they come first whatever the other classes left.
 */
@SpringBootTest(properties = {"GMSHIELD_MODE=test", "gmshield.jobs.sweep.enabled=false",
    "gmshield.materials.upload-sweep.enabled=false", "gmshield.materials.version-removal-sweep.enabled=false",
    "gmshield.library.deletion-sweep.enabled=false", "gmshield.exports.sweep.enabled=false",
    "gmshield.materials.index-retry-sweep.enabled=false",
    "gmshield.materials.index-count.enabled=false", "gmshield.limits.questions-per-day=50",
    "gmshield.files.dir=${java.io.tmpdir}/gmshield-limits-it"})
@ActiveProfiles("test-mode")
class AdministrationDashboardIntegrationTest {

    private static final Instant FUTURE = Instant.parse("2100-01-01T00:00:00Z");
    private static final String KIND = "dashboard-it";

    @Autowired
    private Accounts accounts;
    @Autowired
    private AccountList list;
    @Autowired
    private AccountReads reads;
    @Autowired
    private AccountActivity activity;
    @Autowired
    private AccountActivityStore activityStore;
    @Autowired
    private Sessions sessions;
    @Autowired
    private UsageFigures figures;
    @Autowired
    private UsageLimits limits;
    @Autowired
    private ServerReads server;
    @Autowired
    private JobCounts counts;
    @Autowired
    private Uploads uploads;
    @Autowired
    private JdbcClient jdbc;

    private final List<UUID> created = new ArrayList<>();

    @AfterEach
    void removeTheAccounts() {
        jdbc.sql("delete from job where kind = ?").param(KIND).update();
        // An administrator left behind would change what the first-administrator tests find.
        created.forEach(id -> jdbc.sql("delete from account where id = ?").param(id).update());
    }

    @Test
    void theListIsNewestFirstThenByIdWithItsFiltersPagesAndTotal() {
        UUID oldest = account(1);
        UUID tied = account(2);
        UUID alsoTied = account(2);
        UUID newest = account(3);
        TestAccounts.allowlist(accounts, tied);
        OwnerContext.runAs(newest, () -> TestAccounts.deleting(accounts, newest));
        UUID second = tied.toString().compareTo(alsoTied.toString()) > 0 ? tied : alsoTied;
        UUID third = second.equals(tied) ? alsoTied : tied;

        AccountList.Page page = list.page(null, null, null, 0, 4);

        assertThat(ids(page)).containsExactly(newest, second, third, oldest);
        assertThat(page.total()).isEqualTo(jdbc.sql("select count(*) from account").query(Long.class).single());
        assertThat(page.items().getFirst().username()).isNull();
        assertThat(page.items().getFirst().state()).isEqualTo("deleting");
        assertThat(page.items().get(1).createdAt()).isEqualTo(FUTURE.plusSeconds(2));
        assertThat(ids(list.page(null, null, null, 1, 2))).containsExactly(second, third);
        assertThat(ids(list.page(null, "ordinary", "active", 0, 2))).containsExactly(alsoTied, oldest);
        assertThat(ids(list.page(null, "allowlisted", null, 0, 1))).containsExactly(tied);
        assertThat(list.page(null, "ordinary", "active", 0, 1).total()).isEqualTo(
                jdbc.sql("select count(*) from account where tier = 'ordinary' and state = 'active'").query(Long.class)
                        .single());
    }

    @Test
    void theUsernameFilterFindsItsAccountInAnyCaseAndAppliesWithTheTier() {
        // The usernames of TestAccounts are too long to be filtered by.
        UUID account = Ids.newId();
        String name = "Painel_" + account.toString().substring(24);
        created.add(account);
        OwnerContext.runAs(account, () -> accounts.createPassword(account, name + "@example.test", name, "hash", "1",
                FUTURE).orElseThrow());
        account(2);
        String otherCase = name.toUpperCase(Locale.ROOT);

        AccountList.Page found = list.page(otherCase, null, null, 0, 10);

        assertThat(ids(found)).containsExactly(account);
        assertThat(found.total()).isEqualTo(1);
        AccountList.Page otherTier = list.page(otherCase, "allowlisted", null, 0, 10);
        assertThat(otherTier.items()).isEmpty();
        assertThat(otherTier.total()).isZero();
    }

    @Test
    void aRowWhoseSealFailsIsListedWithoutNameTierOrState() {
        UUID edited = account(1);
        jdbc.sql("update account set tier = 'allowlisted' where id = ?").param(edited).update();

        AccountList.Item item = list.page(null, null, null, 0, 1).items().getFirst();

        assertThat(item.id()).isEqualTo(edited);
        assertThat(item.username()).isNull();
        assertThat(item.tier()).isNull();
        assertThat(item.state()).isNull();
        assertThat(reads.page(null, null, null, 0, 1).items().getFirst().use())
                .isEqualTo(new UsageFigures.Figures(0, 0, 0));
    }

    @Test
    void activityIsWrittenOnceAMinuteAlsoWhenManyRequestsCome() throws Exception {
        UUID account = account(1);
        assertThat(list.page(null, null, null, 0, 1).items().getFirst().lastActivityAt()).isNull();
        Instant at = Instant.parse("2026-12-03T10:00:00Z");

        assertThat(together(account, at)).isEqualTo(1);
        assertThat(activityStore.record(account, at.plusSeconds(59), at.minusSeconds(1))).isFalse();
        assertThat(together(account, at.plusSeconds(60))).isEqualTo(1);

        assertThat(list.page(null, null, null, 0, 1).items().getFirst().lastActivityAt()).isEqualTo(at.plusSeconds(60));
    }

    @Test
    void aSignInStoresTheActivityAndItGoesWithTheAccount() {
        UUID account = account(1);
        Instant before = Instant.now().truncatedTo(ChronoUnit.MILLIS);

        sessions.start(accounts.byId(account).orElseThrow(), SignInMethod.PASSWORD);

        assertThat(activityStore.of(List.of(account)).get(account)).isAfterOrEqualTo(before);
        accounts.remove(account);
        assertThat(jdbc.sql("select count(*) from account_activity where account_id = ?").param(account)
                .query(Long.class).single()).isZero();
    }

    @Test
    void activityOfAnAccountThatIsGoneFailsInTheStoreAndNeverInTheRequest() {
        UUID gone = Ids.newId();

        assertThatThrownBy(() -> activityStore.record(gone, FUTURE, FUTURE))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatCode(() -> activity.seen(gone, FUTURE)).doesNotThrowAnyException();
    }

    @Test
    void whatAnAccountUsesIsItsOwnAndOfThisMonth() {
        UUID used = account(2);
        UUID fresh = account(1);
        OwnerContext.callAs(used, () -> uploads.create(1000, "em-curso.pdf"));
        LocalDate month = LocalDate.now(UsageLimits.ZONE).withDayOfMonth(1);
        questions(used, month.minusDays(1), 100);
        questions(used, month, 3);
        questions(used, month.plusDays(20), 4);
        questions(used, month.plusMonths(1), 100);
        LocalDate costMonth = LocalDate.now(ZoneOffset.UTC).withDayOfMonth(1);
        cost(used, costMonth, 9_007_199_254_740_993L);
        cost(used, costMonth.minusMonths(1), 5);

        List<AccountReads.Item> items = reads.page(null, null, null, 0, 2).items();

        assertThat(items.get(0).account().id()).isEqualTo(used);
        assertThat(items.get(0).use()).isEqualTo(new UsageFigures.Figures(1000, 7, 9_007_199_254_740_993L));
        assertThat(OwnerContext.<UsageLimits.Usage, RuntimeException>callAs(used, limits::usage).storage().used())
                .isEqualTo(1000);
        assertThat(items.get(1).account().id()).isEqualTo(fresh);
        assertThat(items.get(1).use()).isEqualTo(new UsageFigures.Figures(0, 0, 0));
        assertThat(figures.ofAccounts(List.of())).isEmpty();
    }

    @Test
    void theInstallationsSpendingIsThisMonths() {
        LocalDate month = LocalDate.now(ZoneOffset.UTC).withDayOfMonth(1);
        long before = server.state().spending().costNanos();
        for (LocalDate of : List.of(month, month.minusMonths(1))) {
            jdbc.sql("insert into installation_month_cost as total (month, cost_nanos) values (?, 250)"
                    + " on conflict (month) do update set cost_nanos = total.cost_nanos + 250").param(of).update();
        }

        assertThat(server.state().spending().costNanos()).isEqualTo(before + 250);
        assertThat(server.state().disk()).isNotNull();
        assertThat(server.state().memory().totalBytes()).isPositive();
    }

    @Test
    void theJobsAreTheIngestionLanesWaitingRunningAndFailedInSevenDays() {
        JobCounts.Counts before = counts.ingestion();
        Instant now = Instant.now();
        job("ingestion", "waiting", now);
        job("ingestion", "offered", now);
        job("ingestion", "running", now);
        job("ingestion", "failed", now.minus(Duration.ofDays(7)).plusSeconds(60));
        job("ingestion", "failed", now.minus(Duration.ofDays(7)).minusSeconds(60));
        job("ingestion", "done", now);
        job("ingestion", "cancelled", now);
        for (String state : List.of("waiting", "offered", "running", "failed")) {
            job("interactive", state, now);
        }

        JobCounts.Counts after = counts.ingestion();

        assertThat(after.waiting() - before.waiting()).isEqualTo(2);
        assertThat(after.running() - before.running()).isEqualTo(1);
        assertThat(after.failed() - before.failed()).isEqualTo(1);
    }

    /** An ordinary, active account created this many seconds into 2100. */
    private UUID account(long second) {
        UUID id = TestAccounts.ordinary(accounts);
        jdbc.sql("update account set created_at = ? where id = ?")
                .params(OffsetDateTime.ofInstant(FUTURE.plusSeconds(second), ZoneOffset.UTC), id).update();
        created.add(id);
        return id;
    }

    /** How many of eight requests at once wrote. */
    private long together(UUID account, Instant at) throws Exception {
        try (ExecutorService pool = Executors.newFixedThreadPool(8)) {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Boolean>> answers = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                answers.add(pool.submit(() -> {
                    start.await();
                    return activityStore.record(account, at, at.minus(AccountActivity.INTERVAL));
                }));
            }
            start.countDown();
            long written = 0;
            for (Future<Boolean> answer : answers) {
                written += answer.get() ? 1 : 0;
            }
            return written;
        }
    }

    private void questions(UUID owner, LocalDate day, int questions) {
        jdbc.sql("insert into account_day_questions (owner_id, day, questions) values (?, ?, ?)")
                .params(owner, day, questions).update();
    }

    private void cost(UUID owner, LocalDate month, long nanos) {
        jdbc.sql("insert into account_month_cost (owner_id, month, cost_nanos) values (?, ?, ?)")
                .params(owner, month, nanos).update();
    }

    private void job(String lane, String state, Instant updatedAt) {
        jdbc.sql("insert into job (id, owner_id, kind, lane, state, trace_id, created_at, updated_at)"
                        + " values (?, ?, ?, ?, ?, ?, ?, ?)")
                .params(Ids.newId(), Ids.newId(), KIND, lane, state, "0".repeat(32),
                        OffsetDateTime.ofInstant(updatedAt.minus(Duration.ofDays(30)), ZoneOffset.UTC),
                        OffsetDateTime.ofInstant(updatedAt, ZoneOffset.UTC)).update();
    }

    private static List<UUID> ids(AccountList.Page page) {
        return page.items().stream().map(AccountList.Item::id).toList();
    }
}
