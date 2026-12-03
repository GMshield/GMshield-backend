package io.github.gmshield.accounts.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.gmshield.accounts.data.AccountBlockRow;
import io.github.gmshield.accounts.data.AccountRow;
import io.github.gmshield.accounts.data.InMemoryAccountBlockStore;
import io.github.gmshield.accounts.data.InMemoryAccountStore;
import io.github.gmshield.audit.data.AuditRow;
import io.github.gmshield.audit.data.InMemoryAuditStore;
import io.github.gmshield.audit.service.TestAuditLogs;
import io.github.gmshield.jobs.data.MutableClock;
import io.github.gmshield.library.service.SystemDeletion;
import io.github.gmshield.shared.data.InMemoryTransactionManager;
import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.shared.service.OwnerContext;
import io.github.gmshield.vault.service.IntegrityException;
import io.github.gmshield.vault.service.TestVaults;
import io.github.gmshield.vault.service.Vault;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.transaction.PlatformTransactionManager;

/** Who an administrator may block, unblock and delete (Story 9.7): the rows of the I/O matrix. */
class AccountBlocksTest {

    private static final String NOT_ELIGIBLE = "request.account_not_eligible";
    private static final String NOT_FOUND = "request.not_found";
    private static final String ALLOWLISTED = "request.account_allowlisted";
    private static final String LAST = "request.last_administrator";

    /** When true, another change of the account always comes first. */
    private volatile boolean stale;
    private final InMemoryAccountStore store = new InMemoryAccountStore() {
        @Override
        public synchronized boolean updateState(AccountRow row, int expectedSealVersion) {
            return !stale && super.updateState(row, expectedSealVersion);
        }

        @Override
        public synchronized boolean updateDeleting(AccountRow row, int expectedSealVersion) {
            return !stale && super.updateDeleting(row, expectedSealVersion);
        }
    };
    private final Vault vault = TestVaults.vault();
    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-03T10:00:00Z"));
    private final InMemoryAuditStore auditRows = new InMemoryAuditStore();
    private final Accounts accounts = new Accounts(store, vault);
    private final Sessions sessions = mock(Sessions.class);
    private final SystemDeletion library = mock(SystemDeletion.class);
    private final DeletionLedger ledger = mock(DeletionLedger.class);
    private final StaticListableBeanFactory beans = beans();
    private final InMemoryAccountBlockStore blockRows = new InMemoryAccountBlockStore();
    private final AutomaticBlocks automatic = new AutomaticBlocks(blockRows, vault);
    private final AccountCounters counters = mock(AccountCounters.class);
    private final AccountBlocks blocks = new AccountBlocks(accounts, sessions,
            TestAuditLogs.over(auditRows, clock), automatic, countersProvider(),
            beans.getBeanProvider(PlatformTransactionManager.class), clockProvider());
    private final AccountDeletion deletion = new AccountDeletion(accounts, sessions,
            TestAuditLogs.over(auditRows, Clock.systemUTC()), library, ledger,
            beans.getBeanProvider(PlatformTransactionManager.class), beans.getBeanProvider(Clock.class));

    @Test
    void anActiveAccountIsBlockedAtTheNextSealVersionWithOneEntryAndItsSessionsEnd() {
        UUID actor = administrator();
        UUID account = account("active");
        int before = row(account).sealVersion();

        blocks.block(actor, account);
        blocks.block(actor, account);

        assertChanged(account, "blocked", before + 1);
        assertEntry("account.blocked", actor, account);
        verify(sessions, times(1)).endAll(account, "account_blocked");
    }

    @Test
    void aBlockedAccountIsUnblockedAtTheNextSealVersionWithOneEntryAndItsSessionsEnd() {
        UUID actor = administrator();
        UUID account = account("blocked");
        int before = row(account).sealVersion();

        blocks.unblock(actor, account);
        blocks.unblock(actor, account);

        assertChanged(account, "active", before + 1);
        assertEntry("account.unblocked", actor, account);
        // Before and after the commit, and not again for the one that was active.
        verify(sessions, times(2)).endAll(account, "account_unblocked");
    }

