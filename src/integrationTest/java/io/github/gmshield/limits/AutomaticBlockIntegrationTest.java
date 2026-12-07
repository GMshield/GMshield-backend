package io.github.gmshield.limits;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.gmshield.accounts.service.AccountBlocks;
import io.github.gmshield.accounts.service.Accounts;
import io.github.gmshield.accounts.service.AutomaticBlock;
import io.github.gmshield.accounts.service.TestAccounts;
import io.github.gmshield.limits.data.AbuseEventStore;
import io.github.gmshield.limits.data.AbuseEventStore.Kind;
import io.github.gmshield.limits.service.AbuseEvents;
import io.github.gmshield.materials.service.Uploads;
import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.shared.service.Ids;
import io.github.gmshield.shared.service.OwnerContext;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Story 9.8 on PostgreSQL and Redis (test mode, with low thresholds): counting, one block, rollback and edited rows. */
@SpringBootTest(properties = {"GMSHIELD_MODE=test", "gmshield.jobs.sweep.enabled=false",
    "gmshield.materials.upload-sweep.enabled=false", "gmshield.materials.version-removal-sweep.enabled=false",
    "gmshield.library.deletion-sweep.enabled=false", "gmshield.exports.sweep.enabled=false",
    "gmshield.materials.index-retry-sweep.enabled=false",
    "gmshield.materials.index-count.enabled=false", "gmshield.accounts.block-sweep.enabled=false",
    "gmshield.automatic-blocks.limit-count=3", "gmshield.automatic-blocks.upload-count=3",
    "gmshield.files.dir=${java.io.tmpdir}/gmshield-blocks-it"})
@ActiveProfiles("test-mode")
class AutomaticBlockIntegrationTest {

    private static final long MB = 1024L * 1024;
    private static final AutomaticBlock.Reason REASON = new AutomaticBlock.Reason("limit", 3,
            List.of(new AutomaticBlock.Event(Instant.parse("2026-12-03T09:00:00Z"), "storage")));

    @Autowired
    private Accounts accounts;
    @Autowired
    private AccountBlocks blocks;
    @Autowired
    private AbuseEvents events;
    @Autowired
    private AbuseEventStore store;
    @Autowired
    private Uploads uploads;
    @Autowired
    private PlatformTransactionManager transactions;
    @Autowired
    private JdbcClient jdbc;

    private final List<UUID> created = new ArrayList<>();

    @AfterEach
    void removeTheAccounts() {
        jdbc.sql("drop trigger if exists refuse_it on audit_entry").update();
        jdbc.sql("drop function if exists refuse_it()").update();
        created.forEach(id -> jdbc.sql("delete from account where id = ?").param(id).update());
    }

    @Test
    void aLimitRefusedInARolledBackTransactionCountsAndTheThresholdBlocks() {
        UUID owner = account();
        for (int attempt = 0; attempt < 3; attempt++) {
            assertThat(state(owner)).isEqualTo("active");
            assertThatThrownBy(() -> as(owner, () -> uploads.create(101 * MB, "grande.pdf")))
                    .isInstanceOfSatisfying(ApiException.class,
                            refused -> assertThat(refused.problem().code()).isEqualTo("limit.file_size"));
        }

        assertThat(state(owner)).isEqualTo("blocked");
        Map<String, Object> row = jdbc.sql("select * from account_block where account_id = ?").param(owner).query()
                .singleRow();
        assertThat(row.get("kind")).isEqualTo("limit");
        assertThat(row.get("event_count")).isEqualTo(3L);
        assertThat(row.get("events").toString()).matches("(\\d+:file_size,){2}\\d+:file_size");
        assertThat(jdbc.sql("select ends_at - started_at = interval '24 hours' from account_block where account_id = ?")
                .param(owner).query(Boolean.class).single()).isTrue();
        assertThat(entries(owner)).containsExactly("account.blocked_automatically");
    }

    @Test
    void whatIsCountedInACommittedTransactionBlocksAfterIt() {
        UUID owner = account();
        TransactionTemplate template = new TransactionTemplate(transactions);
        for (int file = 0; file < 3; file++) {
            OwnerContext.runAs(owner, () -> template.executeWithoutResult(status -> {
                events.fileRejected(owner, Ids.newId());
                jdbc.sql("update account set updated_at = now() where id = ?").param(owner).update();
            }));
        }

        assertThat(state(owner)).isEqualTo("blocked");
        assertThat(entries(owner)).containsExactly("account.blocked_automatically");
    }

    @Test
    void manyEventsAtOnceMakeOneBlock() throws Exception {
        UUID owner = account();

        together(24, () -> {
            try {
                as(owner, () -> uploads.create(101 * MB, "grande.pdf"));
            } catch (ApiException refused) {
                return refused.problem().code();
            }
            return "ok";
        });
        together(6, () -> {
            blocks.blockAutomatically(owner, REASON);
            return "done";
        });

        assertThat(state(owner)).isEqualTo("blocked");
        assertThat(entries(owner)).containsExactly("account.blocked_automatically");
        assertThat(version(owner)).isEqualTo(3);
    }

