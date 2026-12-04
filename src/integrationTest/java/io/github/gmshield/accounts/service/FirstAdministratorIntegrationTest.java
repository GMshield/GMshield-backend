package io.github.gmshield.accounts.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.github.gmshield.administration.service.AuditReads;
import io.github.gmshield.audit.service.AuditLog;
import io.github.gmshield.library.service.Language;
import io.github.gmshield.shared.service.ApiException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * The first administrator on PostgreSQL and Redis (Story 9.1, test mode): the confirmation of its address grants it in
 * one transaction with its entry, and of starts at the same time, for two addresses, one grants once. In the same
 * context, the allowlist under its lock (Story 9.6): two removals at once, and a change whose entry fails.
 */
@SpringBootTest(properties = {"GMSHIELD_MODE=test", "gmshield.jobs.sweep.enabled=false",
    "gmshield.materials.index-count.enabled=false"})
@ActiveProfiles("test-mode")
class FirstAdministratorIntegrationTest {

    /** A low-entropy phrase, so Gitleaks reads no secret. */
    private static final String PHRASE = "aaaa bbbb cccc";
    private static final Pattern LINK = Pattern.compile("/confirm\\?token=([A-Za-z0-9_-]{43})");

    @Autowired
    private SignUp signUp;
    @Autowired
    private Sessions sessions;
    @Autowired
    private Accounts accounts;
    @Autowired
    private Allowlist allowlist;
    @Autowired
    private AccountBlocks blocks;
    @Autowired
    private AccountDeletion accountDeletion;
    @Autowired
    private AuditLog audit;
    @Autowired
    private AuditReads reads;
    @Autowired
    private MailStandIn outbox;
    @Autowired
    private AutomaticBlocks automatic;
    @Autowired
    private ObjectProvider<AccountCounters> counters;
    @Autowired
    private ObjectProvider<Clock> clock;
    @Autowired
    private ObjectProvider<PlatformTransactionManager> transactions;
    @Autowired
    private JdbcClient jdbc;

    @BeforeEach
    void nobodyIsAnAdministrator() {
        jdbc.sql("delete from account where tier = 'allowlisted'").update();
    }

    @Test
    void theGrantIsOneChangeWithItsEntryAndASecondStartAddsNothing() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        Account account = confirmed("adm_" + suffix);
        String address = "ADM_" + suffix + "@Example.test";

        first(address).grantAtStart();
        first(address).grantAtStart();

