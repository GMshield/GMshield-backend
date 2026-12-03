package io.github.gmshield.limits.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import io.github.gmshield.accounts.data.InMemoryAccountStore;
import io.github.gmshield.accounts.service.Account;
import io.github.gmshield.accounts.service.AccountBlocks;
import io.github.gmshield.accounts.service.Accounts;
import io.github.gmshield.accounts.service.AutomaticBlock;
import io.github.gmshield.accounts.service.TestAccounts;
import io.github.gmshield.jobs.data.MutableClock;
import io.github.gmshield.limits.data.AbuseEventStore.Kind;
import io.github.gmshield.limits.data.InMemoryAbuseEventStore;
import io.github.gmshield.limits.data.InMemoryLimitStore;
import io.github.gmshield.limits.data.InMemorySettingStore;
import io.github.gmshield.shared.data.InMemoryTransactionManager;
import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.shared.service.OwnerContext;
import io.github.gmshield.vault.service.TestVaults;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** What is counted towards an automatic block, and when one is asked for (Story 9.8), without Redis or a database. */
class AbuseEventsTest {

    private static final long MB = 1024L * 1024;

    private final InMemoryAbuseEventStore store = new InMemoryAbuseEventStore();
    private final InMemorySettingStore settings = new InMemorySettingStore();
    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-03T10:00:00Z"));
    private final InMemoryTransactionManager transactions = new InMemoryTransactionManager();
    private final Accounts accounts = TestAccounts.over(new InMemoryAccountStore(), TestVaults.vault());
    private final AccountBlocks blocks = mock(AccountBlocks.class);
    private final AbuseEvents events = events();
    private final UUID owner = TestAccounts.ordinary(accounts);

    private AbuseEvents events() {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("clock", clock);
        beans.addBean("transactions", transactions);
        return new AbuseEvents(store, TestLimits.values(settings), accounts, blocks, beans.getBeanProvider(PlatformTransactionManager.class),
                beans.getBeanProvider(Clock.class));
    }

    @Test
    void reachingTheThresholdOfLimitsBlocksWithTheLastTenEvents() {
        for (int event = 0; event < 19; event++) {
            refuse(null);
            clock.advance(Duration.ofMinutes(1));
        }
        verify(blocks, never()).blockAutomatically(any(), any());

        refuse(null);

        ArgumentCaptor<AutomaticBlock.Reason> reason = ArgumentCaptor.forClass(AutomaticBlock.Reason.class);
        verify(blocks).blockAutomatically(eq(owner), reason.capture());
        assertThat(reason.getValue().kind()).isEqualTo("limit");
        assertThat(reason.getValue().count()).isEqualTo(20);
        assertThat(reason.getValue().events()).hasSize(10);
        assertThat(reason.getValue().events().getLast())
                .isEqualTo(new AutomaticBlock.Event(clock.instant(), "questions"));
    }

    @Test
    void reachingTheThresholdOfFilesOrMinutesBlocks() {
        for (int event = 0; event < 9; event++) {
            events.fileRejected(owner, UUID.randomUUID());
            events.rateRefused(owner);
            clock.advance(Duration.ofMinutes(1));
        }
        verify(blocks, never()).blockAutomatically(any(), any());

        events.fileRejected(owner, UUID.randomUUID());
        events.rateRefused(owner);

        ArgumentCaptor<AutomaticBlock.Reason> reason = ArgumentCaptor.forClass(AutomaticBlock.Reason.class);
        verify(blocks, times(2)).blockAutomatically(eq(owner), reason.capture());
        assertThat(reason.getAllValues()).extracting(AutomaticBlock.Reason::kind).containsExactly("upload", "rate");
        assertThat(reason.getAllValues().getFirst().events().getFirst().limit()).isNull();
    }

    @Test
    void theSameFileOrMinuteCountsOnce() {
        UUID file = UUID.randomUUID();
        for (int again = 0; again < 30; again++) {
            refuse(file);
            events.fileRejected(owner, file);
            events.rateRefused(owner);
            clock.advance(Duration.ofSeconds(1));
        }

        for (Kind kind : Kind.values()) {
            assertThat(store.size(kind, owner)).as(kind.name()).isEqualTo(1);
        }
        clock.advance(Duration.ofSeconds(30));
        events.rateRefused(owner);
        assertThat(store.size(Kind.RATE, owner)).isEqualTo(2);
    }

    @Test
    void eventsOlderThanTheWindowDoNotCount() {
        for (int event = 0; event < 9; event++) {
            events.fileRejected(owner, UUID.randomUUID());
        }
        clock.advance(Duration.ofHours(24));

        events.fileRejected(owner, UUID.randomUUID());

        assertThat(store.size(Kind.UPLOAD, owner)).isEqualTo(1);
        verify(blocks, never()).blockAutomatically(any(), any());
    }

    @Test
    void onlyAnOrdinaryActiveAccountIsCountedAndNothingFromBeforeItLeftTheList() {
        TestAccounts.allowlist(accounts, owner);
        UUID unconfirmed = UUID.randomUUID();
        OwnerContext.runAs(unconfirmed, () -> TestAccounts.unconfirmed(accounts, unconfirmed));
        for (UUID account : List.of(owner, unconfirmed, UUID.randomUUID())) {
            events.fileRejected(account, UUID.randomUUID());
            events.rateRefused(account);
            accounts.byId(account).ifPresent(found -> events.limitRefused(found, "storage", null, TestLimits.startUpValues().read()));
            for (Kind kind : Kind.values()) {
                assertThat(store.size(kind, account)).isZero();
            }
        }
    }

