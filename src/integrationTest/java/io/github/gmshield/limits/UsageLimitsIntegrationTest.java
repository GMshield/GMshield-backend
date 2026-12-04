package io.github.gmshield.limits;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.gmshield.accounts.service.Accounts;
import io.github.gmshield.accounts.service.TestAccounts;
import io.github.gmshield.conversations.service.Conversations;
import io.github.gmshield.library.service.Language;
import io.github.gmshield.library.service.Library;
import io.github.gmshield.library.service.TestLibraries;
import io.github.gmshield.limits.service.UsageLimits;
import io.github.gmshield.materials.service.ImageSets;
import io.github.gmshield.materials.service.Uploads;
import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.shared.service.Ids;
import io.github.gmshield.shared.service.OwnerContext;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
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

/** Story 9.3 on PostgreSQL (test mode): requests at the same time, what is stored, a refusal's rows, and V66. */
@SpringBootTest(properties = {"GMSHIELD_MODE=test", "gmshield.jobs.sweep.enabled=false",
    "gmshield.materials.upload-sweep.enabled=false", "gmshield.materials.version-removal-sweep.enabled=false",
    "gmshield.library.deletion-sweep.enabled=false", "gmshield.exports.sweep.enabled=false",
    "gmshield.materials.index-retry-sweep.enabled=false",
    "gmshield.materials.index-count.enabled=false", "gmshield.limits.questions-per-day=50",
    "gmshield.files.dir=${java.io.tmpdir}/gmshield-limits-it"})
@ActiveProfiles("test-mode")
class UsageLimitsIntegrationTest {

    private static final long MB = 1024L * 1024;
    private static final String SCHEMA = "v66_limits_test";

    @Autowired
    private Accounts accounts;
    @Autowired
    private UsageLimits limits;
    @Autowired
    private io.github.gmshield.limits.data.LimitStore store;
    @Autowired
    private Uploads uploads;
    @Autowired
    private ImageSets sets;
    @Autowired
    private Conversations conversations;
    @Autowired
    private Library library;
    @Autowired
    private PlatformTransactionManager transactions;
    @Autowired
    private JdbcClient jdbc;

    @Test
    void twoUploadsAtOnceWithRoomForOneCreateOne() throws Exception {
        UUID owner = TestAccounts.ordinary(accounts);
        for (int file = 0; file < 4; file++) {
            as(owner, () -> uploads.create(100 * MB, "livro.pdf"));
        }

        List<String> answers = together(6, () -> as(owner, () -> uploads.create(60 * MB, "mais.pdf")));

        assertThat(answers).containsOnlyOnce("ok").filteredOn(answer -> !answer.equals("ok"))
                .hasSize(5).containsOnly("limit.storage");
        assertThat(rows("upload", owner)).isEqualTo(5);
        assertThat(rows("material", owner)).isEqualTo(5);
        assertThat(rows("material_version", owner)).isEqualTo(5);
    }

    @Test
    void twoQuestionsAtOnceAtFortyNineRecordOne() throws Exception {
        UUID owner = TestAccounts.ordinary(accounts);
        UUID campaign = campaign(owner);
        as(owner, () -> conversations.ask(campaign, "Quanto dano?"));
        jdbc.sql("update account_day_questions set questions = 49 where owner_id = ?").param(owner).update();

        List<String> answers = together(6, () -> as(owner, () -> conversations.ask(campaign, "E o alcance?")));

        assertThat(answers).containsOnlyOnce("ok").filteredOn(answer -> !answer.equals("ok"))
                .hasSize(5).containsOnly("limit.questions");
        assertThat(rows("turn", owner)).isEqualTo(2);
        assertThat(rows("job", owner)).isEqualTo(2);
        assertThat(as(owner, limits::usage).questions().used()).isEqualTo(50);
    }

