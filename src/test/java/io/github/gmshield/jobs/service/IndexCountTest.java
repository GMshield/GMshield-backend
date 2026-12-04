package io.github.gmshield.jobs.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.github.gmshield.jobs.data.InMemoryIndexCountStore;
import io.github.gmshield.jobs.data.IndexCountSourceRow;
import io.github.gmshield.jobs.data.JobStorage;
import io.github.gmshield.shared.data.InMemoryTransactionManager;
import io.github.gmshield.shared.service.Ids;
import io.github.gmshield.shared.service.OwnerContext;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Story 10.6 part A, the index count's run alone: one owner's failure never stops another owner's jobs, and a
 * scheduled run before the worker stated any recipe waits for the first one, and any scheduled run goes on the count's
 * own thread. The flow is {@code IndexCountFlowTest}.
 */
class IndexCountTest {

    private final UUID failing = UUID.fromString("00000000-0000-0000-0000-00000000000a");
    private final UUID other = UUID.fromString("00000000-0000-0000-0000-00000000000b");
    private final UUID source = Ids.newId();
    private final Jobs jobs = mock(Jobs.class);
    private final InMemoryIndexCountStore store = new InMemoryIndexCountStore();
    private final IndexCount count = new IndexCount(jobs, mock(JobStorage.class), store, provider(new Sources()),
            provider(new InMemoryTransactionManager()));
    /** The thread that listed sources last. */
    private volatile Thread listedOn;

    IndexCountTest() {
        when(jobs.statesOfKind(IndexCount.KIND)).thenReturn(List.of());
        when(jobs.create(eq(IndexCount.KIND), any())).thenAnswer(call -> {
            JobRef job = new JobRef(Ids.newId(), OwnerContext.require(), IndexCount.KIND, Lane.INGESTION, 0, "trace");
            Consumer<JobRef> input = call.getArgument(1);
            input.accept(job);
            return job;
        });
    }

    @AfterEach
    void stop() {
        count.stop();
    }

    @Test
    void oneOwnersFailureNeverStopsAnotherOwnersJob() {
        count.stated(new IndexRecipeStated("r1"));

        assertThat(count.count()).isEqualTo(1);

        assertThat(store.all()).singleElement().satisfies(row -> {
            assertThat(row.ownerId()).isEqualTo(other);
            assertThat(row.sourceId()).isEqualTo(source);
            assertThat(row.kind()).isEqualTo("version");
            assertThat(row.position()).isZero();
        });
    }

    @Test
    void aScheduledRunBeforeAnyRecipeWaitsForTheFirstOneThenRunsOnce() throws Exception {
        assertThat(count.count()).isZero();
        count.scheduled();
        assertThat(store.all()).isEmpty();

        count.stated(new IndexRecipeStated("r1"));
        count.settled().get(10, TimeUnit.SECONDS);

        assertThat(store.all()).extracting(IndexCountSourceRow::ownerId).containsExactly(other);
        // A later statement runs nothing more: the scheduled run happened.
        count.stated(new IndexRecipeStated("r2"));
        count.settled().get(10, TimeUnit.SECONDS);
        assertThat(store.all()).hasSize(1);

        // With a recipe known, a scheduled run is queued on the count's own thread, never the scheduler's.
        listedOn = null;
        count.scheduled();
        count.settled().get(10, TimeUnit.SECONDS);
        assertThat(listedOn).isNotNull().isNotSameAs(Thread.currentThread());
    }

    /** Two owners with a complete source; listing the first one's fails. */
    private final class Sources implements IndexedSources {
        @Override
        public String kind() {
            return "version";
        }

        @Override
        public List<UUID> owners(String recipe) {
            return List.of(other, failing);
        }

        @Override
        public List<UUID> complete(String recipe) {
            listedOn = Thread.currentThread();
            if (OwnerContext.require().equals(failing)) {
                throw new IllegalStateException("listing failed");
            }
            return List.of(source);
        }

        @Override
        public Recount recount(UUID id, Instant since, long passages, long records) {
            throw new UnsupportedOperationException();
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T bean) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(bean);
        when(provider.orderedStream()).thenAnswer(call -> Stream.of(bean));
        return provider;
    }
}