    @Test
    void anActiveUnconfirmedOrBlockedAccountIsDeletedAsTheTargetWithTheAdministratorAsTheActor() {
        UUID actor = administrator();
        for (String state : List.of("active", "unconfirmed", "blocked")) {
            auditRows.rows.clear();
            UUID account = account(state);
            int before = row(account).sealVersion();
            List<UUID> owners = new ArrayList<>();
            doAnswer(call -> {
                owners.add(OwnerContext.require());
                return null;
            }).when(library).deleteAccount();

            deletion.deleteBy(actor, account);
            deletion.deleteBy(actor, account);

            assertChanged(account, "deleting", before + 1);
            assertEntry("account.deletion_requested", actor, account);
            assertThat(owners).containsExactly(account);
            verify(ledger, times(1)).pending(eq(account), any());
            verify(ledger, times(1)).confirmed(eq(account), any());
            verify(sessions, times(1)).endAll(eq(account), any());
        }
    }

    @Test
    void anotherStateIsNotEligible() {
        UUID actor = administrator();
        for (String state : List.of("unconfirmed", "deleting")) {
            UUID account = account(state);
            assertUnchanged(NOT_ELIGIBLE, () -> blocks.block(actor, account));
            assertUnchanged(NOT_ELIGIBLE, () -> blocks.unblock(actor, account));
        }
    }

    @Test
    void anAllowlistedAccountIsNeitherBlockedNorDeletedWhateverItsState() {
        UUID actor = administrator();
        UUID active = administrator();
        UUID unconfirmed = administrator();
        sealedAs(unconfirmed, "unconfirmed", false);
        UUID blocked = administrator();
        sealedAs(blocked, "blocked", true);
        UUID deleting = administrator();
        TestAccounts.deleting(accounts, deleting);

        for (UUID account : List.of(actor, active, unconfirmed, deleting)) {
            assertUnchanged(ALLOWLISTED, () -> blocks.block(actor, account));
        }
        for (UUID account : List.of(actor, active, unconfirmed, blocked)) {
            assertUnchanged(ALLOWLISTED, () -> deletion.deleteBy(actor, account));
        }
        // Already so: nothing to refuse.
        Map<UUID, AccountRow> before = Map.copyOf(store.rows);
        blocks.block(actor, blocked);
        deletion.deleteBy(actor, deleting);
        assertThat(store.rows).isEqualTo(before);
        assertThat(auditRows.rows).isEmpty();
        // Unblocking is allowed, and it stays on the allowlist.
        blocks.unblock(actor, blocked);
        assertThat(accounts.byId(blocked).orElseThrow().administrator()).isTrue();
    }

    @Test
    void anActorWhoIsNoLongerAnAdministratorOrAnUnknownAccountIsNotFound() {
        UUID admin = administrator();
        UUID blockedAdmin = administrator();
        sealedAs(blockedAdmin, "blocked", true);
        UUID active = account("active");
        UUID blocked = account("blocked");

        for (UUID actor : List.of(active, blockedAdmin, UUID.randomUUID())) {
            assertUnchanged(NOT_FOUND, () -> blocks.block(actor, active));
            assertUnchanged(NOT_FOUND, () -> blocks.unblock(actor, blocked));
            assertUnchanged(NOT_FOUND, () -> deletion.deleteBy(actor, active));
        }
        UUID unknown = UUID.randomUUID();
        assertUnchanged(NOT_FOUND, () -> blocks.block(admin, unknown));
        assertUnchanged(NOT_FOUND, () -> blocks.unblock(admin, unknown));
        assertUnchanged(NOT_FOUND, () -> deletion.deleteBy(admin, unknown));
    }

    @Test
    void aStateEditedByHandIsAnIntegrityErrorAndChangesNothing() {
        UUID actor = administrator();
        UUID account = account("blocked");
        AccountRow row = row(account);
        store.put(row.withState("active", true, row.sealVersion(), row.seal()));
        Map<UUID, AccountRow> before = Map.copyOf(store.rows);

        for (Runnable change : changes(actor, account)) {
            assertThatThrownBy(change::run).isInstanceOf(IntegrityException.class);
        }

        assertThat(store.rows).isEqualTo(before);
        assertThat(auditRows.rows).isEmpty();
    }

