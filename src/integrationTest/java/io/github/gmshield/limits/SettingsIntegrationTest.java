package io.github.gmshield.limits;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import io.github.gmshield.accounts.service.Accounts;
import io.github.gmshield.accounts.service.Allowlist;
import io.github.gmshield.accounts.service.TestAccounts;
import io.github.gmshield.limits.service.AbuseEvents;
import io.github.gmshield.limits.service.Settings;
import io.github.gmshield.limits.service.Settings.Change;
import io.github.gmshield.limits.service.UsageLimits;
import io.github.gmshield.materials.service.Uploads;
import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.shared.service.Ids;
import io.github.gmshield.shared.service.OwnerContext;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Story 9.9 on PostgreSQL (test mode): two saves at once, rollback, the next request and the table's checks. */
@SpringBootTest(properties = {"GMSHIELD_MODE=test", "gmshield.jobs.sweep.enabled=false",
    "gmshield.materials.upload-sweep.enabled=false", "gmshield.materials.version-removal-sweep.enabled=false",
    "gmshield.library.deletion-sweep.enabled=false", "gmshield.exports.sweep.enabled=false",
    "gmshield.materials.index-retry-sweep.enabled=false",
    "gmshield.materials.index-count.enabled=false", "gmshield.accounts.block-sweep.enabled=false",
    "gmshield.files.dir=${java.io.tmpdir}/gmshield-settings-it"})
@ActiveProfiles("test-mode")
class SettingsIntegrationTest {

    /** The lock of tier changes ({@code JdbcAccountStore}). */
    private static final int TIERS = 9001;
    /** A lock of this test, to pause a transaction. */
    private static final int PAUSE = 9009;

    @Autowired
    private Accounts accounts;
    @Autowired
    private Allowlist allowlist;
    @Autowired
    private Settings settings;
    @Autowired
    private UsageLimits limits;
    @Autowired
    private Uploads uploads;
    @Autowired
    private AbuseEvents events;
    @Autowired
    private PlatformTransactionManager transactions;
    @Autowired
    private JdbcClient jdbc;

    private final List<UUID> created = new ArrayList<>();
    private UUID actor;

    @BeforeEach
    void administrator() {
        jdbc.sql("delete from setting").update();
        actor = account();
        TestAccounts.allowlist(accounts, actor);
    }

    /** The database is shared by every test: no changed setting may stay. */
    @AfterEach
    void removeWhatWasMade() {
        jdbc.sql("drop trigger if exists refuse_it on audit_entry").update();
        jdbc.sql("drop function if exists refuse_it()").update();
        jdbc.sql("delete from setting").update();
        created.forEach(id -> jdbc.sql("delete from account where id = ?").param(id).update());
    }

    @Test
    void aSavedValueAppliesFromTheNextRequest() {
        UUID owner = account();
        question(owner);

        save("questions", 1);
        assertThat(codeOf(() -> question(owner))).isEqualTo("limit.questions");
        save("questions", 2);
        question(owner);
        save("questions", 0);
        assertThat(codeOf(() -> question(owner))).isEqualTo("limit.questions");
        save("file_size", 10);
        assertThat(codeOf(() -> OwnerContext.runAs(owner, () -> uploads.create(11, "livro.pdf")))).isEqualTo("limit.file_size");
    }

    @Test
    void aLowerThresholdBlocksAtTheNextEvent() {
        UUID owner = account();
        for (int file = 0; file < 4; file++) {
            events.fileRejected(owner, Ids.newId());
        }

        save("upload_count", 3);
        assertThat(accounts.byId(owner).orElseThrow().state()).isEqualTo("active");
        events.fileRejected(owner, Ids.newId());

        assertThat(accounts.byId(owner).orElseThrow().state()).isEqualTo("blocked");
    }