        Account after = accounts.byId(account.id()).orElseThrow();
        assertThat(after.administrator()).isTrue();
        assertThat(after.sealVersion()).isEqualTo(account.sealVersion() + 1);
        AuditReads.Page page = reads.page("account.allowlisted", "ADM_" + suffix, 0, 50);
        assertThat(page.total()).isOne();
        assertThat(page.items().getFirst().accountUsername()).isEqualTo("adm_" + suffix);
        assertThat(page.items().getFirst().actorUsername()).isNull();
        assertThat(page.items().getFirst().entry().details()).isEqualTo(java.util.Map.of("source", "installation"));
    }

    @Test
    void startsAtTheSameTimeGrantOnce() throws Exception {
        List<String> names = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            names.add("two_" + UUID.randomUUID().toString().substring(0, 8));
            confirmed(names.get(i));
        }
        long before = audit.page("account.allowlisted", null, 0, 1).total();
        CountDownLatch go = new CountDownLatch(1);
        List<Thread> starts = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            FirstAdministrator start = first(names.get(i % 2) + "@example.test");
            starts.add(Thread.ofPlatform().start(() -> {
                try {
                    go.await();
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                }
                start.grantAtStart();
            }));
        }
        go.countDown();
        for (Thread start : starts) {
            start.join();
        }

        assertThat(accounts.allowlisted()).hasSize(1);
        assertThat(audit.page("account.allowlisted", null, 0, 1).total()).isEqualTo(before + 1);
    }

    @Test
    void ofTwoAdministratorsWhoRemoveEachOtherAtOnceOneRemains() throws Exception {
        UUID one = administrator();
        UUID other = administrator();
        List<String> refusals = new CopyOnWriteArrayList<>();
        CountDownLatch go = new CountDownLatch(1);
        List<Thread> removals = List.of(removal(one, other, go, refusals), removal(other, one, go, refusals));
        go.countDown();
        for (Thread removal : removals) {
            removal.join();
        }

        assertThat(refusals).containsExactly("request.not_found");
        assertThat(accounts.allowlisted()).singleElement().satisfies(left -> {
            UUID removed = left.id().equals(one) ? other : one;
            assertThat(accounts.byId(removed).orElseThrow().tier()).isEqualTo("ordinary");
            assertThat(audit.page("account.allowlist_removed", removed, 0, 5).entries()).singleElement()
                    .satisfies(entry -> assertThat(entry.actorId()).isEqualTo(left.id()));
        });
    }

    @Test
    void anAllowlistChangeWhoseEntryFailsIsRolledBack() {
        UUID actor = administrator();
        UUID allowlisted = administrator();
        UUID ordinary = TestAccounts.ordinary(accounts);
        Account allowlistedBefore = accounts.byId(allowlisted).orElseThrow();
        Account ordinaryBefore = accounts.byId(ordinary).orElseThrow();
        AuditLog failing = mock(AuditLog.class);
        when(failing.appendBy(any(), any(), any(), any())).thenThrow(new IllegalStateException("no entry"));
        Allowlist broken = new Allowlist(accounts, failing, transactions);

        assertThatThrownBy(() -> broken.add(actor, ordinary)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> broken.remove(actor, allowlisted)).isInstanceOf(IllegalStateException.class);

        assertThat(accounts.byId(ordinary)).contains(ordinaryBefore);
        assertThat(accounts.byId(allowlisted)).contains(allowlistedBefore);
    }

    @Test
    void aBlockOrAnUnblockWhoseEntryFailsIsRolledBackAndOneThatWorksIsStored() {
        UUID actor = administrator();
        UUID active = TestAccounts.ordinary(accounts);
        UUID blocked = TestAccounts.ordinary(accounts);
        blocks.block(actor, blocked);
        Account activeBefore = accounts.byId(active).orElseThrow();
        Account blockedBefore = accounts.byId(blocked).orElseThrow();
        assertThat(blockedBefore.state()).isEqualTo("blocked");
        AuditLog failing = mock(AuditLog.class);
        when(failing.appendBy(any(), any(), any(), any())).thenThrow(new IllegalStateException("no entry"));
        AccountBlocks broken = new AccountBlocks(accounts, sessions, failing, automatic, counters, transactions, clock);

        assertThatThrownBy(() -> broken.block(actor, active)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> broken.unblock(actor, blocked)).isInstanceOf(IllegalStateException.class);

        assertThat(accounts.byId(active)).contains(activeBefore);
        assertThat(accounts.byId(blocked)).contains(blockedBefore);
        blocks.unblock(actor, blocked);
        assertThat(accounts.byId(blocked).orElseThrow().active()).isTrue();
        assertThat(audit.page("account.unblocked", blocked, 0, 5).entries()).singleElement()
                .satisfies(entry -> assertThat(entry.actorId()).isEqualTo(actor));
    }

    @Test
    void aDueBlockEndsOnceByTheSweepAndKeepingItAtTheSameTimeLeavesOneState() throws Exception {
        UUID actor = administrator();
        AccountBlocks yesterday = new AccountBlocks(accounts, sessions, audit, automatic, counters, transactions,
                new StaticListableBeanFactory(java.util.Map.of("clock",
                        Clock.offset(Clock.systemUTC(), Duration.ofHours(-25)))).getBeanProvider(Clock.class));
        AutomaticBlock.Reason reason = new AutomaticBlock.Reason("rate", 10, List.of());
        UUID due = TestAccounts.ordinary(accounts);
        yesterday.blockAutomatically(due, reason);
        UUID running = TestAccounts.ordinary(accounts);
        blocks.blockAutomatically(running, reason);
        together(6, blocks::endDue);
        assertThat(accounts.byId(due).orElseThrow().active()).isTrue();
        assertThat(audit.page("account.block_ended", due, 0, 5).entries()).hasSize(1);
        assertThat(accounts.byId(running).orElseThrow().state()).isEqualTo("blocked");

        for (int round = 0; round < 10; round++) {
            UUID both = TestAccounts.ordinary(accounts);
            yesterday.blockAutomatically(both, reason);
            List<String> refusals = new CopyOnWriteArrayList<>();
            CountDownLatch go = new CountDownLatch(1);
            Thread keep = Thread.ofVirtual().start(() -> {
                await(go);
                try {
                    blocks.keep(actor, both);
                } catch (ApiException refused) {
                    refusals.add(refused.problem().code());
                }
            });
            Thread end = Thread.ofVirtual().start(() -> {
                await(go);
                blocks.endDue();
            });
            go.countDown();
            keep.join();
            end.join();

            boolean active = accounts.byId(both).orElseThrow().active();
            assertThat(refusals).isEqualTo(active ? List.of("request.account_not_eligible") : List.of());
            assertThat(audit.page("account.block_ended", both, 0, 5).entries()).hasSize(active ? 1 : 0);
            assertThat(audit.page("account.block_kept", both, 0, 5).entries()).hasSize(active ? 0 : 1);
            assertThat(jdbc.sql("select count(*) from account_block where account_id = ?").param(both).query(Long.class)
                    .single()).isZero();
        }
    }

    private static void together(int threads, Runnable work) throws InterruptedException {
        CountDownLatch go = new CountDownLatch(1);
        List<Thread> started = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            started.add(Thread.ofVirtual().start(() -> {
                await(go);
                work.run();
            }));
        }
        go.countDown();
        for (Thread thread : started) {
            thread.join();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void ofTwoAdministratorsWhoDeleteTheirAccountsAtOnceOneRemains() throws Exception {
        List<String> refusals = new CopyOnWriteArrayList<>();
        CountDownLatch go = new CountDownLatch(1);
        List<Thread> deletions = new ArrayList<>();
        for (UUID id : List.of(administrator(), administrator())) {
            Account account = accounts.byId(id).orElseThrow();
            deletions.add(Thread.ofPlatform().start(() -> {
                try {
                    go.await();
                    accountDeletion.delete(account);
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                } catch (ApiException refused) {
                    refusals.add(refused.problem().code());
                }
            }));
        }
        go.countDown();
        for (Thread deletion : deletions) {
            deletion.join();
        }

        assertThat(refusals).containsExactly("request.last_administrator");
        assertThat(accounts.allowlisted()).hasSize(1);
    }

    private UUID administrator() {
        UUID id = TestAccounts.ordinary(accounts);
        TestAccounts.allowlist(accounts, id);
        return id;
    }

    private Thread removal(UUID actor, UUID account, CountDownLatch go, List<String> refusals) {
        return Thread.ofPlatform().start(() -> {
            try {
                go.await();
                allowlist.remove(actor, account);
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            } catch (ApiException refused) {
                refusals.add(refused.problem().code());
            }
        });
    }

    private FirstAdministrator first(String address) {
        return new FirstAdministrator(address, accounts, audit, transactions);
    }

    private Account confirmed(String username) {
        String email = username + "@example.test";
        signUp.signUp(username, email, PHRASE, true, SignIn.TERMS_VERSION, Language.PT_BR, null);
        Matcher link = LINK.matcher(outbox.latest(email).orElseThrow().text());
        assertThat(link.find()).isTrue();
        return sessions.account(signUp.confirm(link.group(1), PHRASE).token());
    }
}
