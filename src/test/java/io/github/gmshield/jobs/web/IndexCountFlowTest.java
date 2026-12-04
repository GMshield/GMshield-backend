package io.github.gmshield.jobs.web;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.gmshield.accounts.data.AccountRow;
import io.github.gmshield.accounts.data.AccountStore;
import io.github.gmshield.accounts.data.InMemoryAccountStore;
import io.github.gmshield.accounts.data.InMemorySessionStore;
import io.github.gmshield.accounts.data.InMemorySignInAttemptStore;
import io.github.gmshield.accounts.data.SessionStore;
import io.github.gmshield.accounts.data.SignInAttemptStore;
import io.github.gmshield.accounts.service.ReservedAccount;
import io.github.gmshield.artifacts.data.ArtifactIndexRow;
import io.github.gmshield.artifacts.data.InMemoryArtifactIndexStore;
import io.github.gmshield.artifacts.service.ArtifactIndexReconcile;
import io.github.gmshield.audit.data.AuditStore;
import io.github.gmshield.audit.data.InMemoryAuditStore;
import io.github.gmshield.conversations.data.ConversationTestStores;
import io.github.gmshield.jobs.data.IndexCountSourceRow;
import io.github.gmshield.jobs.data.InMemoryIndexCountStore;
import io.github.gmshield.jobs.data.InMemoryJobStorage;
import io.github.gmshield.jobs.data.JobMemoryStores;
import io.github.gmshield.jobs.data.JobRow;
import io.github.gmshield.jobs.data.MutableClock;
import io.github.gmshield.jobs.service.IndexCount;
import io.github.gmshield.knowledge.data.InMemoryRecordStore;
import io.github.gmshield.knowledge.data.RecordRow;
import io.github.gmshield.library.data.LibraryTestStores;
import io.github.gmshield.library.web.StarterLibrary;
import io.github.gmshield.materials.data.IndexChangeRow;
import io.github.gmshield.materials.data.InMemoryIndexStore;
import io.github.gmshield.materials.data.InMemoryMaterialStore;
import io.github.gmshield.materials.data.MaterialRow;
import io.github.gmshield.materials.data.MaterialTestStores;
import io.github.gmshield.materials.data.PassageRow;
import io.github.gmshield.materials.data.VersionRow;
import io.github.gmshield.materials.service.IndexReconcile;
import io.github.gmshield.shared.service.Ids;
import io.github.gmshield.vault.data.DataKeyStore;
import io.github.gmshield.vault.data.InMemoryDataKeyStore;
import io.github.gmshield.vault.service.Vault;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Story 10.6 part A without a database: the index count. A run lists each owner's complete sources (ready and
 * superseded versions that record a recipe and have no unended index change; artifacts whose newest version is indexed
 * under the stated recipe and has no unended job) in one {@code index.count} job per 500, never a second one while one
 * is unended; the worker's counts give every source short of points new index jobs (a version short of passage points
 * a new set, one short of record points only its records runs, an artifact a new job), and nothing to a source with as
 * many or more points, or whose index change ended after the job was created. A result that is not a count of each
 * listed source is refused and creates nothing; a failed count is retried, and once it failed for good the next run
 * creates a new one. Every owner is counted, the reserved sample-library owner too, and one owner's unended count job
 * leaves another's alone. Each test reads only its own owner's jobs: a run visits every owner of this context.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "GMSHIELD_MODE=test")