    @Test
    void itCountsAfterTheTransactionWhetherItCommitsOrRollsBack() {
        TransactionTemplate template = new TransactionTemplate(transactions);
        template.executeWithoutResult(status -> {
            events.fileRejected(owner, UUID.randomUUID());
            assertThat(store.size(Kind.UPLOAD, owner)).isZero();
        });
        assertThat(store.size(Kind.UPLOAD, owner)).isEqualTo(1);

        template.executeWithoutResult(status -> {
            refuse(null);
            status.setRollbackOnly();
            assertThat(store.size(Kind.LIMIT, owner)).isZero();
        });
        assertThat(store.size(Kind.LIMIT, owner)).isEqualTo(1);
    }

    @Test
    void aFailingRedisOrBlockNeverReachesTheRequest() {
        store.failing = true;
        assertThatCode(() -> refuse(null)).doesNotThrowAnyException();
        assertThatCode(() -> events.rateRefused(owner)).doesNotThrowAnyException();
        store.failing = false;
        doThrow(new IllegalStateException("no database")).when(blocks).blockAutomatically(any(), any());
        for (int event = 0; event < 12; event++) {
            assertThatCode(() -> events.fileRejected(owner, UUID.randomUUID())).doesNotThrowAnyException();
        }
        // Each further event tries again.
        verify(blocks, times(3)).blockAutomatically(eq(owner), any());
    }

    @Test
    void theLimitsCountTheirRefusalsButNotAFullDiskNorAnUnreadableAccountNorAQuestionIfItFits() {
        int[] disk = {0};
        long[] stored = {0};
        InMemoryLimitStore used = new InMemoryLimitStore();
        String[] tier = {Account.TIER_ORDINARY};
        UsageLimits limits = TestLimits.of(used, id -> java.util.Optional.ofNullable(tier[0]), () -> disk[0], id -> stored[0], transactions, clock,
                events);
        UUID file = UUID.randomUUID();

        assertRefused(() -> limits.checkUpload(owner, List.of(101 * MB, 101 * MB)), 1);
        stored[0] = 500 * MB;
        assertRefused(() -> limits.checkUpload(owner, List.of(1L)), 2);
        assertRefused(() -> limits.checkCopy(owner, 1, file), 3);
        assertRefused(() -> limits.checkCopy(owner, 1, file), 3);
        assertRefused(() -> limits.checkNewPages(owner, file, 501), 3);
        UUID version = UUID.randomUUID();
        assertThat(limits.pagesFit(owner, version, 501)).isFalse();
        assertThat(store.size(Kind.LIMIT, owner)).isEqualTo(3);
        assertThat(limits.countPages(owner, version, 501)).isEqualTo(UsageLimits.PageCount.PAST_LIMIT);
        assertThat(store.size(Kind.LIMIT, owner)).isEqualTo(4);
        assertRefused(() -> limits.checkPages(owner, version, 501), 4);
        for (int question = 0; question < 50; question++) {
            limits.countQuestion(owner);
        }
        assertRefused(() -> limits.countQuestion(owner), 5);
        assertRefused(() -> limits.countQuestion(owner), 6);
        disk[0] = 90;
        assertRefused(() -> limits.checkUpload(owner, List.of(1L)), 6);
        disk[0] = 0;
        tier[0] = null;
        assertRefused(() -> limits.checkUpload(owner, List.of(1L)), 6);
    }

    @Test
    void aLowerThresholdActsAtTheNextEventAndAnotherWindowJudgesIt() {
        for (int event = 0; event < 15; event++) {
            refuse(null);
        }
        settings.set("limit_count", 10L);
        verify(blocks, never()).blockAutomatically(any(), any());
        refuse(null);
        verify(blocks).blockAutomatically(eq(owner), any());

        for (int event = 0; event < 9; event++) {
            events.fileRejected(owner, UUID.randomUUID());
        }
        clock.advance(Duration.ofMinutes(5));
        settings.set("upload_window", 300L);
        events.fileRejected(owner, UUID.randomUUID());
        assertThat(store.size(Kind.UPLOAD, owner)).isEqualTo(1);
        settings.set("rate_count", 1L);
        events.rateRefused(owner);
        verify(blocks, times(2)).blockAutomatically(eq(owner), any());
    }

    @Test
    void unreadableSettingsAreLoggedAndTheRequestKeepsItsAnswer() {
        settings.failing = true;

        assertThatCode(() -> events.fileRejected(owner, UUID.randomUUID())).doesNotThrowAnyException();
        assertThatCode(() -> events.rateRefused(owner)).doesNotThrowAnyException();

        assertThat(store.size(Kind.UPLOAD, owner)).isZero();
        assertThat(store.size(Kind.RATE, owner)).isZero();
    }

    private void assertRefused(Runnable action, int counted) {
        assertThatThrownBy(action::run).isInstanceOf(ApiException.class);
        assertThat(store.size(Kind.LIMIT, owner)).isEqualTo(counted);
    }

    private void refuse(UUID file) {
        events.limitRefused(accounts.byId(owner).orElseThrow(), "questions", file, TestLimits.values(settings).read());
    }
}
