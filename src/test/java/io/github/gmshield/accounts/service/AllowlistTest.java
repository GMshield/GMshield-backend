package io.github.gmshield.accounts.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.gmshield.accounts.data.AccountRow;
import io.github.gmshield.accounts.data.InMemoryAccountStore;
import io.github.gmshield.audit.data.AuditRow;
import io.github.gmshield.audit.data.InMemoryAuditStore;
import io.github.gmshield.audit.service.TestAuditLogs;
import io.github.gmshield.shared.data.InMemoryTransactionManager;
import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.vault.service.IntegrityException;
import io.github.gmshield.vault.service.TestVaults;
import io.github.gmshield.vault.service.Vault;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.transaction.PlatformTransactionManager;

/** Who goes on and off the allowlist, and who does not (Story 9.6): the rows of the I/O matrix. */
class AllowlistTest {

    private static final String LAST = "request.last_administrator";
    private static final String NOT_ELIGIBLE = "request.account_not_eligible";
    private static final String NOT_FOUND = "request.not_found";

    /** When true, another change of the account always comes first. */
    private volatile boolean stale;
    private final InMemoryAccountStore store = new InMemoryAccountStore() {
        @Override
        public synchronized boolean updateTier(AccountRow row, int expectedSealVersion) {
            return !stale && super.updateTier(row, expectedSealVersion);
        }
    };
    private final Vault vault = TestVaults.vault();
    private final InMemoryAuditStore auditRows = new InMemoryAuditStore();
    private final Accounts accounts = new Accounts(store, vault);
    private final Allowlist allowlist = allowlist();

    @Test
    void anActiveConfirmedAccountIsAddedAtTheNextSealVersionWithOneEntry() {
        UUID actor = administrator();
        UUID account = TestAccounts.ordinary(accounts);
        int before = sealVersion(account);

        allowlist.add(actor, account);

        assertThat(accounts.byId(account).orElseThrow().administrator()).isTrue();
        assertThat(sealVersion(account)).isEqualTo(before + 1);
        assertEntry("account.allowlisted", actor, account);
    }

    @Test
    void anAllowlistedAccountIsRemovedAtTheNextSealVersionWithOneEntry() {
        UUID actor = administrator();
        UUID account = administrator();
        int before = sealVersion(account);

        allowlist.remove(actor, account);

        assertThat(accounts.byId(account).orElseThrow().tier()).isEqualTo("ordinary");
        assertThat(sealVersion(account)).isEqualTo(before + 1);
        assertEntry("account.allowlist_removed", actor, account);
    }

    @Test
    void anAdministratorRemovesThemselvesWhileAnotherExists() {
        UUID actor = administrator();
        administrator();

        allowlist.remove(actor, actor);

        assertThat(accounts.byId(actor).orElseThrow().administrator()).isFalse();
        assertEntry("account.allowlist_removed", actor, actor);
    }

    @Test
    void theOnlyAdministratorStays() {
        UUID actor = administrator();

        assertUnchanged(LAST, actor, () -> allowlist.remove(actor, actor));
    }

    @Test
    void anAdministratorWithoutGoogleDoesNotCountAsAnotherAdministrator() {
        UUID actor = administrator();
        UUID withoutGoogle = TestAccounts.ordinary(accounts);
        TestAccounts.allowlist(accounts, withoutGoogle);

        // F15: it cannot administer, so the last one who can stays.
        assertUnchanged(LAST, actor, () -> allowlist.remove(actor, actor));
        UUID withGoogle = administrator();
        allowlist.remove(actor, actor);
        assertThat(accounts.byId(actor).orElseThrow().administrator()).isFalse();
        assertThat(accounts.byId(withGoogle).orElseThrow().administrator()).isTrue();
    }

    @Test
    void blockedUnconfirmedDeletingAndUnreadableAccountsDoNotCountAsAdministrators() {
        UUID actor = administrator();
        sealedAs(administrator(), "blocked", true);
        sealedAs(administrator(), "active", false);
        UUID deleting = administrator();
        TestAccounts.deleting(accounts, deleting);
        editedByHand(TestAccounts.ordinary(accounts), "allowlisted");

        assertUnchanged(LAST, actor, () -> allowlist.remove(actor, actor));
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

        assertThat(refusals).containsExactly(NOT_FOUND);
        assertThat(accounts.allowlisted()).hasSize(1);
        assertThat(auditRows.rows).hasSize(1);
    }

    @Test
    void anActorWhoIsNoLongerAnAdministratorChangesNothing() {
        administrator();
        UUID actor = TestAccounts.ordinary(accounts);
        UUID blocked = administrator();
        sealedAs(blocked, "blocked", true);
        UUID account = TestAccounts.ordinary(accounts);
        UUID allowlisted = administrator();

        for (UUID refused : List.of(actor, blocked, UUID.randomUUID())) {
            assertUnchanged(NOT_FOUND, account, () -> allowlist.add(refused, account));
            assertUnchanged(NOT_FOUND, allowlisted, () -> allowlist.remove(refused, allowlisted));
        }
    }

    @Test
    void whatIsAlreadySoIsDoneWithoutASealVersionOrAnEntry() {
        UUID actor = administrator();
        UUID ordinary = TestAccounts.ordinary(accounts);
        AccountRow actorRow = row(actor);
        AccountRow ordinaryRow = row(ordinary);

        allowlist.add(actor, actor);
        allowlist.remove(actor, ordinary);

        assertThat(row(actor)).isEqualTo(actorRow);
        assertThat(row(ordinary)).isEqualTo(ordinaryRow);
        assertThat(auditRows.rows).isEmpty();
    }