    @Test
    void twoVersionsCountedAtOnceWithRoomForOneCountOneAndOneVersionCountedAtOnceCountsOnce() throws Exception {
        UUID owner = TestAccounts.ordinary(accounts);
        count(owner, Ids.newId(), 480);

        List<String> answers = together(6, () -> count(owner, Ids.newId(), 20));

        assertThat(answers).containsOnlyOnce("COUNTED").filteredOn(answer -> !answer.equals("COUNTED"))
                .hasSize(5).containsOnly("PAST_LIMIT");
        assertThat(as(owner, limits::usage).pages().used()).isEqualTo(500);

        UUID other = TestAccounts.ordinary(accounts);
        UUID version = Ids.newId();
        assertThat(together(6, () -> count(other, version, 30))).containsOnly("COUNTED");
        assertThat(as(other, limits::usage).pages().used()).isEqualTo(30);
    }

    @Test
    void aRefusalAndARollBackCountNothingAndOneAccountsUseNeverBlocksAnothers() throws Exception {
        UUID owner = TestAccounts.ordinary(accounts);
        UUID other = TestAccounts.ordinary(accounts);
        OwnerContext.runAs(owner, () -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
            limits.countQuestion(owner);
            status.setRollbackOnly();
            try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
                assertThat(pool.submit(() -> count(other, Ids.newId(), 5)))
                        .succeedsWithin(java.time.Duration.ofSeconds(5));
            }
        }));
        assertThat(as(owner, limits::usage).questions().used()).isZero();
        assertThat(as(other, limits::usage).pages().used()).isEqualTo(5);
    }

    @Test
    void theDeletionOfAnAccountsUseWaitsForAnOpenCountAndRemovesIt() throws Exception {
        UUID owner = TestAccounts.ordinary(accounts);
        CountDownLatch counted = new CountDownLatch(1);
        CountDownLatch commit = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<?> open = pool.submit(() -> OwnerContext.runAs(owner, () -> new TransactionTemplate(transactions)
                    .executeWithoutResult(status -> {
                        limits.countQuestion(owner);
                        limits.countPages(owner, Ids.newId(), 5);
                        counted.countDown();
                        try {
                            assertThat(commit.await(30, TimeUnit.SECONDS)).isTrue();
                        } catch (InterruptedException interrupted) {
                            throw new IllegalStateException(interrupted);
                        }
                    })));
            assertThat(counted.await(30, TimeUnit.SECONDS)).isTrue();
            Future<?> deletion = pool.submit(() -> OwnerContext.runAs(owner, () -> new TransactionTemplate(transactions)
                    .executeWithoutResult(status -> store.deleteOwner(owner))));
            assertThat(deletion).failsWithin(java.time.Duration.ofMillis(500));
            commit.countDown();
            open.get(30, TimeUnit.SECONDS);
            deletion.get(30, TimeUnit.SECONDS);
        }
        for (String table : List.of("account_day_questions", "version_pages", "account_usage_lock")) {
            assertThat(rows(table, owner)).as(table).isZero();
        }
    }

    @Test
    void storageCountsWholeFilesAndUploadsInProgressAndNothingDiscarded() {
        UUID owner = TestAccounts.ordinary(accounts);
        UUID other = TestAccounts.ordinary(accounts);
        as(other, () -> uploads.create(7, "outro.pdf"));
        as(owner, () -> uploads.create(100, "em-curso.pdf"));
        ImageSets.Created set = as(owner, () -> sets.create("Fotos", Uploads.Details.NONE,
                List.of(new ImageSets.Image("a.jpg", 1000), new ImageSets.Image("b.jpg", 2000))));
        jdbc.sql("update upload set state = 'failed', failure_code = 'upload.expired' where id = ?")
                .param(set.images().get(1).uploadId()).update();
        UUID whole = whole(owner, 40_000, "ready", null);
        whole(owner, 500_000, "superseded", null);
        whole(owner, 6_000_000, "failed", "ingestion.step_failed");
        whole(owner, 70_000_000, "failed", "ingestion.password_required");
        whole(owner, 80_000_000, "discarded", null);
        assertThat(as(owner, limits::usage).storage().used()).isEqualTo(6_541_100);

        jdbc.sql("update material_version set state = 'discarded' where id = ?").param(whole).update();

        assertThat(as(owner, limits::usage).storage().used()).isEqualTo(6_501_100);
    }

    @Test
    void anAccountThatIsMissingIsRefusedAndNothingIsStored() {
        UUID nobody = Ids.newId();

        assertThat(answer(() -> as(nobody, () -> uploads.create(10, "a.pdf")))).isEqualTo("limit.account_unreadable");

        assertThat(rows("upload", nobody)).isZero();
        assertThat(rows("material", nobody)).isZero();
    }

    @Test
    void theMigrationMarksTheStoredVersionsWithNoPages() {
        jdbc.sql("create schema " + SCHEMA).update();
        flyway("65").migrate();
        JdbcClient schema = JdbcClient.create(dataSource());
        UUID owner = Ids.newId();
        UUID material = Ids.newId();
        UUID version = Ids.newId();
        schema.sql("insert into material (id, owner_id, name) values (?, ?, ?)")
                .params(material, owner, new byte[] {1}).update();
        schema.sql("insert into material_version (id, owner_id, material_id, state, page_total)"
                + " values (?, ?, ?, 'ready', 400)").params(version, owner, material).update();

        flyway("66").migrate();

        assertThat(schema.sql("select version_id || ' ' || owner_id || ' ' || pages from version_pages")
                .query(String.class).list()).containsExactly(version + " " + owner + " 0");
        assertThat(schema.sql("select month from version_pages").query(LocalDate.class).single())
                .isEqualTo(LocalDate.now(UsageLimits.ZONE).withDayOfMonth(1));
        assertThat(schema.sql("select (select count(*) from account_day_questions)"
                + " + (select count(*) from account_usage_lock)").query(Long.class).single()).isZero();
    }

    @AfterEach
    void removeSchema() {
        jdbc.sql("drop schema if exists " + SCHEMA + " cascade").update();
    }

    private static DriverManagerDataSource dataSource() {
        return new DriverManagerDataSource("jdbc:postgresql://postgres:5432/gmshield?currentSchema=" + SCHEMA,
                "gmshield", "gmshield-test-mode");
    }

    private static Flyway flyway(String target) {
        return Flyway.configure().dataSource(dataSource()).schemas(SCHEMA).defaultSchema(SCHEMA).createSchemas(false)
                .locations("classpath:db/migration").target(target).load();
    }

    private UUID whole(UUID owner, long size, String state, String failure) {
        UUID material = Ids.newId();
        UUID version = Ids.newId();
        jdbc.sql("insert into material (id, owner_id, name) values (?, ?, ?)")
                .params(material, owner, new byte[] {1}).update();
        jdbc.sql("insert into material_version (id, owner_id, material_id, state, size_bytes, failure_code)"
                + " values (?, ?, ?, ?, ?, ?)").params(List.of(version, owner, material, state, size)).param(failure)
                .update();
        return version;
    }

    private String count(UUID owner, UUID version, int pages) {
        return as(owner, () -> new TransactionTemplate(transactions).execute(status ->
                limits.countPages(owner, version, pages).name()));
    }

    private UUID campaign(UUID owner) {
        return as(owner, () -> new TransactionTemplate(transactions).execute(status -> {
            TestLibraries.starter(library, Language.PT_BR);
            return library.currentCampaign().orElseThrow().id();
        }));
    }

    private static <T> T as(UUID owner, java.util.function.Supplier<T> work) {
        return OwnerContext.callAs(owner, work::get);
    }

    /** What each of {@code times} calls at the same time answered: its text, "ok", or the code of its refusal. */
    private static List<String> together(int times, Callable<?> call) throws Exception {
        CountDownLatch go = new CountDownLatch(1);
        List<Future<String>> running = new ArrayList<>();
        List<String> answers = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(times)) {
            for (int one = 0; one < times; one++) {
                running.add(pool.submit(() -> {
                    go.await();
                    return answer(call);
                }));
            }
            go.countDown();
            for (Future<String> one : running) {
                answers.add(one.get(60, TimeUnit.SECONDS));
            }
        }
        return answers;
    }

    private static String answer(Callable<?> call) {
        try {
            return call.call() instanceof String text ? text : "ok";
        } catch (ApiException refused) {
            return refused.problem().code();
        } catch (Exception other) {
            throw new IllegalStateException(other);
        }
    }

    private long rows(String table, UUID owner) {
        return jdbc.sql("select count(*) from " + table + " where owner_id = ?").param(owner).query(Long.class).single();
    }
}