    @Test
    void anAccountThatChangedMeanwhileStays() {
        UUID actor = administrator();
        UUID active = account("active");
        UUID blocked = account("blocked");
        stale = true;

        assertUnchanged(NOT_ELIGIBLE, () -> blocks.block(actor, active));
        assertUnchanged(NOT_ELIGIBLE, () -> blocks.unblock(actor, blocked));
        assertUnchanged(NOT_ELIGIBLE, () -> deletion.deleteBy(actor, active));
        verify(sessions, never()).endAll(any(), any());
    }

    @Test
    void aFailedEntryOrLedgerLeavesTheState() {
        UUID actor = administrator();
        UUID active = account("active");
        UUID blocked = account("blocked");
        Map<UUID, AccountRow> before = Map.copyOf(store.rows);
        auditRows.failing = true;
        for (Runnable change : List.<Runnable>of(() -> blocks.block(actor, active), () -> blocks.unblock(actor, blocked),
                () -> deletion.deleteBy(actor, active))) {
            assertThatThrownBy(change::run).isInstanceOf(IllegalStateException.class);
        }
        verify(ledger, never()).pending(any(), any());
        auditRows.failing = false;
        doThrow(new IllegalStateException("no disk")).when(ledger).pending(any(), any());
        assertThatThrownBy(() -> deletion.deleteBy(actor, active)).isInstanceOf(IllegalStateException.class);

        assertThat(store.rows).isEqualTo(before);
        verify(ledger, never()).confirmed(any(), any());
    }

    @Test
    void withoutRedisABlockAndADeletionStandAndAnUnblockDoesNot() {
        UUID actor = administrator();
        UUID toBlock = account("active");
        UUID toDelete = account("active");
        UUID toUnblock = account("blocked");
        AccountRow before = row(toUnblock);
        when(sessions.endAll(any(), any())).thenThrow(new IllegalStateException("no Redis"));

        assertThatCode(() -> blocks.block(actor, toBlock)).doesNotThrowAnyException();
        assertThatCode(() -> deletion.deleteBy(actor, toDelete)).doesNotThrowAnyException();
        // An active account refuses no session from before the block.
        assertThatThrownBy(() -> blocks.unblock(actor, toUnblock)).isInstanceOf(IllegalStateException.class);

        assertThat(row(toBlock).state()).isEqualTo("blocked");
        assertThat(row(toDelete).state()).isEqualTo("deleting");
        assertThat(row(toUnblock)).isEqualTo(before);
        verify(ledger).confirmed(eq(toDelete), any());
    }

    @Test
    void theLastAdministratorDoesNotDeleteTheirOwnAccount() {
        UUID actor = administrator();
        sealedAs(administrator(), "blocked", true);
        sealedAs(administrator(), "active", false);

        assertUnchanged(LAST, () -> deletion.delete(accounts.byId(actor).orElseThrow()));
        verify(ledger, never()).pending(any(), any());

        administrator();
        deletion.delete(accounts.byId(actor).orElseThrow());
        assertThat(row(actor).state()).isEqualTo("deleting");
        assertEntry("account.deletion_requested", actor, actor);
    }

    @Test
    void anOwnDeletionOfAnAccountThatChangedMeanwhileMustRenew() {
        UUID actor = administrator();
        Account before = accounts.byId(actor).orElseThrow();
        administrator();
        OwnerContext.runAs(actor, () -> accounts.removeFromAllowlist(actor, before.sealVersion()).orElseThrow());

        assertUnchanged("session.renewal_required", () -> deletion.delete(before));
    }

    @Test
    void ofTwoAdministratorsWhoDeleteTheirAccountsAtOnceOneRemains() throws Exception {
        UUID one = administrator();
        UUID other = administrator();
        List<String> refusals = new CopyOnWriteArrayList<>();
        CountDownLatch go = new CountDownLatch(1);
        List<Thread> threads = new ArrayList<>();
        for (UUID id : List.of(one, other)) {
            Account account = accounts.byId(id).orElseThrow();
            threads.add(Thread.ofPlatform().start(() -> {
                try {
                    go.await();
                    deletion.delete(account);
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                } catch (ApiException refused) {
                    refusals.add(refused.problem().code());
                }
            }));
        }
        go.countDown();
        for (Thread thread : threads) {
            thread.join();
        }

        assertThat(refusals).containsExactly(LAST);
        assertThat(accounts.allowlisted()).hasSize(1);
    }

