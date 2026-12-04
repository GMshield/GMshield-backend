package io.github.gmshield.limits;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.gmshield.jobs.service.CallUsage;
import io.github.gmshield.jobs.service.JobRef;
import io.github.gmshield.jobs.service.Lane;
import io.github.gmshield.jobs.service.ModelChoice;
import io.github.gmshield.jobs.service.UsageReports;
import io.github.gmshield.limits.data.PriceRow;
import io.github.gmshield.limits.data.PriceStore;
import io.github.gmshield.shared.service.Ids;
import io.github.gmshield.shared.service.OwnerContext;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Story 9.2 on PostgreSQL (test mode): prices in force, totals under concurrent reports, a repeated call, a rollback,
 * and V65 over stored calls and its refusals. Those run as a plain role that migrated its own schema: test mode's
 * superuser ignores revokes.
 */
@SpringBootTest(properties = {"GMSHIELD_MODE=test", "gmshield.jobs.sweep.enabled=false",
    "gmshield.materials.index-count.enabled=false"})
@ActiveProfiles("test-mode")
class ModelCostIntegrationTest {

    private static final String PLAIN = "gm_cost_it";
    private static final String SCHEMA = "v65_cost_test";
    private static final ModelChoice TERRA = new ModelChoice("azure-openai", "gpt-6.1-terra", "full");

    @Autowired
    private UsageReports usage;
    @Autowired
    private PriceStore prices;
    @Autowired
    private PlatformTransactionManager transactions;
    @Autowired
    private JdbcClient jdbc;

    @Test
    void reportsAtTheSameTimeAllCountInBothTotals() throws Exception {
        UUID owner = Ids.newId();
        long before = installationTotal();
        int threads = 8;
        int reports = 25;
        CountDownLatch go = new CountDownLatch(1);
        List<Future<?>> running = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            for (int thread = 0; thread < threads; thread++) {
                running.add(pool.submit(() -> {
                    go.await();
                    for (int report = 0; report < reports; report++) {
                        record(owner, false, call(10));
                    }
                    return null;
                }));
            }
            go.countDown();
            for (Future<?> one : running) {
                one.get(60, TimeUnit.SECONDS);
            }
        }