    @Test
    void aFailedEntryRollsTheBlockBackAndTheRequestKeepsItsAnswer() {
        UUID owner = account();
        jdbc.sql("create function refuse_it() returns trigger language plpgsql as $$ begin"
                + " if new.action = 'account.blocked_automatically' then raise exception 'refused'; end if;"
                + " return new; end $$").update();
        jdbc.sql("create trigger refuse_it before insert on audit_entry for each row execute function refuse_it()")
                .update();

        for (int attempt = 0; attempt < 4; attempt++) {
            assertThatThrownBy(() -> as(owner, () -> uploads.create(101 * MB, "grande.pdf")))
                    .isInstanceOf(ApiException.class);
        }

        assertThat(state(owner)).isEqualTo("active");
        assertThat(version(owner)).isEqualTo(2);
        assertThat(jdbc.sql("select count(*) from account_block where account_id = ?").param(owner).query(Long.class)
                .single()).isZero();
    }

    @Test
    void theSweepEndsNoBlockWhoseEndWasEdited() {
        UUID edited = account();
        blocks.blockAutomatically(edited, REASON);
        jdbc.sql("update account_block set ends_at = now() - interval '1 hour' where account_id = ?").param(edited)
                .update();

        blocks.endDue();

        assertThat(state(edited)).isEqualTo("blocked");
        assertThat(entries(edited)).containsExactly("account.blocked_automatically");
    }

    @Test
    void liftingStartsTheCountersAgainInRedis() {
        UUID actor = account();
        TestAccounts.allowlist(accounts, actor);
        UUID owner = account();
        for (int file = 0; file < 3; file++) {
            events.fileRejected(owner, Ids.newId());
        }
        assertThat(state(owner)).isEqualTo("blocked");

        blocks.unblock(actor, owner);
        events.fileRejected(owner, Ids.newId());

        assertThat(state(owner)).isEqualTo("active");
        Instant now = Instant.now();
        assertThat(count(owner, "outro", now).total()).isEqualTo(2);
    }

    @Test
    void theScriptCountsASubjectOnceForgetsOldEventsAndGivesTheLast() {
        UUID owner = account();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        for (int event = 0; event < 5; event++) {
            assertThat(store.count(Kind.LIMIT, owner, "s" + event, event == 4 ? null : "pages",
                    now.plusSeconds(event), Duration.ofMinutes(1), 2).added()).isTrue();
        }
        AbuseEventStore.Count again = store.count(Kind.LIMIT, owner, "s4", "storage", now.plusSeconds(6),
                Duration.ofMinutes(1), 2);

        assertThat(again).isEqualTo(new AbuseEventStore.Count(false, 5, List.of(
                new AbuseEventStore.Event(now.plusSeconds(3), "pages"), new AbuseEventStore.Event(now.plusSeconds(4), null))));
        assertThat(store.counted(Kind.LIMIT, owner, "s4")).isTrue();
        assertThat(store.counted(Kind.UPLOAD, owner, "s4")).isFalse();
        // At s2's end of the window, s0 to s2 are old.
        assertThat(count(owner, "novo", now.plusSeconds(62)).total()).isEqualTo(3);
        store.clear(owner);
        assertThat(store.counted(Kind.LIMIT, owner, "s4")).isFalse();
    }

    @Test
    void theRowGoesWithItsAccount() {
        UUID owner = account();
        blocks.blockAutomatically(owner, REASON);

        jdbc.sql("delete from account where id = ?").param(owner).update();

        assertThat(jdbc.sql("select count(*) from account_block where account_id = ?").param(owner).query(Long.class)
                .single()).isZero();
    }

    private AbuseEventStore.Count count(UUID owner, String subject, Instant now) {
        return store.count(Kind.valueOf(subject.equals("outro") ? "UPLOAD" : "LIMIT"), owner, subject, null, now,
                subject.equals("outro") ? Duration.ofHours(24) : Duration.ofMinutes(1), 10);
    }

    private UUID account() {
        UUID id = TestAccounts.ordinary(accounts);
        created.add(id);
        return id;
    }

    private String state(UUID id) {
        return accounts.byId(id).orElseThrow().state();
    }

    private int version(UUID id) {
        return accounts.byId(id).orElseThrow().sealVersion();
    }

    private List<String> entries(UUID id) {
        return jdbc.sql("select action from audit_entry where account_id = ? and action like 'account.block%'").param(id)
                .query(String.class).list();
    }

    private static <T> T as(UUID owner, Callable<T> work) {
        return OwnerContext.callAs(owner, () -> {
            try {
                return work.call();
            } catch (RuntimeException refused) {
                throw refused;
            } catch (Exception failed) {
                throw new IllegalStateException(failed);
            }
        });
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