    // --- automatic blocks (Story 9.8)

    private static final AutomaticBlock.Reason LIMITS = new AutomaticBlock.Reason("limit", 20, List.of(
            new AutomaticBlock.Event(Instant.parse("2026-12-03T09:00:00Z"), "questions"),
            new AutomaticBlock.Event(Instant.parse("2026-12-03T09:30:00Z"), "storage")));

    @Test
    void anAutomaticBlockChangesTheStateItsRowAndTheLogTogetherAndOnce() {
        UUID account = account("active");
        int before = row(account).sealVersion();

        blocks.blockAutomatically(account, LIMITS);
        blocks.blockAutomatically(account, LIMITS);

        assertChanged(account, "blocked", before + 1);
        assertThat(automatic.of(accounts.byId(account).orElseThrow())).contains(new AutomaticBlock("limit", 20,
                LIMITS.events(), clock.instant(), clock.instant().plus(Duration.ofHours(24))));
        assertThat(auditRows.rows).hasSize(1);
        AuditRow entry = auditRows.rows.getFirst();
        assertThat(entry.action()).isEqualTo("account.blocked_automatically");
        assertThat(entry.actorId()).isNull();
        assertThat(entry.details()).isEqualTo("{\"count\":20,\"endsAt\":" + clock.instant().plus(Duration.ofHours(24))
                .toEpochMilli() + ",\"event1\":" + LIMITS.events().getFirst().at().toEpochMilli() + ",\"event2\":"
                + LIMITS.events().getLast().at().toEpochMilli() + ",\"kind\":\"limit\",\"limit\":\"storage\",\"sealVersion\":"
                + (before + 1) + "}");
        verify(sessions, times(1)).endAll(account, "account_blocked");
    }

    @Test
    void tenEventsFitInTheLog() {
        UUID account = account("active");
        List<AutomaticBlock.Event> ten = java.util.stream.IntStream.range(0, 10)
                .mapToObj(n -> new AutomaticBlock.Event(clock.instant().plusSeconds(n), "pages")).toList();

        blocks.blockAutomatically(account, new AutomaticBlock.Reason("limit", 20, ten));

        assertThat(auditRows.rows.getFirst().details()).contains("\"event10\":");
        assertThat(automatic.of(accounts.byId(account).orElseThrow()).orElseThrow().events()).isEqualTo(ten);
    }

    @Test
    void onlyAnOrdinaryActiveAccountIsBlockedAutomatically() {
        List<UUID> others = List.of(administrator(), account("unconfirmed"), account("blocked"), account("deleting"),
                UUID.randomUUID());
        Map<UUID, AccountRow> before = Map.copyOf(store.rows);

        others.forEach(account -> blocks.blockAutomatically(account, LIMITS));

        assertThat(store.rows).isEqualTo(before);
        assertThat(blockRows.rows).isEmpty();
        assertThat(auditRows.rows).isEmpty();
    }

    @Test
    void aFailedEntryOrRowLeavesTheAccountActive() {
        UUID account = account("active");
        AccountRow before = row(account);
        auditRows.failing = true;
        assertThatThrownBy(() -> blocks.blockAutomatically(account, LIMITS)).isInstanceOf(IllegalStateException.class);
        auditRows.failing = false;
        blockRows.failing = true;
        assertThatThrownBy(() -> blocks.blockAutomatically(account, LIMITS)).isInstanceOf(IllegalStateException.class);

        assertThat(row(account)).isEqualTo(before);
        assertThat(blockRows.rows).isEmpty();
        assertThat(auditRows.rows).isEmpty();
        verify(sessions, never()).endAll(any(), any());
    }

    @Test
    void theBlockEndsAtItsEndAndNotBefore() {
        UUID account = automaticallyBlocked();
        clock.advance(Duration.ofHours(24).minusMillis(1));
        blocks.endDue();
        assertThat(blocks.current(accounts.byId(account).orElseThrow()).state()).isEqualTo("blocked");

        clock.advance(Duration.ofMillis(1));
        Account after = blocks.current(accounts.byId(account).orElseThrow());

        assertThat(after.active()).isTrue();
        assertThat(after).isEqualTo(accounts.byId(account).orElseThrow());
        assertEntry("account.block_ended", null, account);
        assertThat(blockRows.rows).isEmpty();
        verify(counters).clear(account);
        verify(sessions).endAll(account, "account_block_ended");
        blocks.endDue();
        assertThat(auditRows.rows).hasSize(1);
    }