        long expected = threads * reports * 10_000L;
        assertThat(accountTotal(owner)).isEqualTo(expected);
        assertThat(installationTotal() - before).isEqualTo(expected);
        assertThat(jdbc.sql("select sum(cost_nanos) from model_call_usage where owner_id = ?").param(owner)
                .query(Long.class).single()).isEqualTo(expected);
    }

    @Test
    void theSameCallReportedAtTheSameTimeCountsOnce() throws Exception {
        UUID owner = Ids.newId();
        CallUsage call = call(10);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<?>> running = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(4)) {
            for (int thread = 0; thread < 4; thread++) {
                running.add(pool.submit(() -> {
                    go.await();
                    record(owner, false, call);
                    return null;
                }));
            }
            go.countDown();
            for (Future<?> one : running) {
                one.get(60, TimeUnit.SECONDS);
            }
        }

        assertThat(accountTotal(owner)).isEqualTo(10_000);
        assertThat(rows(owner)).isOne();
    }

    @Test
    void anotherOwnersReportCommitsWhileOneThatRecordedHasNotCommitted() throws Exception {
        UUID waiting = Ids.newId();
        UUID other = Ids.newId();
        long before = installationTotal();
        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            // A failure inside rolls the waiting transaction back, so a blocked report ends and the pool closes.
            OwnerContext.runAs(waiting, () -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
                usage.record(job(waiting), TERRA, List.of(call(1)));
                assertThat(pool.submit(() -> record(other, false, call(2)))).succeedsWithin(Duration.ofSeconds(5));
            }));
        }

        assertThat(accountTotal(waiting)).isEqualTo(1_000);
        assertThat(accountTotal(other)).isEqualTo(2_000);
        assertThat(installationTotal() - before).isEqualTo(3_000);
    }

    @Test
    void cacheWritesOfAReportedCallAreCharged() {
        UUID owner = Ids.newId();

        record(owner, false, new CallUsage(Ids.newId(), null, 100, 20, 30, 4, 1, false));

        long cost = 50 * 1000 + 20 * 50 + 30 * 1250 + 4 * 5000;
        assertThat(jdbc.sql("select cost_nanos from model_call_usage where owner_id = ?").param(owner).query(Long.class)
                .single()).isEqualTo(cost);
        assertThat(accountTotal(owner)).isEqualTo(cost);
    }

    @Test
    void thePriceInForceIsTheLatestThatHasStarted() {
        OwnerContext.runAs(Ids.newId(), () -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
            status.setRollbackOnly();
            jdbc.sql("insert into model_price values ('azure-openai', 'made-up', date '2026-10-01', 1, 2, 3, 4),"
                    + " ('azure-openai', 'made-up', date '2026-12-10', 21, 22, 23, 24),"
                    + " ('azure-openai', 'made-up', date '2026-11-10', 11, 12, 13, 14)").update();
            PriceRow first = new PriceRow("azure-openai", "made-up", LocalDate.of(2026, 10, 1), 1, 2, 3, 4);
            PriceRow second = new PriceRow("azure-openai", "made-up", LocalDate.of(2026, 11, 10), 11, 12, 13, 14);

            assertThat(inForce(LocalDate.of(2026, 9, 30))).isEmpty();
            assertThat(inForce(LocalDate.of(2026, 11, 9))).contains(first);
            assertThat(inForce(LocalDate.of(2026, 11, 10))).contains(second);
            assertThat(inForce(LocalDate.of(2026, 11, 11))).contains(second);
        }));
    }

    private Optional<PriceRow> inForce(LocalDate day) {
        return prices.inForce("azure-openai", "made-up", day);
    }

    @Test
    void aRolledBackReportLeavesNoRowAndTheTotalsAsTheyWere() {
        UUID owner = Ids.newId();
        record(owner, false, call(1));
        long before = installationTotal();

        record(owner, true, call(5));

        assertThat(rows(owner)).isOne();
        assertThat(accountTotal(owner)).isEqualTo(1_000);
        assertThat(installationTotal()).isEqualTo(before);
    }

    @Test
    void usageOfAModelWithoutAPriceIsRefused() {
        UUID owner = Ids.newId();

        assertThatThrownBy(() -> OwnerContext.runAs(owner, () -> new TransactionTemplate(transactions)
                .executeWithoutResult(status -> usage.record(job(owner), new ModelChoice("openai", "x", "full"),
                        List.of(call(1)))))).hasMessage("limits.price_missing");

        assertThat(rows(owner)).isZero();
    }

    @Test
    void theMigrationPricesTheStoredCallsThatHaveAPriceAndLeavesTheOthers() {
        JdbcClient application = plainRoleAt("64");
        UUID one = Ids.newId();
        UUID two = Ids.newId();
        // Before the seed's start date too: stored calls take the seeded price whatever their day.
        store(application, one, "gpt-6.1-terra", 1_000_000, 200_000, 0, "2026-11-30T23:30:00-03:00");
        store(application, one, "gpt-6.1-terra", 10, 20, 0, "2026-09-15T12:00:00Z");
        store(application, two, "gpt-6.1-terra", 11, 0, 10, "2026-12-01T00:00:00Z");
        store(application, two, "unknown-model", 999, 0, 0, "2026-12-01T00:00:00Z");

        flyway(null).migrate();

        assertThat(application.sql("select cost_nanos from " + SCHEMA + ".model_call_usage"
                + " where model = 'unknown-model'")
                .query((row, number) -> row.getObject(1)).list()).containsExactly((Object) null);
        LocalDate september = LocalDate.of(2026, 9, 1);
        LocalDate december = LocalDate.of(2026, 12, 1);
        // One uncached input token and 10 cache writes for the second owner; for the first, 800,000
        // input, 200,000 cache reads and 100,000 output: 23:30 at -03:00 is December in UTC.
        assertThat(totals(application, "account_month_cost where owner_id = '" + one + "'"))
                .containsOnly(Map.entry(december, 1_310_000_000L), Map.entry(september, 20L * 50 + 500_000_000L));
        assertThat(totals(application, "account_month_cost where owner_id = '" + two + "'"))
                .containsOnly(Map.entry(december, 1_000L + 10 * 1250 + 500_000_000L));
        assertThat(totals(application, "installation_month_cost"))
                .containsOnly(Map.entry(december, 1_310_000_000L + 500_013_500L), Map.entry(september, 500_001_000L));
    }

    @Test
    void theApplicationsAccountCanAddAndReadAPriceButNotChangeOrRemoveOne() {
        JdbcClient application = plainRoleAt("65");
        String table = SCHEMA + ".model_price";
        application.sql("insert into " + table
                + " values ('azure-openai', 'gpt-6.1-terra', date '2027-01-01', 1, 2, 3, 4)")
                .update();

        for (String change : List.of("update " + table + " set input_nanos = 0", "delete from " + table,
                "truncate " + table)) {
            assertThatThrownBy(() -> application.sql(change).update()).as(change)
                    .rootCause().isInstanceOfSatisfying(SQLException.class,
                            refused -> assertThat(refused.getSQLState()).isEqualTo("42501"));
        }
        assertThat(application.sql("select model || ' ' || starts_on || ' ' || input_nanos || ' ' || cache_read_nanos"
                + " || ' ' || cache_write_nanos || ' ' || output_nanos from " + table).query(String.class).list())
                .containsExactlyInAnyOrder("gpt-6.1-terra 2026-10-01 1000 50 1250 5000",
                        "gpt-6-luna 2026-10-01 100 10 125 500", "gpt-6.1-terra 2027-01-01 1 2 3 4");
        // The earlier release's insert, which names no cost.
        store(application, Ids.newId(), "gpt-6.1-terra", 1, 0, 0, "2026-12-01T00:00:00Z");
    }

    @AfterEach
    void removePlainRole() {
        jdbc.sql("drop schema if exists " + SCHEMA + " cascade").update();
        jdbc.sql("drop role if exists " + PLAIN).update();
    }

    private JdbcClient plainRoleAt(String version) {
        removePlainRole();
        jdbc.sql("create role " + PLAIN + " login nosuperuser password '" + PLAIN + "'").update();
        jdbc.sql("create schema " + SCHEMA + " authorization " + PLAIN).update();
        flyway(version).migrate();
        return JdbcClient.create(plain());
    }

    private static DriverManagerDataSource plain() {
        return new DriverManagerDataSource("jdbc:postgresql://postgres:5432/gmshield?currentSchema=" + SCHEMA, PLAIN,
                PLAIN);
    }

    private static Flyway flyway(String target) {
        return Flyway.configure().dataSource(plain()).schemas(SCHEMA).defaultSchema(SCHEMA).createSchemas(false)
                .locations("classpath:db/migration").target(target == null ? "latest" : target).load();
    }

    private static void store(JdbcClient application, UUID owner, String model, long input, long cacheRead,
                              long cacheWrite, String at) {
        application.sql("insert into " + SCHEMA + ".model_call_usage (call_id, owner_id, job_id, provider, model, tier,"
                + " input_tokens, cache_read, cache_write, output_tokens, reasoning, created_at)"
                + " values (?, ?, ?, 'azure-openai', ?, 'full', ?, ?, ?, 100000, 60000, ?::timestamptz)")
                .params(Ids.newId(), owner, Ids.newId(), model, input, cacheRead, cacheWrite, at).update();
    }

    private static Map<LocalDate, Long> totals(JdbcClient application, String from) {
        return application.sql("select month, cost_nanos from " + SCHEMA + "." + from)
                .query((row, number) -> Map.entry(row.getObject(1, LocalDate.class), row.getLong(2))).list().stream()
                .collect(java.util.stream.Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    private void record(UUID owner, boolean rollBack, CallUsage call) {
        OwnerContext.runAs(owner, () -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
            usage.record(job(owner), TERRA, List.of(call));
            if (rollBack) {
                status.setRollbackOnly();
            }
        }));
    }

    private static JobRef job(UUID owner) {
        return new JobRef(Ids.newId(), owner, "test.model", Lane.INTERACTIVE, 1, "0".repeat(31) + "1");
    }

    private static CallUsage call(long input) {
        return new CallUsage(Ids.newId(), null, input, 0, 0, 0, 0, false);
    }

    private long accountTotal(UUID owner) {
        return jdbc.sql("select sum(cost_nanos) from account_month_cost where owner_id = ?").param(owner)
                .query(Long.class).single();
    }

    private long installationTotal() {
        return jdbc.sql("select coalesce(sum(cost_nanos), 0) from installation_month_cost").query(Long.class).single();
    }

    private long rows(UUID owner) {
        return jdbc.sql("select count(*) from model_call_usage where owner_id = ?").param(owner).query(Long.class)
                .single();
    }
}
