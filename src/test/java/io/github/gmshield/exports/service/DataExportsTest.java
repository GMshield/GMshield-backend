package io.github.gmshield.exports.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import io.github.gmshield.exports.data.InMemoryDataExportStore;
import io.github.gmshield.library.service.Language;
import io.github.gmshield.shared.data.InMemoryTransactionManager;
import io.github.gmshield.shared.service.Ids;
import io.github.gmshield.shared.service.OwnerContext;
import io.github.gmshield.vault.service.FileStore;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * A request's one-shot pass (Story 8.6 part B): scheduled once the request commits, never after a rollback. An
 * account's deletion (Story 8.7) while a pass of the export runs: it waits, the export is failed, and it is not removed.
 */
class DataExportsTest {

    private final InMemoryDataExportStore store = new InMemoryDataExportStore();
    /** Joins the caller's transaction, as the database's manager does (the plain in-memory one starts a new one). */
    private final InMemoryTransactionManager transactions = new InMemoryTransactionManager() {
        private static final long serialVersionUID = 1L;

        @Override
        protected boolean isExistingTransaction(Object transaction) {
            return TransactionSynchronizationManager.isActualTransactionActive();
        }
    };
    private final DataExportSweepSchedule schedule = mock(DataExportSweepSchedule.class);
    private final DataExports exports = exports();

    private DataExports exports() {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("transactions", transactions);
        beans.addBean("schedule", schedule);
        beans.addBean("clock", Clock.fixed(Instant.parse("2026-12-01T12:00:00Z"), ZoneOffset.UTC));
        return new DataExports(store, mock(ExportArchive.class), mock(FileStore.class),
                beans.getBeanProvider(PlatformTransactionManager.class),
                beans.getBeanProvider(DataExportSweepSchedule.class), beans.getBeanProvider(Clock.class),
                Duration.ofHours(24));
    }

    @Test
    void theOneShotPassIsScheduledAfterTheRequestCommits() {
        UUID owner = Ids.newId();
        OwnerContext.runAs(owner, () -> exports.request(Language.PT_BR));
        verify(schedule, times(1)).once(any());
        // Asked again while preparing: nothing new, nothing scheduled.
        OwnerContext.runAs(owner, () -> exports.request(Language.PT_BR));
        verify(schedule, times(1)).once(any());
    }

    @Test
    void noPassIsScheduledWhenTheRequestRollsBack() {
        UUID owner = Ids.newId();
        OwnerContext.runAs(owner, () -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
            exports.request(Language.EN);
            status.setRollbackOnly();
        }));
        verify(schedule, never()).once(any());
        assertThat(store.find(owner)).isEmpty();
    }

    @Test
    void anAccountsDeletionWaitsForARunningPassFailsTheExportAndRemovesItOnlyOnceThePassEnded() {
        UUID owner = Ids.newId();
        UUID exportId = OwnerContext.callAs(owner, () -> exports.request(Language.PT_BR)).id();
        exports.running.add(exportId);

        java.util.Optional<Instant> again = OwnerContext.callAs(owner, () -> new TransactionTemplate(transactions)
                .execute(status -> exports.stopForDeletion()));

        assertThat(again).contains(Instant.parse("2026-12-01T12:00:00Z").plus(DataExports.DELETION_WAIT));
        assertThat(store.find(owner).orElseThrow().state()).isEqualTo("failed");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> OwnerContext.runAs(owner, exports::removeForDeletion))
                .isInstanceOf(IllegalStateException.class);
        assertThat(store.find(owner)).isPresent();

        exports.running.remove(exportId);
        java.util.Optional<Instant> ended = OwnerContext.callAs(owner, () -> new TransactionTemplate(transactions)
                .execute(status -> exports.stopForDeletion()));
        assertThat(ended).isEmpty();
        OwnerContext.runAs(owner, exports::removeForDeletion);
        assertThat(store.find(owner)).isEmpty();
    }
}