    @Test
    void theSweepEndsEveryDueBlockAlsoWhenOneFails() {
        UUID one = automaticallyBlocked();
        UUID failing = automaticallyBlocked();
        UUID other = automaticallyBlocked();
        when(sessions.endAll(eq(failing), any())).thenThrow(new IllegalStateException("no Redis"));
        clock.advance(Duration.ofHours(24));

        blocks.endDue();

        assertThat(row(one).state()).isEqualTo("active");
        assertThat(row(other).state()).isEqualTo("active");
        assertThat(row(failing).state()).isEqualTo("blocked");
        assertThat(blockRows.rows).containsOnlyKeys(failing);
    }

    @Test
    void anEditedOrDeletedRowNeverEndsTheBlock() {
        UUID edited = automaticallyBlocked();
        UUID deleted = automaticallyBlocked();
        AccountBlockRow row = blockRows.rows.get(edited);
        blockRows.rows.put(edited, new AccountBlockRow(edited, row.kind(), row.count(), row.events(), row.startedAt(),
                clock.instant().minusSeconds(1), row.sealVersion(), row.seal()));
        blockRows.rows.remove(deleted);
        clock.advance(Duration.ofDays(2));
        blocks.endDue();

        for (UUID account : List.of(edited, deleted)) {
            Account found = accounts.byId(account).orElseThrow();
            assertThat(blocks.current(found).state()).isEqualTo("blocked");
            assertThat(blocks.endOf(found)).isEmpty();
        }
    }

    @Test
    void aRowLeftFromAnOlderBlockEndsNoLaterOne() {
        UUID actor = administrator();
        UUID account = automaticallyBlocked();
        AccountBlockRow left = blockRows.rows.get(account);
        blocks.unblock(actor, account);
        blocks.block(actor, account);
        blockRows.rows.put(account, left);
        clock.advance(Duration.ofDays(2));

        blocks.endDue();

        Account found = accounts.byId(account).orElseThrow();
        assertThat(blocks.current(found).state()).isEqualTo("blocked");
        assertThat(blocks.endOf(found)).isEmpty();
    }

    @Test
    void liftingAnAutomaticBlockRemovesItsRowAndStartsTheCountersAgain() {
        UUID actor = administrator();
        UUID account = automaticallyBlocked();

        blocks.unblock(actor, account);

        assertThat(row(account).state()).isEqualTo("active");
        assertThat(blockRows.rows).isEmpty();
        verify(counters).clear(account);
    }

    @Test
    void aKeptBlockHasNoEndAndIsAuditedOnce() {
        UUID actor = administrator();
        UUID account = automaticallyBlocked();
        int before = row(account).sealVersion();

        blocks.keep(actor, account);
        blocks.keep(actor, account);

        assertChanged(account, "blocked", before + 1);
        assertEntry("account.block_kept", actor, account);
        assertThat(blockRows.rows).isEmpty();
        clock.advance(Duration.ofDays(2));
        blocks.endDue();
        assertThat(blocks.current(accounts.byId(account).orElseThrow()).state()).isEqualTo("blocked");
    }

    @Test
    void blockingAnAutomaticallyBlockedAccountKeepsItOnce() {
        UUID actor = administrator();
        UUID account = automaticallyBlocked();
        int before = row(account).sealVersion();

        blocks.block(actor, account);
        blocks.block(actor, account);

        assertChanged(account, "blocked", before + 1);
        assertEntry("account.block_kept", actor, account);
        assertThat(blockRows.rows).isEmpty();
        clock.advance(Duration.ofDays(2));
        blocks.endDue();
        assertThat(row(account).state()).isEqualTo("blocked");
    }