@ActiveProfiles({"test-mode", "unit"})
class IndexCountFlowTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String CREDENTIAL = "gmshield-test-mode-frontend-credential-not-a-secret";
    private static final String WORKER_CREDENTIAL = "gmshield-test-mode-worker-credential-not-a-secret";
    private static final Set<String> OPEN = Set.of("offered", "running", "waiting");
    private static final String RECIPE = "count1";
    private static final String KAEL = "{\"recordType\":\"item\",\"name\":\"Espada de Kael\",\"fields\":["
            + "{\"name\":\"Dano\",\"value\":\"1d8 cortante\"}],\"content\":\"Forjada nas montanhas do norte.\"}";
    private static final Instant START = Instant.parse("2026-12-04T12:00:00Z");

    @TestConfiguration
    @Import({LibraryTestStores.class, MaterialTestStores.class, JobMemoryStores.class, ConversationTestStores.class})
    static class Stores {
        @Bean
        @Primary
        MutableClock mutableClock() {
            return new MutableClock(START);
        }

        @Bean
        @Primary
        DataKeyStore inMemoryDataKeys() {
            return new InMemoryDataKeyStore();
        }

        @Bean
        @Primary
        AccountStore inMemoryAccounts() {
            return new InMemoryAccountStore();
        }

        @Bean
        @Primary
        SignInAttemptStore inMemoryAttempts() {
            return new InMemorySignInAttemptStore();
        }

        @Bean
        @Primary
        SessionStore inMemorySessions(MutableClock clock) {
            return new InMemorySessionStore(clock);
        }

        @Bean
        @Primary
        AuditStore inMemoryAudit() {
            return new InMemoryAuditStore();
        }
    }

    @Value("${local.server.port}")
    private int port;
    @Autowired
    private InMemoryAccountStore accounts;
    @Autowired
    private InMemoryJobStorage jobs;
    @Autowired
    private InMemoryIndexCountStore countRows;
    @Autowired
    private InMemoryMaterialStore materials;
    @Autowired
    private InMemoryIndexStore index;
    @Autowired
    private InMemoryRecordStore records;
    @Autowired
    private InMemoryArtifactIndexStore artifactIndex;
    @Autowired
    private IndexCount count;
    @Autowired
    private IndexReconcile reconcile;
    @Autowired
    private ArtifactIndexReconcile artifactReconcile;
    @Autowired
    private ReservedAccount reservedAccount;
    @Autowired
    private Vault vault;
    @Autowired
    private MutableClock clock;

    private final HttpClient client = HttpClient.newHttpClient();
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
    private final Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);

    record Gm(UUID id, String session, UUID campaign) {
    }

    @BeforeEach
    void stateTheRecipeAndFreeTheIngestionLane() throws Exception {
        // The worker's statement: the first one in this context reconciles (nothing here is under another recipe).
        HttpResponse<String> stated = worker("PUT", "/internal/v1/index-recipe",
                ("{\"indexRecipe\":\"" + RECIPE + "\"}").getBytes(StandardCharsets.UTF_8),
                "Content-Type", "application/json");
        assertThat(stated.statusCode()).as(stated.body()).isEqualTo(204);
        reconcile.settled().get(10, TimeUnit.SECONDS);
        artifactReconcile.settled().get(10, TimeUnit.SECONDS);
        endIngestion();
        logged.list = new java.util.concurrent.CopyOnWriteArrayList<>();
        logged.start();
        root.addAppender(logged);
    }

    @AfterEach
    void detach() {
        root.detachAppender(logged);
        logged.stop();
    }

    @Test
    void aRunListsEachCompleteSourceOnceAndCreatesNothingWhenEveryPointIsThere() throws Exception {
        Gm gm = signUp();
        UUID artifact = indexedArtifact(gm, KAEL);
        // Matrix row "Still indexing": an artifact whose job is unended, a version with an unended index change or
        // with no recipe, is not listed.
        UUID unfinished = created(gm, "{\"recordType\":\"note\",\"name\":\"Lembrete\",\"fields\":[]}");
        UUID ready = indexedVersion(gm, "ready", 3, 2);
        UUID superseded = indexedVersion(gm, "superseded", 1, 0);
        UUID pending = indexedVersion(gm, "ready", 2, 0);
        UUID running = Ids.newId();
        jobs.rows.put(running, job(running, gm.id(), "index.change", "running", clock.instant()));
        index.changes.put(running, new IndexChangeRow(running, gm.id(), pending, 0, 1, null, 1));
        UUID unindexed = version(gm, "ready", 1, 0, null);

        assertThat(count.count()).isPositive();

        JobRow countJob = onlyCountJob(gm);
        assertThat(countJob.lane()).isEqualTo("ingestion");
        assertThat(OPEN).contains(countJob.state());
        // No second job while one is unended.
        count.count();
        assertThat(countJobs(gm)).containsExactly(countJob.id());

        offer(countJob.id());
        JsonNode claim = claim(countJob.id());
        assertThat(claim.path("kind").asString()).isEqualTo("index.count");
        JsonNode input = claim.path("input");
        assertThat(fieldNames(input)).containsExactlyInAnyOrder("owner", "sources");
        assertThat(input.path("owner").asString()).isEqualTo(gm.id().toString());
        assertThat(texts(input.path("sources"))).containsExactlyInAnyOrder(ready.toString(), superseded.toString(),
                artifact.toString()).doesNotContain(pending.toString(), unindexed.toString(), unfinished.toString());
        Set<UUID> before = Set.copyOf(jobs.rows.keySet());
        List<IndexChangeRow> changesBefore = changes(ready);

        // Matrix row "All present".
        HttpResponse<String> done = outcome(countJob.id(), claim, "{\"outcome\":\"done\",\"result\":{\"counts\":["
                + count(ready, 3, 2) + "," + count(superseded, 1, 0) + "," + count(artifact, 0, 1) + "]}}");

        assertThat(done.statusCode()).as(done.body()).isEqualTo(204);
        assertThat(jobs.rows.get(countJob.id()).state()).isEqualTo("done");
        assertThat(jobs.rows.keySet()).isEqualTo(before);
        assertThat(changes(ready)).isEqualTo(changesBefore);
        assertThat(materials.versions.get(ready).indexRecipe()).isEqualTo(RECIPE);
        assertThat(countRows.of(countJob.id(), gm.id())).isEmpty();
        assertThat(logged.list).filteredOn(event -> "index.count_done".equals(event.getFormattedMessage()))
                .singleElement().satisfies(event -> {
                    assertThat(pair(event, "sources")).isEqualTo(3);
                    assertThat(pair(event, "present")).isEqualTo(3);
                    assertThat(pair(event, "indexedAgain")).isEqualTo(0);
                });
        for (ILoggingEvent event : logged.list) {
            String text = event.getFormattedMessage() + " " + event.getKeyValuePairs();
            assertThat(text).doesNotContain("Kael").doesNotContain("Forjada").doesNotContain("Lembrete");
        }
    }

    @Test
    void aSourceShortOfPointsIsIndexedAgainAndOneShortOfRecordPointsOnlyGetsItsRecordsRunsAgain() throws Exception {
        Gm gm = signUp();
        UUID emptied = indexedVersion(gm, "ready", 2, 1);
        UUID recordsLost = indexedVersion(gm, "ready", 2, 2);
        UUID extra = indexedVersion(gm, "superseded", 1, 0);
        UUID artifact = indexedArtifact(gm, KAEL);
        List<IndexChangeRow> recordsLostBefore = changes(recordsLost);
        List<IndexChangeRow> extraBefore = changes(extra);
        ArtifactIndexRow artifactBefore = onlyArtifactRow(artifact);

        JsonNode claim = claimedCount(gm);
        // Matrix rows "Qdrant emptied", "Records lost" and "Extra points".
        HttpResponse<String> done = outcome(onlyCountJob(gm).id(), claim, "{\"outcome\":\"done\",\"result\":{\"counts\":["
                + count(emptied, 0, 0) + "," + count(recordsLost, 2, 1) + "," + count(extra, 5, 3) + ","
                + count(artifact, 0, 0) + "]}}");
        assertThat(done.statusCode()).as(done.body()).isEqualTo(204);

        // The emptied version: a new set, a passages run and a records run, its recipe cleared until they are done.
        assertThat(changes(emptied)).hasSize(2).allSatisfy(change -> {
            assertThat(change.recipe()).isNull();
            assertThat(jobs.rows.get(change.jobId()).kind()).isEqualTo("index.change");
            assertThat(OPEN).contains(jobs.rows.get(change.jobId()).state());
        }).extracting(IndexChangeRow::records).containsExactly(false, true);
        assertThat(materials.versions.get(emptied).indexRecipe()).isNull();
        // The version that lost record points: only its records run is cut again; its passages run stays.
        List<IndexChangeRow> recordsAfter = changes(recordsLost);
        assertThat(recordsAfter).hasSize(2);
        assertThat(recordsAfter.getFirst()).isEqualTo(recordsLostBefore.getFirst());
        assertThat(recordsAfter.get(1).records()).isTrue();
        assertThat(recordsAfter.get(1).jobId()).isNotEqualTo(recordsLostBefore.get(1).jobId());
        assertThat(OPEN).contains(jobs.rows.get(recordsAfter.get(1).jobId()).state());
        // More points than expected changes nothing.
        assertThat(changes(extra)).isEqualTo(extraBefore);
        assertThat(materials.versions.get(extra).indexRecipe()).isEqualTo(RECIPE);
        // The artifact: a new index job for its newest version.
        ArtifactIndexRow artifactAfter = onlyArtifactRow(artifact);
        assertThat(artifactAfter.jobId()).isNotEqualTo(artifactBefore.jobId());
        assertThat(artifactAfter.number()).isEqualTo(1);
        assertThat(artifactAfter.recipe()).isNull();
        assertThat(jobs.rows.get(artifactAfter.jobId()).kind()).isEqualTo("index.artifact");
        assertThat(logged.list).filteredOn(event -> "index.count_done".equals(event.getFormattedMessage()))
                .singleElement().satisfies(event -> {
                    assertThat(pair(event, "indexedAgain")).isEqualTo(2);
                    assertThat(pair(event, "recordsAgain")).isEqualTo(1);
                    assertThat(pair(event, "present")).isEqualTo(1);
                    assertThat(pair(event, "skipped")).isEqualTo(0);
                });

        // Once the new jobs are done, the next run finds every source complete again and lists it.
        for (UUID source : List.of(emptied, recordsLost)) {
            for (IndexChangeRow change : changes(source)) {
                if (OPEN.contains(jobs.rows.get(change.jobId()).state())) {
                    offer(change.jobId());
                    assertThat(outcome(change.jobId(), claim(change.jobId()), "{\"outcome\":\"done\",\"result\":"
                            + "{\"indexRecipe\":\"" + RECIPE + "\"}}").statusCode()).isEqualTo(204);
                }
            }
        }
        offer(artifactAfter.jobId());
        assertThat(outcome(artifactAfter.jobId(), claim(artifactAfter.jobId()), "{\"outcome\":\"done\",\"result\":"
                + "{\"indexRecipe\":\"" + RECIPE + "\"}}").statusCode()).isEqualTo(204);
        assertThat(materials.versions.get(emptied).indexRecipe()).isEqualTo(RECIPE);
        assertThat(materials.versions.get(recordsLost).indexRecipe()).isEqualTo(RECIPE);
        JsonNode again = claimedCount(gm);
        assertThat(texts(again.path("input").path("sources"))).containsExactlyInAnyOrder(emptied.toString(),
                recordsLost.toString(), extra.toString(), artifact.toString());
    }

    @Test
    void aSourceWhoseIndexChangeEndedAfterTheCountWasCreatedOrThatIsNoLongerCompleteIsSkipped() throws Exception {
        Gm gm = signUp();
        UUID changed = indexedVersion(gm, "ready", 2, 0);
        UUID discarded = indexedVersion(gm, "ready", 1, 0);
        UUID artifact = indexedArtifact(gm, KAEL);
        JsonNode claim = claimedCount(gm);
        UUID countJob = onlyCountJob(gm).id();
        // Matrix row "Changed meanwhile": an index change of the version and the artifact's index job end after the
        // count was created (a retry, say); the other version is discarded meanwhile.
        clock.advance(Duration.ofSeconds(5));
        IndexChangeRow change = changes(changed).getFirst();
        jobs.rows.computeIfPresent(change.jobId(), (id, row) -> row.released("done", null, clock.instant()));
        UUID artifactJob = onlyArtifactRow(artifact).jobId();
        jobs.rows.computeIfPresent(artifactJob, (id, row) -> row.released("done", null, clock.instant()));
        VersionRow before = materials.versions.get(discarded);
        materials.versions.put(discarded, new VersionRow(before.id(), before.ownerId(), before.materialId(),
                "discarded", before.format(), before.sizeBytes(), before.createdAt(), clock.instant(), before.pageTotal(),
                before.pipelineVersion(), before.failureCode(), true, before.indexRecipe()));
        Set<UUID> jobsBefore = Set.copyOf(jobs.rows.keySet());

        HttpResponse<String> done = outcome(countJob, claim, "{\"outcome\":\"done\",\"result\":{\"counts\":["
                + count(changed, 0, 0) + "," + count(discarded, 0, 0) + "," + count(artifact, 0, 0) + "]}}");

        assertThat(done.statusCode()).as(done.body()).isEqualTo(204);
        assertThat(jobs.rows.keySet()).isEqualTo(jobsBefore);
        assertThat(changes(changed)).containsExactly(change);
        assertThat(onlyArtifactRow(artifact).jobId()).isEqualTo(artifactJob);
        assertThat(logged.list).filteredOn(event -> "index.count_done".equals(event.getFormattedMessage()))
                .singleElement().satisfies(event -> assertThat(pair(event, "skipped")).isEqualTo(3));

        // The next run compares them again: the changed version and the artifact are listed, the discarded one not.
        clock.advance(Duration.ofSeconds(5));
        JsonNode next = claimedCount(gm);
        assertThat(texts(next.path("input").path("sources"))).containsExactlyInAnyOrder(changed.toString(),
                artifact.toString());
        assertThat(outcome(onlyCountJob(gm).id(), next, "{\"outcome\":\"done\",\"result\":{\"counts\":["
                + count(changed, 0, 0) + "," + count(artifact, 0, 0) + "]}}").statusCode()).isEqualTo(204);
        assertThat(changes(changed)).doesNotContain(change).isNotEmpty();
        assertThat(onlyArtifactRow(artifact).jobId()).isNotEqualTo(artifactJob);
    }

    @Test
    void aResultThatIsNotACountOfEachListedSourceIsRefusedAndCreatesNothing() throws Exception {
        Gm gm = signUp();
        UUID first = indexedVersion(gm, "ready", 2, 0);
        UUID second = indexedVersion(gm, "ready", 1, 0);
        JsonNode claim = claimedCount(gm);
        UUID countJob = onlyCountJob(gm).id();
        Set<UUID> before = Set.copyOf(jobs.rows.keySet());

        // Matrix row "Bad result".
        for (String result : List.of("{}", "{\"counts\":{}}",
                "{\"counts\":[" + count(first, 0, 0) + "]}",
                "{\"counts\":[" + count(first, 0, 0) + "," + count(first, 0, 0) + "]}",
                "{\"counts\":[" + count(first, 0, 0) + "," + count(Ids.newId(), 0, 0) + "]}",
                "{\"counts\":[" + count(first, 0, 0) + "," + count(second, -1, 0) + "]}",
                "{\"counts\":[" + count(first, 0, 0) + "," + count(second, 0, -1) + "]}",
                "{\"counts\":[" + count(first, 0, 0) + ",{\"source\":\"" + second + "\",\"passages\":1.5,\"records\":0}]}",
                "{\"counts\":[" + count(first, 0, 0) + ",{\"source\":\"" + second + "\",\"passages\":\"1\",\"records\":0}]}",
                "{\"counts\":[" + count(first, 0, 0) + ",{\"source\":\"x\",\"passages\":0,\"records\":0}]}",
                "{\"counts\":[" + count(first, 0, 0) + ",{\"passages\":0,\"records\":0}]}")) {
            HttpResponse<String> refused = outcome(countJob, claim, "{\"outcome\":\"done\",\"result\":" + result + "}");
            assertThat(refused.statusCode()).as(result).isEqualTo(400);
            assertThat(json(refused).path("code").asString()).isEqualTo("job.result_invalid");
        }
        assertThat(logged.list).filteredOn(event -> "job.result_invalid".equals(event.getFormattedMessage()))
                .hasSize(11).allSatisfy(event -> assertThat(pair(event, "reason")).isEqualTo("index.count_invalid"));
        assertThat(jobs.rows.keySet()).isEqualTo(before);
        assertThat(jobs.rows.get(countJob).state()).isEqualTo("running");
        assertThat(materials.versions.get(first).indexRecipe()).isEqualTo(RECIPE);
        assertThat(countRows.of(countJob, gm.id())).hasSize(2);

        // The same counts as one valid result are taken.
        assertThat(outcome(countJob, claim, "{\"outcome\":\"done\",\"result\":{\"counts\":[" + count(second, 1, 0)
                + "," + count(first, 0, 0) + "]}}").statusCode()).isEqualTo(204);
        assertThat(changes(first)).allSatisfy(change -> assertThat(change.recipe()).isNull());
    }

    @Test
    void aCountQdrantFailsIsRetriedAndOneAWorkerWithoutTheHandlerFailsLeavesTheNextRunANewOne() throws Exception {
        Gm gm = signUp();
        UUID version = indexedVersion(gm, "ready", 1, 0);
        JsonNode claim = claimedCount(gm);
        UUID countJob = onlyCountJob(gm).id();

        // Matrix row "Qdrant down": the worker's retryable code; the job waits for its next attempt, its rows kept.
        assertThat(outcome(countJob, claim, "{\"outcome\":\"failed\",\"code\":\"index.store_unavailable\"}")
                .statusCode()).isEqualTo(204);
        assertThat(jobs.rows.get(countJob).state()).isEqualTo("waiting");
        assertThat(countRows.of(countJob, gm.id())).hasSize(1);
        count.count();
        assertThat(countJobs(gm)).containsExactly(countJob);

        // Matrix row "Old worker": a worker without the handler fails every attempt with worker.unknown_kind.
        while (OPEN.contains(jobs.rows.get(countJob).state())) {
            offer(countJob);
            assertThat(outcome(countJob, claim(countJob), "{\"outcome\":\"failed\",\"code\":\"worker.unknown_kind\"}")
                    .statusCode()).isEqualTo(204);
        }
        assertThat(jobs.rows.get(countJob).state()).isEqualTo("failed");
        assertThat(countRows.of(countJob, gm.id())).isEmpty();
        assertThat(logged.list).filteredOn(event -> "index.count_failed".equals(event.getFormattedMessage()))
                .singleElement().satisfies(event -> {
                    assertThat(pair(event, "code")).isEqualTo("worker.unknown_kind");
                    assertThat(pair(event, "jobId")).isEqualTo(countJob);
                });
        assertThat(materials.versions.get(version).indexRecipe()).isEqualTo(RECIPE);

        // The next run creates a new one.
        count.count();
        assertThat(countJobs(gm)).hasSize(2).contains(countJob);
    }

    @Test
    void anOwnerWithMoreThanFiveHundredCompleteSourcesGetsOneJobPerFiveHundred() throws Exception {
        Gm gm = signUp();
        List<UUID> versions = IntStream.range(0, IndexCount.MAX_SOURCES + 1)
                .mapToObj(i -> version(gm, "ready", 0, 0, RECIPE)).toList();

        count.count();

        List<UUID> created = countJobs(gm);
        assertThat(created).hasSize(2);
        List<List<UUID>> listed = created.stream().map(job -> countRows.of(job, gm.id()).stream()
                .map(row -> row.sourceId()).toList()).sorted((a, b) -> b.size() - a.size()).toList();
        assertThat(listed.get(0)).hasSize(IndexCount.MAX_SOURCES);
        assertThat(listed.get(1)).hasSize(1);
        assertThat(listed.stream().flatMap(List::stream).toList()).containsExactlyInAnyOrderElementsOf(versions);
    }

    @Test
    void aVersionGivenAnUnendedIndexChangeAfterTheListingIsSkippedAndOneWithNoPassageShortOfRecordsIsIndexedAgain()
            throws Exception {
        Gm gm = signUp();
        UUID reconciling = indexedVersion(gm, "ready", 2, 1);
        UUID recordsOnly = indexedVersion(gm, "ready", 0, 2);
        JsonNode claim = claimedCount(gm);
        UUID countJob = onlyCountJob(gm).id();
        // After the listing, a records-only reconcile gives the version a new open records run; its recipe stays.
        UUID open = Ids.newId();
        jobs.rows.put(open, job(open, gm.id(), "index.change", "waiting", clock.instant()));
        index.changes.put(open, new IndexChangeRow(open, gm.id(), reconciling, 1, 1, null, 0, true));
        List<IndexChangeRow> reconcilingBefore = changes(reconciling);
        List<IndexChangeRow> recordsOnlyBefore = changes(recordsOnly);

        HttpResponse<String> done = outcome(countJob, claim, "{\"outcome\":\"done\",\"result\":{\"counts\":["
                + count(reconciling, 0, 0) + "," + count(recordsOnly, 0, 0) + "]}}");

        assertThat(done.statusCode()).as(done.body()).isEqualTo(204);
        assertThat(changes(reconciling)).isEqualTo(reconcilingBefore);
        assertThat(materials.versions.get(reconciling).indexRecipe()).isEqualTo(RECIPE);
        // No passage and its records short: reconcile replaces the whole set, so it counts as indexed again.
        assertThat(changes(recordsOnly)).isNotEmpty().doesNotContainAnyElementsOf(recordsOnlyBefore)
                .allSatisfy(change -> assertThat(OPEN).contains(jobs.rows.get(change.jobId()).state()));
        assertThat(logged.list).filteredOn(event -> "index.count_done".equals(event.getFormattedMessage()))
                .singleElement().satisfies(event -> {
                    assertThat(pair(event, "skipped")).isEqualTo(1);
                    assertThat(pair(event, "indexedAgain")).isEqualTo(1);
                    assertThat(pair(event, "recordsAgain")).isEqualTo(0);
                });
    }

    @Test
    void anArtifactDeletedOrGivenANewIndexJobAfterTheListingIsSkippedAndADeletedOneIsNotListedAgain() throws Exception {
        Gm gm = signUp();
        UUID deleted = indexedArtifact(gm, KAEL);
        UUID busy = indexedArtifact(gm, "{\"recordType\":\"note\",\"name\":\"Lembrete\",\"fields\":[]}");
        JsonNode claim = claimedCount(gm);
        UUID countJob = onlyCountJob(gm).id();
        ArtifactIndexRow deletedRow = onlyArtifactRow(deleted);
        HttpResponse<String> deleting = send(gm, "DELETE", "/api/v1/campaigns/" + gm.campaign() + "/artifacts/"
                + deleted, null);
        assertThat(deleting.statusCode()).as(deleting.body()).isEqualTo(202);
        // The other artifact gets a new running index job of its newest version meanwhile.
        ArtifactIndexRow busyRow = onlyArtifactRow(busy);
        UUID running = Ids.newId();
        jobs.rows.put(running, job(running, gm.id(), "index.artifact", "running", clock.instant()));
        artifactIndex.rows.put(running, new ArtifactIndexRow(running, gm.id(), busy, busyRow.number(), null, 0,
                clock.instant()));
        Set<UUID> jobsBefore = Set.copyOf(jobs.rows.keySet());

        HttpResponse<String> done = outcome(countJob, claim, "{\"outcome\":\"done\",\"result\":{\"counts\":["
                + count(deleted, 0, 0) + "," + count(busy, 0, 0) + "]}}");

        assertThat(done.statusCode()).as(done.body()).isEqualTo(204);
        assertThat(jobs.rows.keySet()).isEqualTo(jobsBefore);
        assertThat(artifactIndex.rows.get(deletedRow.jobId())).isEqualTo(deletedRow);
        assertThat(artifactIndex.rows.values()).filteredOn(row -> row.recordId().equals(busy))
                .extracting(ArtifactIndexRow::jobId).containsExactlyInAnyOrder(busyRow.jobId(), running);
        assertThat(logged.list).filteredOn(event -> "index.count_done".equals(event.getFormattedMessage()))
                .singleElement().satisfies(event -> assertThat(pair(event, "skipped")).isEqualTo(2));

        // The next run (the running job ended meanwhile) lists the busy artifact again, never the deleted one.
        JsonNode next = claimedCount(gm);
        assertThat(texts(next.path("input").path("sources"))).containsExactly(busy.toString());
    }

    @Test
    void theReservedSampleLibraryOwnerIsCountedLikeAnyOther() {
        UUID reserved = reservedAccount.ensure();
        Gm sample = new Gm(reserved, null, null);
        UUID version = indexedVersion(sample, "ready", 1, 0);
        endIngestion();

        count.count();

        assertThat(countRows.of(onlyCountJob(sample).id(), reserved)).extracting(IndexCountSourceRow::sourceId)
                .contains(version);
    }

    @Test
    void oneOwnersUnendedCountJobLeavesAnotherOwnersNewJobAlone() throws Exception {
        Gm first = signUp();
        Gm second = signUp();
        indexedVersion(first, "ready", 1, 0);
        UUID secondVersion = indexedVersion(second, "ready", 1, 0);
        endIngestion();
        count.count();
        UUID firstJob = onlyCountJob(first).id();
        UUID secondJob = onlyCountJob(second).id();
        // The second owner's count ends; the first one's stays unended.
        offer(secondJob);
        assertThat(outcome(secondJob, claim(secondJob), "{\"outcome\":\"done\",\"result\":{\"counts\":["
                + count(secondVersion, 1, 0) + "]}}").statusCode()).isEqualTo(204);

        count.count();

        assertThat(countJobs(first)).containsExactly(firstJob);
        assertThat(countJobs(second)).hasSize(2).contains(secondJob);
        assertThat(OPEN).contains(jobs.rows.get(firstJob).state());
    }

    // --- fixtures

    /** A material version of the GM in {@code state}, indexed under the recipe: its passages and records, each run done. */
    private UUID indexedVersion(Gm gm, String state, int passages, int recordCount) {
        UUID version = version(gm, state, passages, recordCount, RECIPE);
        Instant ended = clock.instant().minusSeconds(60);
        if (passages > 0) {
            UUID job = Ids.newId();
            jobs.rows.put(job, job(job, gm.id(), "index.change", "done", ended));
            index.changes.put(job, new IndexChangeRow(job, gm.id(), version, 0, passages - 1, RECIPE, 0, false));
        }
        if (recordCount > 0) {
            UUID job = Ids.newId();
            jobs.rows.put(job, job(job, gm.id(), "index.change", "done", ended));
            index.changes.put(job, new IndexChangeRow(job, gm.id(), version, 1, 1, RECIPE, 0, true));
        }
        return version;
    }

    /** A material version of the GM with its passages and records (all on page 1), and no index change. */
    private UUID version(Gm gm, String state, int passages, int recordCount, String recipe) {
        UUID material = Ids.newId();
        UUID version = Ids.newId();
        Instant at = clock.instant();
        materials.materials.put(material, new MaterialRow(material, gm.id(), new byte[] {1}, at));
        materials.versions.put(version, new VersionRow(version, gm.id(), material, state, "pdf", 1L, at, at, 1, "8",
                null, false, recipe));
        List<UUID> passageIds = new ArrayList<>();
        for (int ordinal = 0; ordinal < passages; ordinal++) {
            UUID passage = Ids.newId();
            passageIds.add(passage);
            materials.passages.put(passage, new PassageRow(passage, gm.id(), version, ordinal, 1, new byte[] {1},
                    new byte[] {1}, at));
        }
        for (int ordinal = 0; ordinal < recordCount; ordinal++) {
            UUID record = Ids.newId();
            records.records.put(record, new RecordRow(record, gm.id(), version, ordinal, 1, "spell", new byte[] {1},
                    null, new byte[] {1}, passageIds.isEmpty() ? List.of(Ids.newId()) : passageIds, at));
        }
        return version;
    }

    /** An artifact of the GM's campaign whose index job is done under the recipe. */
    private UUID indexedArtifact(Gm gm, String body) throws Exception {
        UUID artifact = created(gm, body);
        UUID job = onlyArtifactRow(artifact).jobId();
        offer(job);
        assertThat(outcome(job, claim(job), "{\"outcome\":\"done\",\"result\":{\"indexRecipe\":\"" + RECIPE + "\"}}")
                .statusCode()).isEqualTo(204);
        return artifact;
    }

    private UUID created(Gm gm, String body) throws Exception {
        endIngestion();
        HttpResponse<String> created = send(gm, "POST", "/api/v1/campaigns/" + gm.campaign() + "/artifacts", body);
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        return UUID.fromString(json(created).path("id").asString());
    }

    private static JobRow job(UUID id, UUID owner, String kind, String state, Instant at) {
        return new JobRow(id, owner, kind, "ingestion", state, 1, "0af7651916cd43dd8448eb211c80319c", at, null, null,
                null, null, null, at, at, null, null, null);
    }

    /** A run of the count, then the GM's one count job offered and claimed. */
    private JsonNode claimedCount(Gm gm) throws Exception {
        endIngestion();
        count.count();
        UUID job = onlyCountJob(gm).id();
        offer(job);
        return claim(job);
    }

    private JobRow onlyCountJob(Gm gm) {
        List<JobRow> open = countJobs(gm).stream().map(jobs.rows::get).filter(row -> OPEN.contains(row.state())).toList();
        assertThat(open).as("the open index.count jobs of %s", gm.id()).hasSize(1);
        return open.getFirst();
    }

    private List<UUID> countJobs(Gm gm) {
        return jobs.rows.values().stream().filter(row -> row.ownerId().equals(gm.id())
                && row.kind().equals("index.count")).map(JobRow::id).toList();
    }

    private List<IndexChangeRow> changes(UUID version) {
        return index.changes.values().stream().filter(row -> row.versionId().equals(version))
                .sorted(java.util.Comparator.comparing(IndexChangeRow::records)
                        .thenComparingInt(IndexChangeRow::firstOrdinal)).toList();
    }

    private ArtifactIndexRow onlyArtifactRow(UUID artifact) {
        List<ArtifactIndexRow> rows = artifactIndex.rows.values().stream().filter(row -> row.recordId().equals(artifact))
                .toList();
        assertThat(rows).as("the index rows of %s", artifact).hasSize(1);
        return rows.getFirst();
    }

    private static String count(UUID source, long passages, long recordPoints) {
        return "{\"source\":\"" + source + "\",\"passages\":" + passages + ",\"records\":" + recordPoints + "}";
    }

    private static Object pair(ILoggingEvent event, String key) {
        Object value = event.getKeyValuePairs().stream().filter(pair -> pair.key.equals(key)).findFirst()
                .orElseThrow(() -> new AssertionError("no " + key)).value;
        return value instanceof Integer || value instanceof Long ? ((Number) value).intValue() : value;
    }

    /** Every open ingestion job of an earlier test or step cancelled, so the next one created is offered at once. */
    private void endIngestion() {
        jobs.rows.replaceAll((id, row) -> row.lane().equals("ingestion") && OPEN.contains(row.state())
                ? row.released("cancelled", null, row.updatedAt()) : row);
    }

    /** The job offered, as the ingestion lane would once the jobs ahead of it ended. */
    private void offer(UUID jobId) {
        jobs.rows.computeIfPresent(jobId, (id, row) -> row.state().equals("waiting") ? row.offered(row.updatedAt())
                : row);
    }

    private JsonNode claim(UUID jobId) throws Exception {
        HttpResponse<String> claimed = worker("POST", "/internal/v1/jobs/" + jobId + "/claims", null);
        assertThat(claimed.statusCode()).as(claimed.body()).isEqualTo(201);
        return json(claimed);
    }

    private HttpResponse<String> outcome(UUID jobId, JsonNode claim, String body) throws Exception {
        return worker("POST", "/internal/v1/jobs/" + jobId + "/claims/" + claim.path("claimId").asString()
                + "/outcome", body.getBytes(StandardCharsets.UTF_8), "Content-Type", "application/json", "X-Job-Grant",
                claim.path("grant").asString());
    }

    private HttpResponse<String> worker(String method, String path, byte[] body, String... headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri(path))
                .header("Authorization", "Bearer " + WORKER_CREDENTIAL)
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofByteArray(body));
        if (headers.length > 0) {
            request.headers(headers);
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static List<String> fieldNames(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.propertyNames().forEach(names::add);
        return names;
    }

    private static List<String> texts(JsonNode array) {
        List<String> found = new ArrayList<>();
        array.forEach(item -> found.add(item.asString()));
        return found;
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private HttpResponse<String> send(Gm gm, String method, String path, String json) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri(path)).header("Authorization", "Bearer " + CREDENTIAL)
                .header("X-Session-Token", gm.session());
        if (json == null) {
            request.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            request.header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(json));
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private Gm signUp() throws Exception {
        String sub = "cnt-" + UUID.randomUUID();
        JsonNode started = json(post("/api/v1/sign-in/google", null));
        String state = null;
        for (String pair : URI.create(started.path("authorizationUrl").asString()).getRawQuery().split("&")) {
            String[] parts = pair.split("=", 2);
            if (parts[0].equals("state")) {
                state = URLDecoder.decode(parts[1], StandardCharsets.UTF_8);
            }
        }
        Map<String, Object> callback = new LinkedHashMap<>();
        callback.put("attemptToken", started.path("attemptToken").asString());
        callback.put("state", state);
        callback.put("code", "stand-in." + sub + ".gm@example.test");
        assertThat(json(post("/api/v1/sign-in/google/callback", callback)).path("outcome").asString())
                .isEqualTo("username_required");
        Map<String, Object> complete = new LinkedHashMap<>();
        complete.put("attemptToken", started.path("attemptToken").asString());
        complete.put("username", "u" + sub.substring(sub.length() - 12).replace("-", "_"));
        complete.put("termsAccepted", true);
        HttpResponse<String> response = post("/api/v1/sign-in/complete", complete);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        AccountRow row = accounts.findByGoogleIdFingerprint(vault.fingerprint("account", "google_id", sub)).orElseThrow();
        String session = json(response).path("sessionToken").asString();
        StarterLibrary.create(uri(""), CREDENTIAL, session);
        JsonNode campaign = json(client.send(HttpRequest.newBuilder(uri("/api/v1/campaigns/current"))
                .header("Authorization", "Bearer " + CREDENTIAL).header("X-Session-Token", session).GET().build(),
                HttpResponse.BodyHandlers.ofString()));
        return new Gm(row.id(), session, UUID.fromString(campaign.path("id").asString()));
    }

    private HttpResponse<String> post(String path, Map<String, Object> body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri(path)).header("Authorization", "Bearer " + CREDENTIAL);
        if (body == null) {
            request.POST(HttpRequest.BodyPublishers.noBody());
        } else {
            request.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static JsonNode json(HttpResponse<String> response) {
        return JSON.readTree(response.body());
    }
}