    @Test
    void ofManySavesOfOneVersionAtOnceOneWins() throws Exception {
        for (int version = 0; version < 2; version++) {
            int at = version;
            AtomicInteger value = new AtomicInteger(100 * (version + 1));

            List<String> answers = together(8, () -> {
                int next = value.incrementAndGet();
                return codeOf(() -> settings.change(actor, List.of(change("pages", next, at))));
            });

            assertThat(answers).containsOnlyOnce("ok").filteredOn(answer -> !answer.equals("ok"))
                    .hasSize(7).containsOnly("request.stale_version");
            assertThat(item("pages").version()).isEqualTo(version + 1L);
            assertThat(entries()).isEqualTo(version + 1L);
        }
    }

    @Test
    void savesOfDifferentSettingsAtOnceBothSucceed() throws Exception {
        AtomicInteger next = new AtomicInteger();
        String[] names = {"pages", "limit_count", "upload_count", "storage"};

        List<String> answers = together(4, () -> {
            String name = names[next.getAndIncrement()];
            return codeOf(() -> settings.change(actor, List.of(change(name, 200L << 20 >> (name.equals("storage") ? 0 : 20),
                    0))));
        });

        assertThat(answers).containsOnly("ok");
        assertThat(entries()).isEqualTo(4);
    }