    @Test
    void onlyABlockedAccountIsKept() {
        UUID actor = administrator();
        for (String state : List.of("active", "unconfirmed", "deleting")) {
            UUID account = account(state);
            assertUnchanged(NOT_ELIGIBLE, () -> blocks.keep(actor, account));
        }
        UUID account = automaticallyBlocked();
        assertUnchanged(NOT_FOUND, () -> blocks.keep(account, account));
        assertUnchanged(NOT_FOUND, () -> blocks.keep(actor, UUID.randomUUID()));
        assertUnchanged(ALLOWLISTED, () -> blocks.keep(actor, actor));
        stale = true;
        assertUnchanged(NOT_ELIGIBLE, () -> blocks.keep(actor, account));
        stale = false;
        auditRows.failing = true;
        Map<UUID, AccountRow> before = Map.copyOf(store.rows);
        assertThatThrownBy(() -> blocks.keep(actor, account)).isInstanceOf(IllegalStateException.class);
        assertThat(store.rows).isEqualTo(before);
        assertThat(blockRows.rows).containsOnlyKeys(account);
        auditRows.failing = false;
        clock.advance(Duration.ofDays(1));
        blocks.endDue();
        assertUnchanged(NOT_ELIGIBLE, () -> blocks.keep(actor, account));
    }

    private UUID automaticallyBlocked() {
        UUID account = account("active");
        blocks.blockAutomatically(account, LIMITS);
        auditRows.rows.clear();
        org.mockito.Mockito.clearInvocations(sessions);
        return account;
    }

    private ObjectProvider<AccountCounters> countersProvider() {
        StaticListableBeanFactory own = new StaticListableBeanFactory();
        own.addBean("counters", counters);
        return own.getBeanProvider(AccountCounters.class);
    }

    private ObjectProvider<Clock> clockProvider() {
        StaticListableBeanFactory own = new StaticListableBeanFactory();
        own.addBean("clock", clock);
        return own.getBeanProvider(Clock.class);
    }

    // --- helpers

    private static StaticListableBeanFactory beans() {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("transactions", new InMemoryTransactionManager());
        return beans;
    }

    private List<Runnable> changes(UUID actor, UUID account) {
        return List.of(() -> blocks.block(actor, account), () -> blocks.unblock(actor, account),
                () -> deletion.deleteBy(actor, account));
    }

    private UUID administrator() {
        UUID id = TestAccounts.ordinary(accounts);
        TestAccounts.allowlist(accounts, id);
        return id;
    }

    private UUID account(String state) {
        UUID id = TestAccounts.ordinary(accounts);
        if (state.equals("deleting")) {
            TestAccounts.deleting(accounts, id);
        } else {
            sealedAs(id, state, !state.equals("unconfirmed"));
        }
        return id;
    }

    private void assertChanged(UUID id, String state, int sealVersion) {
        Account after = accounts.byId(id).orElseThrow();
        assertThat(after.state()).isEqualTo(state);
        assertThat(after.sealVersion()).isEqualTo(sealVersion);
    }

    private void assertEntry(String action, UUID actor, UUID account) {
        assertThat(auditRows.rows).hasSize(1);
        AuditRow entry = auditRows.rows.getFirst();
        assertThat(entry.action()).isEqualTo(action);
        assertThat(entry.actorId()).isEqualTo(actor);
        assertThat(entry.accountId()).isEqualTo(account);
        assertThat(entry.details()).isEqualTo("{\"sealVersion\":" + row(account).sealVersion() + "}");
    }

    private void assertUnchanged(String code, Runnable change) {
        Map<UUID, AccountRow> before = Map.copyOf(store.rows);
        List<AuditRow> entries = List.copyOf(auditRows.rows);
        assertThatThrownBy(change::run).isInstanceOfSatisfying(ApiException.class,
                refused -> assertThat(refused.problem().code()).isEqualTo(code));
        assertThat(store.rows).isEqualTo(before);
        assertThat(auditRows.rows).isEqualTo(entries);
    }

    private AccountRow row(UUID id) {
        return store.findById(id).orElseThrow();
    }

    /** The account in another state, sealed as accounts would. */
    private void sealedAs(UUID id, String state, boolean confirmed) {
        AccountRow row = row(id);
        store.put(row.withState(state, confirmed, row.sealVersion(), vault.seal(Accounts.ENTITY, id,
                Accounts.sealed(row.tier(), state, row.googleIdFingerprint(), row.usernameFingerprint(),
                        row.emailFingerprint(), confirmed, row.sealVersion(), row.passwordHash()))));
    }
}
