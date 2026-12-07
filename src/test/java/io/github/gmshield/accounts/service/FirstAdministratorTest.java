package io.github.gmshield.accounts.service;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.gmshield.accounts.data.AccountRow;
import io.github.gmshield.accounts.data.InMemoryAccountStore;
import io.github.gmshield.audit.data.AuditRow;
import io.github.gmshield.audit.data.InMemoryAuditStore;
import io.github.gmshield.audit.service.AuditLog;
import io.github.gmshield.shared.data.InMemoryTransactionManager;
import io.github.gmshield.shared.service.JsonLineLogFormatter;
import io.github.gmshield.vault.service.TestVaults;
import io.github.gmshield.vault.service.Vault;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.transaction.PlatformTransactionManager;

/** Who becomes the first administrator, and when nobody does (Story 9.1): the grant's rows of the I/O matrix. */
class FirstAdministratorTest {

    private static final String ADDRESS = "dona@example.test";
    private static final Instant NOW = Instant.parse("2026-12-03T12:00:00Z");

    private final Vault vault = TestVaults.countingPasswordVerifies(new AtomicInteger());
    private final InMemoryAccountStore store = new InMemoryAccountStore();
    private final InMemoryAuditStore auditRows = new InMemoryAuditStore();
    private final Accounts accounts = new Accounts(store, vault);
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
    private final Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);

    @BeforeEach
    void captureLog() {
        logged.list = new CopyOnWriteArrayList<>();
        logged.start();
        root.addAppender(logged);
    }

    @AfterEach
    void theAddressWasNeverLogged() {
        root.detachAppender(logged);
        logged.stop();
        assertThat(lines()).doesNotContainIgnoringCase("example.test");
    }

    @Test
    void anActiveConfirmedAccountIsAllowlistedAtTheNextSealVersionWithOneEntryOfNobody() {
        Account account = google("mestra", "Dona@Example.TEST");

        first(" DONA@example.test ").grantAtStart();

        Account after = accounts.byId(account.id()).orElseThrow();
        assertThat(after.tier()).isEqualTo("allowlisted");
        assertThat(after.administrator()).isTrue();
        assertThat(after.sealVersion()).isEqualTo(account.sealVersion() + 1);
        AuditRow entry = auditRows.rows.getFirst();
        assertThat(auditRows.rows).hasSize(1);
        assertThat(entry.action()).isEqualTo("account.allowlisted");
        assertThat(entry.actorId()).isNull();
        assertThat(entry.accountId()).isEqualTo(account.id());
        assertThat(entry.details()).isEqualTo("{\"source\":\"installation\"}");
    }

    @Test
    void anAccountWithoutGoogleJoinsTheAllowlistAndAWarningSaysItCannotAdministerYet() {
        UUID id = UUID.randomUUID();
        accounts.createPassword(id, ADDRESS, "mestra", "hash", SignIn.TERMS_VERSION, NOW).orElseThrow();
        accounts.confirm(id, 1).orElseThrow();

        first(ADDRESS).grantAtStart();

        assertThat(accounts.byId(id).orElseThrow().administrator()).isTrue();
        assertThat(noGoogleWarnings()).singleElement().satisfies(event -> {
            assertThat(event.getLevel().toString()).isEqualTo("WARN");
            assertThat(event.getKeyValuePairs()).singleElement().satisfies(pair -> {
                assertThat(pair.key).isEqualTo("accountId");
                assertThat(pair.value).isEqualTo(id);
            });
        });
        // Each later start says it again, while Google is not linked.
        first(ADDRESS).grantAtStart();
        assertThat(noGoogleWarnings()).hasSize(2);
        assertThat(auditRows.rows).hasSize(1);
    }

    @Test
    void anAccountWithGoogleGetsNoSuchWarning() {
        google("mestra", ADDRESS);

        first(ADDRESS).grantAtStart();
        first(ADDRESS).grantAtStart();

        assertThat(accounts.allowlisted()).hasSize(1);
        assertThat(noGoogleWarnings()).isEmpty();
    }

    @Test
    void aSecondStartChangesNothing() {
        Account account = google("mestra", ADDRESS);
        first(ADDRESS).grantAtStart();
        AccountRow once = store.findById(account.id()).orElseThrow();

        first(ADDRESS).grantAtStart();

        assertThat(store.findById(account.id()).orElseThrow()).isEqualTo(once);
        assertThat(auditRows.rows).hasSize(1);
    }

    @Test
    void twoStartsAtOnceGrantOnce() throws Exception {
        google("mestra", ADDRESS);
        google("outra", "outra@example.test");
        CountDownLatch go = new CountDownLatch(1);
        List<Thread> starts = List.of(ADDRESS, "outra@example.test", ADDRESS, "outra@example.test").stream()
                .map(address -> Thread.ofPlatform().start(() -> {
                    try {
                        go.await();
                    } catch (InterruptedException stopped) {
                        Thread.currentThread().interrupt();
                    }
                    first(address).grantAtStart();
                })).toList();
        go.countDown();
        for (Thread start : starts) {
            start.join();
        }

        assertThat(accounts.allowlisted()).hasSize(1);
        assertThat(auditRows.rows).hasSize(1);
    }

    @Test
    void whileAnotherAdministratorExistsNothingChanges() {
        google("outra", "outra@example.test");
        first("outra@example.test").grantAtStart();
        Account named = google("mestra", ADDRESS);

        first(ADDRESS).grantAtStart();

        assertThat(first(ADDRESS).considered(named)).isEqualTo(named);
        assertThat(accounts.byId(named.id())).contains(named);
        assertThat(auditRows.rows).hasSize(1);
        assertThat(lines()).contains("administrator_exists");
    }

    @Test
    void withoutASettingNothingIsDoneOrLogged() {
        Account account = google("mestra", ADDRESS);

        for (String empty : new String[] {"", "  "}) {
            first(empty).grantAtStart();
            assertThat(first(empty).considered(account)).isEqualTo(account);
        }

        assertThat(auditRows.rows).isEmpty();
        assertThat(lines()).doesNotContain("first_administrator");
    }

    @Test
    void anAddressWithoutAnAccountIsLogged() {
        first(ADDRESS).grantAtStart();

        assertThat(lines()).contains("no_account");
    }

    @Test
    void aBlockedUnconfirmedOrDeletingAccountIsNotGranted() {
        Account account = google("mestra", ADDRESS);
        AccountRow row = store.findById(account.id()).orElseThrow();
        for (String state : new String[] {"blocked", "unconfirmed"}) {
            put(row, row.tier(), state, true);
            first(ADDRESS).grantAtStart();
            assertThat(lines()).contains("account_" + state);
        }
        put(row, row.tier(), "active", false);
        first(ADDRESS).grantAtStart();
        assertThat(lines()).contains("not_confirmed");
        store.put(row);
        accounts.markDeleting(account.id(), OptionalInt.empty());
        first(ADDRESS).grantAtStart();

        assertThat(auditRows.rows).isEmpty();
        assertThat(accounts.allowlisted()).isEmpty();
    }

    @Test
    void ofSeveralAccountsAtTheAddressNoneIsChosen() {
        Account google = google("mestra", ADDRESS);
        accounts.createPassword(UUID.randomUUID(), ADDRESS, "outra", "$hash", SignIn.TERMS_VERSION, NOW).orElseThrow();

        first(ADDRESS).grantAtStart();

        assertThat(first(ADDRESS).considered(google)).isEqualTo(google);
        assertThat(auditRows.rows).isEmpty();
        assertThat(lines()).contains("several_accounts");
    }

    @Test
    void aTierEditedByHandNeverCounts() {
        Account edited = google("outra", "outra@example.test");
        AccountRow row = store.findById(edited.id()).orElseThrow();
        store.put(row.withTier("allowlisted", row.sealVersion(), row.seal()));
        Account named = google("mestra", ADDRESS);

        first(ADDRESS).grantAtStart();

        assertThat(accounts.allowlisted()).extracting(Account::id).containsExactly(named.id());
        assertThat(lines()).contains("account.allowlisted_not_counted");
    }

    @Test
    void theNamedAccountWithATierEditedByHandIsNotGrantedAndTheStartGoesOn() {
        Account named = google("mestra", ADDRESS);
        AccountRow row = store.findById(named.id()).orElseThrow();
        store.put(row.withTier("allowlisted", row.sealVersion(), row.seal()));

        first(ADDRESS).grantAtStart();

        assertThat(auditRows.rows).isEmpty();
        assertThat(lines()).contains("first_administrator.failed");
    }

    @Test
    void aBlockedAdministratorStillCountsAndOneBeingDeletedDoesNot() {
        Account old = google("outra", "outra@example.test");
        first("outra@example.test").grantAtStart();
        AccountRow row = store.findById(old.id()).orElseThrow();
        google("mestra", ADDRESS);
        put(row, row.tier(), "blocked", true);
        first(ADDRESS).grantAtStart();
        assertThat(auditRows.rows).hasSize(1);

        accounts.markDeleting(old.id(), OptionalInt.empty());
        first(ADDRESS).grantAtStart();

        assertThat(auditRows.rows).hasSize(2);
        assertThat(accounts.allowlisted()).extracting(Account::email).containsExactly(ADDRESS);
    }

    @Test
    void aFailedGrantChangesNothingAndTheNextStartTriesAgain() {
        Account account = google("mestra", ADDRESS);
        auditRows.failing = true;

        assertThat(first(ADDRESS).considered(account)).isEqualTo(account);

        assertThat(accounts.byId(account.id())).contains(account);
        assertThat(lines()).contains("first_administrator.failed");
        auditRows.failing = false;
        first(ADDRESS).grantAtStart();
        assertThat(accounts.byId(account.id()).orElseThrow().administrator()).isTrue();
    }

    @Test
    void anAccountAtAnotherAddressIsNotConsidered() {
        google("mestra", ADDRESS);
        Account other = google("outra", "outra@example.test");

        assertThat(first(ADDRESS).considered(other)).isEqualTo(other);

        assertThat(auditRows.rows).isEmpty();
    }

    @Test
    void aUsernameIsReadForDisplayWhateverTheSealAndNotOfADeletingAccount() {
        Account edited = google("mestra", ADDRESS);
        AccountRow row = store.findById(edited.id()).orElseThrow();
        store.put(row.withTier("allowlisted", row.sealVersion(), row.seal()));
        Account deleting = google("outra", "outra@example.test");
        accounts.markDeleting(deleting.id(), OptionalInt.empty());

        assertThat(accounts.usernames(List.of(edited.id(), deleting.id(), UUID.randomUUID())))
                .containsOnlyKeys(edited.id()).containsValue("mestra");
        assertThat(accounts.idOfUsername("MESTRA")).contains(edited.id());
        assertThat(accounts.idOfUsername("outra")).isEmpty();
        assertThat(accounts.idOfUsername("not a username!")).isEmpty();
    }

    private FirstAdministrator first(String address) {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("transactions", new InMemoryTransactionManager());
        return new FirstAdministrator(address, accounts, audit(), beans.getBeanProvider(PlatformTransactionManager.class));
    }

    private AuditLog audit() {
        return io.github.gmshield.audit.service.TestAuditLogs.over(auditRows, Clock.systemUTC());
    }

    private Account google(String username, String email) {
        UUID id = UUID.randomUUID();
        return accounts.create(id, accounts.encryptGoogleId(id, "sub-" + id), accounts.encryptEmail(id, email), username,
                SignIn.TERMS_VERSION, NOW);
    }

    /** The row with another state, sealed as accounts would. */
    private void put(AccountRow row, String tier, String state, boolean confirmed) {
        store.put(row.withState(state, confirmed, row.sealVersion(), vault.seal(Accounts.ENTITY, row.id(),
                Accounts.sealed(tier, state, row.googleIdFingerprint(), row.usernameFingerprint(), row.emailFingerprint(),
                        confirmed, row.sealVersion(), row.passwordHash()))));
    }

    private List<ILoggingEvent> noGoogleWarnings() {
        return logged.list.stream().filter(event -> "first_administrator.no_google".equals(event.getFormattedMessage()))
                .toList();
    }

    private String lines() {
        return String.join("", logged.list.stream().map(new JsonLineLogFormatter()::format).toList());
    }
}