    @Test
    void aBlockedUnconfirmedOrDeletingAccountIsNotAdded() {
        UUID actor = administrator();
        UUID blocked = TestAccounts.ordinary(accounts);
        sealedAs(blocked, "blocked", true);
        UUID unconfirmed = UUID.randomUUID();
        TestAccounts.unconfirmed(accounts, unconfirmed);
        UUID activeUnconfirmed = TestAccounts.ordinary(accounts);
        sealedAs(activeUnconfirmed, "active", false);
        UUID deleting = TestAccounts.ordinary(accounts);
        TestAccounts.deleting(accounts, deleting);

        for (UUID account : List.of(blocked, unconfirmed, activeUnconfirmed, deleting)) {
            assertUnchanged(NOT_ELIGIBLE, account, () -> allowlist.add(actor, account));
        }
    }

    @Test
    void aBlockedAccountIsRemovedAndStaysBlocked() {
        UUID actor = administrator();
        UUID account = administrator();
        sealedAs(account, "blocked", true);

        allowlist.remove(actor, account);

        Account after = accounts.byId(account).orElseThrow();
        assertThat(after.tier()).isEqualTo("ordinary");
        assertThat(after.state()).isEqualTo("blocked");
        assertEntry("account.allowlist_removed", actor, account);
    }

    @Test
    void anAllowlistedAccountBeingDeletedIsNotRemoved() {
        UUID actor = administrator();
        UUID account = administrator();
        TestAccounts.deleting(accounts, account);

        assertUnchanged(NOT_ELIGIBLE, account, () -> allowlist.remove(actor, account));
    }

    @Test
    void aTierEditedByHandIsAnIntegrityErrorAndChangesNothing() {
        UUID actor = administrator();
        UUID raised = TestAccounts.ordinary(accounts);
        editedByHand(raised, "allowlisted");
        UUID lowered = administrator();
        editedByHand(lowered, "ordinary");

        for (UUID account : List.of(raised, lowered)) {
            AccountRow before = row(account);
            assertThatThrownBy(() -> allowlist.add(actor, account)).isInstanceOf(IntegrityException.class);
            assertThatThrownBy(() -> allowlist.remove(actor, account)).isInstanceOf(IntegrityException.class);
            assertThat(row(account)).isEqualTo(before);
        }
        assertThat(auditRows.rows).isEmpty();
    }

    @Test
    void anAccountThatChangedMeanwhileStays() {
        UUID actor = administrator();
        UUID ordinary = TestAccounts.ordinary(accounts);
        UUID allowlisted = administrator();
        stale = true;

        assertUnchanged(NOT_ELIGIBLE, ordinary, () -> allowlist.add(actor, ordinary));
        assertUnchanged(NOT_ELIGIBLE, allowlisted, () -> allowlist.remove(actor, allowlisted));
    }

    @Test
    void aFailedEntryLeavesTheTier() {
        UUID actor = administrator();
        UUID ordinary = TestAccounts.ordinary(accounts);
        UUID allowlisted = administrator();
        List<AccountRow> before = List.of(row(ordinary), row(allowlisted));
        auditRows.failing = true;

        assertThatThrownBy(() -> allowlist.add(actor, ordinary)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> allowlist.remove(actor, allowlisted)).isInstanceOf(IllegalStateException.class);

        assertThat(List.of(row(ordinary), row(allowlisted))).isEqualTo(before);
    }

    @Test
    void anUnknownAccountIsNotFound() {
        UUID actor = administrator();
        UUID unknown = UUID.randomUUID();

        assertUnchanged(NOT_FOUND, actor, () -> allowlist.add(actor, unknown));
        assertUnchanged(NOT_FOUND, actor, () -> allowlist.remove(actor, unknown));
    }

    // --- helpers

    private Allowlist allowlist() {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("transactions", new InMemoryTransactionManager());
        return new Allowlist(accounts, TestAuditLogs.over(auditRows, Clock.systemUTC()),
                beans.getBeanProvider(PlatformTransactionManager.class));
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

    private UUID administrator() {
        UUID id = TestAccounts.google(accounts);
        TestAccounts.allowlist(accounts, id);
        return id;
    }

    private void assertEntry(String action, UUID actor, UUID account) {
        assertThat(auditRows.rows).hasSize(1);
        AuditRow entry = auditRows.rows.getFirst();
        assertThat(entry.action()).isEqualTo(action);
        assertThat(entry.actorId()).isEqualTo(actor);
        assertThat(entry.accountId()).isEqualTo(account);
        assertThat(entry.details()).isEqualTo("{\"sealVersion\":" + sealVersion(account) + "}");
    }

    private void assertUnchanged(String code, UUID account, Runnable change) {
        Map<UUID, AccountRow> before = Map.copyOf(store.rows);
        assertThat(before).containsKey(account);
        assertThatThrownBy(change::run).isInstanceOfSatisfying(ApiException.class,
                refused -> assertThat(refused.problem().code()).isEqualTo(code));
        assertThat(store.rows).isEqualTo(before);
        assertThat(auditRows.rows).isEmpty();
    }

    private int sealVersion(UUID id) {
        return row(id).sealVersion();
    }

    private AccountRow row(UUID id) {
        return store.findById(id).orElseThrow();
    }

    private void editedByHand(UUID id, String tier) {
        AccountRow row = row(id);
        store.put(row.withTier(tier, row.sealVersion(), row.seal()));
    }

    /** The account in another state, sealed as accounts would. */
    private void sealedAs(UUID id, String state, boolean confirmed) {
        AccountRow row = row(id);
        store.put(row.withState(state, confirmed, row.sealVersion(), vault.seal(Accounts.ENTITY, id,
                Accounts.sealed(row.tier(), state, row.googleIdFingerprint(), row.usernameFingerprint(),
                        row.emailFingerprint(), confirmed, row.sealVersion(), row.passwordHash()))));
    }
}