    @Test
    void ofTwoSavesValidAloneAndInvalidTogetherOneSucceeds() throws Exception {
        long mb = 1L << 20;
        List<Future<String>> saves = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            holding(TIERS, () -> {
                for (Change one : List.of(change("file_size", 400 * mb, 0), change("storage", 200 * mb, 0))) {
                    saves.add(pool.submit(() -> codeOf(() -> settings.change(actor, List.of(one)))));
                }
                awaitWaiting(TIERS, saves);
            });
            List<String> answers = new ArrayList<>();
            for (Future<String> save : saves) {
                answers.add(save.get(60, TimeUnit.SECONDS));
            }
            assertThat(answers).containsExactlyInAnyOrder("ok", "request.invalid");
        }
        assertThat(item("file_size").value()).isLessThanOrEqualTo(item("storage").value());
    }

    @Test
    void anActorBeingRemovedFromTheAllowlistSavesNothing() throws Exception {
        // F15: the administrator left after the removal has Google linked, else the removal is refused at once.
        UUID other = TestAccounts.google(accounts);
        created.add(other);
        TestAccounts.allowlist(accounts, other);
        // The removal stops at its audit entry, its transaction open and the tier changed in it.
        jdbc.sql("create function refuse_it() returns trigger language plpgsql as $$ begin"
                + " if new.action = 'account.allowlist_removed' then perform pg_advisory_xact_lock(" + PAUSE + ", 1); end if;"
                + " return new; end $$").update();
        jdbc.sql("create trigger refuse_it before insert on audit_entry for each row execute function refuse_it()")
                .update();
        List<Future<String>> removal = new ArrayList<>();
        List<Future<String>> save = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            holding(PAUSE, () -> {
                removal.add(pool.submit(() -> codeOf(() -> allowlist.remove(other, actor))));
                awaitWaiting(PAUSE, removal);
                save.add(pool.submit(() -> codeOf(() -> settings.change(actor, List.of(change("pages", 7, 0))))));
                awaitWaiting(TIERS, save);
            });
            assertThat(removal.getFirst().get(60, TimeUnit.SECONDS)).isEqualTo("ok");
            assertThat(save.getFirst().get(60, TimeUnit.SECONDS)).isEqualTo("request.not_found");
        }
        assertThat(jdbc.sql("select count(*) from setting").query(Long.class).single()).isZero();
    }

    /** Does the work in a transaction that holds this advisory lock until it ends. */
    private void holding(int space, Runnable work) {
        OwnerContext.runAs(actor, () -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
            jdbc.sql("select pg_advisory_xact_lock(?, 1)").param(space).query((rs, n) -> 1).list();
            work.run();
        }));
    }

    /** Until every one of them waits for the lock; one that ends first did not wait for it, and fails. */
    private void awaitWaiting(int space, List<Future<String>> threads) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        long waiting = 0;
        while (waiting < threads.size() && System.nanoTime() < deadline) {
            assertThat(threads).as("it did not wait for the lock").noneMatch(Future::isDone);
            waiting = jdbc.sql("select count(*) from pg_locks where locktype = 'advisory' and classid::bigint = ? and objid = 1"
                    + " and not granted").param(space).query(Long.class).single();
        }
        assertThat(waiting).isEqualTo(threads.size());
    }

    @Test
    void aFailedEntryRollsEveryChangeBack() {
        jdbc.sql("create function refuse_it() returns trigger language plpgsql as $$ begin"
                + " if new.details::text like '%questions%' then raise exception 'refused'; end if;"
                + " return new; end $$").update();
        jdbc.sql("create trigger refuse_it before insert on audit_entry for each row execute function refuse_it()")
                .update();

        assertThatThrownBy(() -> settings.change(actor, List.of(change("pages", 7, 0), change("questions", 7, 0))))
                .isInstanceOf(DataAccessException.class);

        assertThat(jdbc.sql("select count(*) from setting").query(Long.class).single()).isZero();
        assertThat(entries()).isZero();
    }

    @Test
    void anActorWhoLeftTheAllowlistChangesNothing() {
        UUID ordinary = account();

        assertThat(codeOf(() -> settings.change(ordinary, List.of(change("pages", 7, 0))))).isEqualTo("request.not_found");

        assertThat(jdbc.sql("select count(*) from setting").query(Long.class).single()).isZero();
    }

    @Test
    void theCeilingIsEmptiedAndItsRowStays() {
        save("spending_ceiling", 1250);
        settings.change(actor, List.of(new Change("spending_ceiling", null, 1)));

        assertThat(item("spending_ceiling")).isEqualTo(new Settings.Item("spending_ceiling", null, null, 2));
        assertThat(entries()).isEqualTo(2);
    }

    @Test
    void theTableRefusesWhatNoSettingCanBeAndAnUnreadableRowFailsTheRequest() {
        for (String row : List.of("('pages', -1, 1)", "('pages', null, 1)", "('pages', 1, 0)", "('Pages', 1, 1)")) {
            assertThatThrownBy(() -> jdbc.sql("insert into setting (name, value, version) values " + row).update())
                    .isInstanceOf(DataAccessException.class);
        }
        jdbc.sql("insert into setting (name, value, version) values ('storage', 0, 1)").update();
        UUID owner = account();

        assertThatThrownBy(() -> question(owner)).isInstanceOf(IllegalStateException.class)
                .isNotInstanceOf(ApiException.class);
        assertThatThrownBy(() -> OwnerContext.runAs(owner, () -> uploads.create(1, "livro.pdf")))
                .isInstanceOf(IllegalStateException.class).isNotInstanceOf(ApiException.class);
    }

    private void save(String name, long value) {
        settings.change(actor, List.of(change(name, value, item(name).version())));
    }

    private Settings.Item item(String name) {
        return settings.all().stream().filter(item -> item.name().equals(name)).findFirst().orElseThrow();
    }

    private static Change change(String name, long value, long version) {
        return new Change(name, BigInteger.valueOf(value), version);
    }

    private void question(UUID owner) {
        OwnerContext.runAs(owner, () -> new TransactionTemplate(transactions)
                .executeWithoutResult(status -> limits.countQuestion(owner)));
    }

    private long entries() {
        return jdbc.sql("select count(*) from audit_entry where action = 'setting.changed' and actor_id = ?").param(actor)
                .query(Long.class).single();
    }

    private UUID account() {
        UUID id = TestAccounts.ordinary(accounts);
        created.add(id);
        return id;
    }

    private static String codeOf(Runnable work) {
        ApiException refused = catchThrowableOfType(ApiException.class, work::run);
        return refused == null ? "ok" : refused.problem().code();
    }

    private static List<String> together(int threads, Callable<String> work) throws Exception {
        CountDownLatch go = new CountDownLatch(1);
        List<String> answers = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<Future<String>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    go.await();
                    return work.call();
                }));
            }
            go.countDown();
            for (Future<String> future : futures) {
                answers.add(future.get(60, TimeUnit.SECONDS));
            }
        }
        return answers;
    }
}
