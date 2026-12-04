package io.github.gmshield.jobs.service;

import io.github.gmshield.jobs.data.IndexCountSourceRow;
import io.github.gmshield.jobs.data.IndexCountStore;
import io.github.gmshield.jobs.data.JobRow;
import io.github.gmshield.jobs.data.JobStorage;
import io.github.gmshield.shared.service.OwnerContext;
import jakarta.annotation.PreDestroy;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * The index count (Story 10.6 part A, AD-30): Qdrant is not backed up, so points lost there (a restore, a lost volume, a
 * failed write) would leave answers finding nothing. The job kind {@value #KIND} on the ingestion lane lists an owner's
 * sources whose index is complete ({@link IndexedSources}: material versions and artifacts); the worker counts each
 * one's points, and every source with fewer points than it should hold gets new index jobs.
 *
 * <ul>
 *   <li>{@link #count}: for each owner of every owner that may hold a complete source ({@link IndexedSources#owners}:
 *       ids only), as that owner, in a transaction of its own: unless the owner has an unended {@value #KIND} job, its
 *       complete sources are listed (the reserved sample-library owner too) and one job is created per
 *       {@value #MAX_SOURCES} of them, each source an {@code index_count_source} row of the job. One owner's failure
 *       never stops the others; it is logged by error type, and the next run tries again. It needs the worker's last
 *       stated index recipe (an artifact is complete only under it): a {@link #scheduled} run before any was stated
 *       waits for the first one ({@link IndexRecipeStated}).</li>
 *   <li>{@link #input}: {@code {owner, sources}}, the listed ids in order.</li>
 *   <li>{@link #completed}: the result {@code {counts: [{source, passages, records}]}} names each listed source exactly
 *       once with two counts from 0 (points without a record type; a record's or an artifact's points); anything else
 *       is {@value #COUNT_INVALID} and nothing is created. Each source is then compared by its module
 *       ({@link IndexedSources#recount}), with the source locked, against the time the job was created. The rows go.</li>
 *   <li>{@link #failed}: logged with its code (a worker without the handler answers {@code worker.unknown_kind}); the
 *       rows go, and the next run creates a new job.</li>
 * </ul>
 *
 * Every line names ids, counts and codes only: never a name, a content or an address.
 */
@Service
public class IndexCount implements JobHandler {

    public static final String KIND = "index.count";
    /** The most sources one job lists. */
    public static final int MAX_SOURCES = 500;
    static final String COUNT_INVALID = "index.count_invalid";
    private static final Pattern UUID_TEXT =
            Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    private static final Set<String> UNENDED = Set.of(JobState.WAITING, JobState.OFFERED, JobState.RUNNING);
    private static final Logger log = LoggerFactory.getLogger(IndexCount.class);

    private final Jobs jobs;
    private final JobStorage storage;
    private final IndexCountStore store;
    private final ObjectProvider<IndexedSources> sources;
    private final ObjectProvider<PlatformTransactionManager> transactions;
    /** The index recipe the worker stated last, as published since the start; null before the first. */
    private final AtomicReference<String> recipe = new AtomicReference<>();
    /** Whether a scheduled run waits for the first recipe. */
    private final AtomicBoolean due = new AtomicBoolean();
    private final ExecutorService runner = Executors.newSingleThreadExecutor(
            Thread.ofVirtual().name("index-count-", 0).factory());
    private CompletableFuture<Void> queued = CompletableFuture.completedFuture(null);

    IndexCount(Jobs jobs, JobStorage storage, IndexCountStore store, ObjectProvider<IndexedSources> sources,
               ObjectProvider<PlatformTransactionManager> transactions) {
        this.jobs = jobs;
        this.storage = storage;
        this.store = store;
        this.sources = sources;
        this.transactions = transactions;
    }

    /** The schedule's run ({@link IndexCountSchedule}): now, or once the worker states its first recipe. */
    void scheduled() {
        // Due first: a recipe stated meanwhile then runs it (stated), or this run sees the recipe; never neither.
        due.set(true);
        if (recipe.get() == null) {
            log.atInfo().log("index.count_waiting");
            return;
        }
        if (due.compareAndSet(true, false)) {
            queue();
        }
    }

    @EventListener
    void stated(IndexRecipeStated event) {
        recipe.set(event.recipe());
        if (due.compareAndSet(true, false)) {
            queue();
        }
    }

    /** Runs the count on {@link #runner}, after any run queued before: never on the caller's (the scheduler's) thread. */
    private synchronized void queue() {
        queued = queued.handle((ignored, failure) -> null).thenRunAsync(this::count, runner);
    }

    /** Completes once the run a recipe statement started has ended. */
    public synchronized CompletableFuture<Void> settled() {
        return queued;
    }

    /** One run, as the class says: how many {@value #KIND} jobs it created. Never throws. */
    public int count() {
        String stated = recipe.get();
        if (stated == null) {
            log.atInfo().log("index.count_no_recipe");
            return 0;
        }
        synchronized (runner) {
            int created = 0;
            int owners = 0;
            try {
                Set<UUID> found = new TreeSet<>();
                sources.orderedStream().forEach(kind -> found.addAll(kind.owners(stated)));
                for (UUID owner : found) {
                    owners++;
                    created += countOwner(owner, stated);
                }
            } catch (RuntimeException failure) {
                log.atWarn().addKeyValue("errorType", failure.getClass().getName()).log("index.count_run_failed");
            }
            log.atInfo().addKeyValue("owners", owners).addKeyValue("jobs", created).log("index.count_created");
            return created;
        }
    }

    private int countOwner(UUID owner, String stated) {
        AtomicInteger created = new AtomicInteger();
        try {
            OwnerContext.runAs(owner, () -> new TransactionTemplate(transactions.getObject())
                    .executeWithoutResult(status -> created.set(createJobs(stated))));
            return created.get();
        } catch (RuntimeException failure) {
            log.atWarn().addKeyValue("ownerId", owner).addKeyValue("errorType", failure.getClass().getName())
                    .log("index.count_owner_failed");
            return 0;
        }
    }

    /** The bound owner's jobs, in the caller's transaction, as the class says; answers how many. */
    private int createJobs(String stated) {
        UUID owner = OwnerContext.require();
        if (jobs.statesOfKind(KIND).stream().anyMatch(UNENDED::contains)) {
            log.atInfo().addKeyValue("ownerId", owner).log("index.count_pending");
            return 0;
        }
        List<Map.Entry<String, UUID>> listed = new ArrayList<>();
        sources.orderedStream().forEach(kind -> kind.complete(stated)
                .forEach(source -> listed.add(Map.entry(kind.kind(), source))));
        int created = 0;
        for (int from = 0; from < listed.size(); from += MAX_SOURCES) {
            List<Map.Entry<String, UUID>> part = listed.subList(from, Math.min(from + MAX_SOURCES, listed.size()));
            jobs.create(KIND, job -> {
                List<IndexCountSourceRow> rows = new ArrayList<>();
                for (int position = 0; position < part.size(); position++) {
                    rows.add(new IndexCountSourceRow(job.id(), owner, position, part.get(position).getKey(),
                            part.get(position).getValue()));
                }
                store.insert(rows);
            });
            created++;
        }
        log.atInfo().addKeyValue("ownerId", owner).addKeyValue("sources", listed.size()).addKeyValue("jobs", created)
                .log("index.count_jobs_created");
        return created;
    }

    // --- the job handler

    @Override
    public String kind() {
        return KIND;
    }

    @Override
    public Lane lane() {
        return Lane.INGESTION;
    }

    @Override
    public JsonNode input(JobRef job) {
        List<IndexCountSourceRow> rows = store.of(job.id(), job.ownerId());
        if (rows.isEmpty()) {
            throw new IllegalStateException("index.count_missing");
        }
        ObjectNode input = JsonNodeFactory.instance.objectNode();
        input.put("owner", job.ownerId().toString());
        ArrayNode listed = input.putArray("sources");
        rows.forEach(row -> listed.add(row.sourceId().toString()));
        return input;
    }

    @Override
    public void completed(JobRef job, JsonNode result) {
        List<IndexCountSourceRow> rows = store.of(job.id(), job.ownerId());
        Map<UUID, long[]> counts = counts(result, rows);
        Instant since = storage.joined().find(job.id()).map(JobRow::createdAt)
                .orElseThrow(() -> new JobResultInvalid("index.count_missing"));
        Map<String, IndexedSources> byKind = new HashMap<>();
        sources.orderedStream().forEach(kind -> byKind.put(kind.kind(), kind));
        Map<IndexedSources.Recount, Integer> tally = new EnumMap<>(IndexedSources.Recount.class);
        for (IndexCountSourceRow row : rows) {
            IndexedSources kind = Optional.ofNullable(byKind.get(row.kind()))
                    .orElseThrow(() -> new IllegalStateException("index.count_kind_unknown"));
            long[] counted = counts.get(row.sourceId());
            tally.merge(kind.recount(row.sourceId(), since, counted[0], counted[1]), 1, Integer::sum);
        }
        store.deleteOf(job.id(), job.ownerId());
        log.atInfo().addKeyValue("ownerId", job.ownerId()).addKeyValue("jobId", job.id())
                .addKeyValue("sources", rows.size())
                .addKeyValue("present", tally.getOrDefault(IndexedSources.Recount.PRESENT, 0))
                .addKeyValue("indexedAgain", tally.getOrDefault(IndexedSources.Recount.INDEXED_AGAIN, 0))
                .addKeyValue("recordsAgain", tally.getOrDefault(IndexedSources.Recount.RECORDS_AGAIN, 0))
                .addKeyValue("skipped", tally.getOrDefault(IndexedSources.Recount.SKIPPED, 0))
                .log("index.count_done");
    }

    /**
     * The result's counts by source, {@code {passages, records}}: each listed source exactly once, each count an integer
     * from 0; {@value #COUNT_INVALID} otherwise.
     */
    static Map<UUID, long[]> counts(JsonNode result, List<IndexCountSourceRow> rows) {
        JsonNode reported = result.path("counts");
        if (rows.isEmpty() || !reported.isArray() || reported.size() != rows.size()) {
            throw new JobResultInvalid(COUNT_INVALID);
        }
        Set<UUID> listed = new TreeSet<>();
        rows.forEach(row -> listed.add(row.sourceId()));
        Map<UUID, long[]> counts = new LinkedHashMap<>();
        for (JsonNode entry : reported) {
            JsonNode source = entry.path("source");
            if (!entry.isObject() || !source.isString() || !UUID_TEXT.matcher(source.asString()).matches()) {
                throw new JobResultInvalid(COUNT_INVALID);
            }
            UUID id = UUID.fromString(source.asString());
            long passages = count(entry.path("passages"));
            long records = count(entry.path("records"));
            if (!listed.contains(id) || counts.putIfAbsent(id, new long[] {passages, records}) != null) {
                throw new JobResultInvalid(COUNT_INVALID);
            }
        }
        return counts;
    }

    private static long count(JsonNode value) {
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 0) {
            throw new JobResultInvalid(COUNT_INVALID);
        }
        return value.longValue();
    }

    @Override
    public void failed(JobRef job, String code) {
        // Nothing is compared; the next run creates a new job (an old worker, a Qdrant still down).
        int listed = store.deleteOf(job.id(), job.ownerId());
        log.atWarn().addKeyValue("ownerId", job.ownerId()).addKeyValue("jobId", job.id()).addKeyValue("code", code)
                .addKeyValue("sources", listed).log("index.count_failed");
    }

    @PreDestroy
    void stop() {
        runner.shutdownNow();
    }
}
