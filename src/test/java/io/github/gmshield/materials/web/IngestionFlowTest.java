package io.github.gmshield.materials.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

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
import io.github.gmshield.audit.data.AuditStore;
import io.github.gmshield.audit.data.InMemoryAuditStore;
import io.github.gmshield.jobs.data.InMemoryJobStorage;
import io.github.gmshield.jobs.data.InMemoryJobStream;
import io.github.gmshield.jobs.data.JobMemoryStores;
import io.github.gmshield.jobs.data.JobRow;
import io.github.gmshield.jobs.service.JobSweep;
import io.github.gmshield.knowledge.data.InMemoryRecordStore;
import io.github.gmshield.knowledge.data.TermAliasRow;
import io.github.gmshield.knowledge.data.TermRow;
import io.github.gmshield.knowledge.data.ProposalAdviceRow;
import io.github.gmshield.knowledge.data.ProposalRow;
import io.github.gmshield.knowledge.data.InMemoryKnowledgeStore;
import io.github.gmshield.knowledge.data.InMemoryOntologyStore;
import io.github.gmshield.knowledge.data.RecordRow;
import io.github.gmshield.library.web.StarterLibrary;
import io.github.gmshield.limits.data.AbuseEventStore;
import io.github.gmshield.limits.data.InMemoryUsageStore;
import io.github.gmshield.materials.service.ExtractedRecords;
import io.github.gmshield.library.data.LibraryTestStores;
import io.github.gmshield.materials.data.InMemoryIndexStore;
import io.github.gmshield.materials.data.InMemoryMaterialStore;
import io.github.gmshield.materials.data.IndexChangeRow;
import io.github.gmshield.materials.data.IndexRemovalRow;
import io.github.gmshield.materials.data.MaterialRow;
import io.github.gmshield.materials.data.InMemoryUploadStorage;
import io.github.gmshield.materials.data.MaterialTestStores;
import io.github.gmshield.materials.data.OutlineRow;
import io.github.gmshield.materials.data.PageRangeRow;
import io.github.gmshield.materials.data.PageViewRow;
import io.github.gmshield.materials.data.PassageRow;
import io.github.gmshield.materials.data.StepRow;
import io.github.gmshield.materials.data.UploadRow;
import io.github.gmshield.materials.data.VersionFileRow;
import io.github.gmshield.materials.data.VersionRow;
import io.github.gmshield.materials.service.IndexReconcile;
import io.github.gmshield.materials.service.IndexRetrySweep;
import io.github.gmshield.materials.service.Materials;
import io.github.gmshield.materials.service.ScopeReads;
import io.github.gmshield.materials.service.TestMaterials;
import io.github.gmshield.shared.service.Ids;
import io.github.gmshield.shared.service.OwnerContext;
import io.github.gmshield.shared.service.TraceContext;
import io.github.gmshield.vault.data.DataKeyStore;
import io.github.gmshield.vault.data.InMemoryDataKeyStore;
import io.github.gmshield.vault.service.Binding;
import io.github.gmshield.vault.service.FileStore;
import io.github.gmshield.vault.service.Vault;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HexFormat;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Story 1.15 without a database or Redis: every backend row of the I/O matrix, from the GM's upload through the
 * worker's claim, its input and outputs and its report, to what the GM reads. The chain, the version's states, the
 * adopted files, the raw upload's removal, the failures and the step cap. Story 1.16 too: triage and layout steps, the
 * page ranges and their refusals, {@code pages.done}, the end of the chain, a retried and a re-offered step, the
 * restart on a pipeline change, a text upload's step, and the cross-owner test of the page ranges. Story 1.17: OCR
 * steps over a scanned and a mixed PDF, the page counts by layer and outcome the GM reads, and two owners' scans
 * offered in turn. Story 1.18: the held step over every text file, its job once every page has an outcome, its claim
 * input and text inputs, the passages and outline it reports (refused when invalid, replaced when reported again), a
 * failure or a restart ending it, and the cross-owner test of passages and outlines. Story 1.19: the page views a
 * reading report carries (refused when invalid, removed by a restart), each page served on the review ground with its
 * passages and its picture, and the cross-owner test of pages and pictures. The same tables against PostgreSQL are in
 * {@code IngestionIntegrationTest}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "GMSHIELD_MODE=test")
@ActiveProfiles({"test-mode", "unit"})
class IngestionFlowTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String CREDENTIAL = "gmshield-test-mode-frontend-credential-not-a-secret";
    private static final String WORKER_CREDENTIAL = "gmshield-test-mode-worker-credential-not-a-secret";
    private static final String TUS = "1.0.0";
    private static final int MIB = 1024 * 1024;

    @TestConfiguration
    @Import({LibraryTestStores.class, MaterialTestStores.class, JobMemoryStores.class})
    static class Stores {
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
        SessionStore inMemorySessions() {
            return new InMemorySessionStore(java.time.Clock.systemUTC());
        }

        @Bean
        @Primary
        AuditStore inMemoryAudit() {
            return new InMemoryAuditStore();
        }

        @Bean
        @Primary
        InMemoryUsageStore inMemoryUsage() {
            return new InMemoryUsageStore();
        }
    }

    @Value("${local.server.port}")
    private int port;
    @Autowired
    private InMemoryAccountStore accounts;
    @Autowired
    private InMemoryUploadStorage uploads;
    @Autowired
    private InMemoryMaterialStore materials;
    @Autowired
    private InMemoryJobStorage jobs;
    @Autowired
    private InMemoryJobStream stream;
    @Autowired
    private JobSweep sweep;
    @Autowired
    private FileStore files;
    @Autowired
    private Vault vault;
    @Autowired
    private PlatformTransactionManager transactions;
    @Autowired
    private Materials reads;
    @Autowired
    private io.github.gmshield.materials.service.UploadSweep uploadSweep;

    private final HttpClient client = HttpClient.newHttpClient();
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
    private final Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);

    record Gm(UUID id, String session) {
    }

    /** A completed upload: its material, version, raw upload and first step's job. */
    record Uploaded(String materialId, UUID versionId, UUID uploadId, UUID jobId) {
    }

    @BeforeEach
    void startLog() {
        // One ingestion job at a time across every test: end whatever an earlier test left offered or running.
        endEveryUnendedJob();
        stream.clear();
        // Server and background threads log while a test reads the list: a copy-on-write list never throws
        // ConcurrentModificationException there (an ArrayList did, in a develop run of ConversationFlowTest).
        logged.list = new java.util.concurrent.CopyOnWriteArrayList<>();
        logged.start();
        root.addAppender(logged);
    }

    @AfterEach
    void stopLog() {
        root.detachAppender(logged);
        logged.stop();
    }

    // --- the chain's start

    @Test
    void aCompletedPdfWaitsWithOneCleanStepOfferedUnderTheTraceOfItsCompletion() throws Exception {
        Gm gm = signUp();
        String trace = TraceContext.newTraceId();
        byte[] content = pdf(5 * MIB + 77);

        Uploaded uploaded = upload(gm, content, "Livro.pdf", trace);

        assertThat(materials.versions.get(uploaded.versionId()).state()).isEqualTo("waiting");
        List<StepRow> steps = steps(uploaded.versionId());
        assertThat(steps).singleElement().satisfies(step -> {
            assertThat(step.stage()).isEqualTo("clean");
            assertThat(step.firstPage()).isNull();
            assertThat(step.inputFileId()).isEqualTo(uploaded.uploadId());
            assertThat(step.ownerId()).isEqualTo(gm.id());
        });
        JobRow job = jobs.row(uploaded.jobId());
        assertThat(job.kind()).isEqualTo("ingestion");
        assertThat(job.lane()).isEqualTo("ingestion");
        assertThat(job.ownerId()).isEqualTo(gm.id());
        assertThat(job.state()).isEqualTo("offered");
        assertThat(job.traceId()).isEqualTo(trace);
        assertThat(stream.offered("gmshield:work:ingestion")).containsExactly(uploaded.jobId());
        assertThat(state(gm, uploaded)).isEqualTo("waiting");

        // The first claim: the version is processing, and the worker reads the raw file through its input.
        JsonNode claim = claim(uploaded.jobId());
        assertThat(claim.path("kind").asString()).isEqualTo("ingestion");
        assertThat(claim.path("input").path("stage").asString()).isEqualTo("clean");
        assertThat(claim.path("input").path("format").asString()).isEqualTo("pdf");
        assertThat(claim.path("input").path("input").asString()).isEqualTo("source");
        assertThat(claim.path("input").path("versionId").asString()).isEqualTo(uploaded.versionId().toString());
        assertThat(claim.path("input").has("firstPage")).isFalse();
        assertThat(materials.versions.get(uploaded.versionId()).state()).isEqualTo("processing");
        HttpResponse<byte[]> input = input(uploaded.jobId(), claim, "source");
        assertThat(input.statusCode()).isEqualTo(200);
        assertThat(input.headers().firstValue("Content-Type").orElseThrow()).startsWith("application/octet-stream");
        assertThat(input.headers().firstValueAsLong("Content-Length")).hasValue(content.length);
        assertThat(input.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        assertThat(input.body()).isEqualTo(content);
        assertThat(input(uploaded.jobId(), claim, "other").statusCode()).isEqualTo(404);
        JsonNode read = json(get(gm, "/api/v1/materials/" + uploaded.materialId()));
        assertThat(read.path("state").asString()).isEqualTo("processing");
        assertThat(read.has("pages")).isFalse();
        assertThat(read.has("failure")).isFalse();

        // Every backend line about the job carries the completion's trace id.
        List<ILoggingEvent> lines = logged.list.stream().filter(event -> event.getKeyValuePairs() != null
                && event.getKeyValuePairs().stream().anyMatch(pair -> pair.key.equals("jobId")
                && uploaded.jobId().toString().equals(String.valueOf(pair.value)))).toList();
        assertThat(lines).extracting(ILoggingEvent::getMessage)
                .contains("job.created", "ingestion.step_created", "job.offered", "job.claimed", "ingestion.processing");
        assertThat(lines).allSatisfy(event -> assertThat(event.getMDCPropertyMap().get("traceId")).isEqualTo(trace));
    }

    @Test
    void aTextOrMarkdownUploadGetsOneTextStepOverItsRawFileAndALoneImageIsASetOfOne() throws Exception {
        Gm gm = signUp();
        byte[] text = "Regras da casa\n".repeat(400).getBytes(StandardCharsets.UTF_8);
        for (String name : List.of("notas.txt", "notas.md")) {
            Uploaded uploaded = upload(gm, text, name, null);
            assertThat(steps(uploaded.versionId())).singleElement().satisfies(step -> {
                assertThat(step.stage()).isEqualTo("text");
                assertThat(step.firstPage()).isNull();
                assertThat(step.inputFileId()).isEqualTo(uploaded.uploadId());
            });
            assertThat(state(gm, uploaded)).isEqualTo("waiting");
            // One ingestion job at a time: this one ends before the next upload's is offered.
            jobs.rows.computeIfPresent(uploaded.jobId(), (id, row) -> row.released("cancelled", null, row.updatedAt()));
        }
        // Story 1.21: an image sent alone is a set of one, started at its completion like a PDF.
        byte[] map = png(6000);
        Uploaded image = upload(gm, map, "mapa.png", null);
        assertThat(steps(image.versionId())).singleElement().satisfies(step -> {
            assertThat(step.stage()).isEqualTo("images");
            assertThat(step.firstPage()).isNull();
            assertThat(step.inputFileId()).isEqualTo(image.uploadId());
        });
        assertThat(state(gm, image)).isEqualTo("waiting");
        VersionRow version = materials.versions.get(image.versionId());
        assertThat(version.format()).isEqualTo("images");
        assertThat(version.sizeBytes()).isEqualTo(map.length);
        JsonNode claim = claim(image.jobId());
        assertThat(claim.path("input").path("stage").asString()).isEqualTo("images");
        assertThat(claim.path("input").path("format").asString()).isEqualTo("images");
        assertThat(claim.path("input").path("input").asString()).isEqualTo("images");
        assertThat(claim.path("input").path("inputs")).singleElement().satisfies(item -> {
            assertThat(item.path("name").asString()).isEqualTo("image-" + image.uploadId());
            assertThat(item.path("format").asString()).isEqualTo("png");
        });
        assertThat(input(image.jobId(), claim, "image-" + image.uploadId()).body()).isEqualTo(map);
        assertThat(input(image.jobId(), claim, "source").statusCode()).isEqualTo(404);
    }

    // --- a done clean step

    @Test
    void aDoneCleanStepRecordsTheOriginalItsBatchesAndThePageTotalAndRemovesTheRawUpload() throws Exception {
        Gm gm = signUp();
        byte[] content = pdf(2 * MIB);
        Uploaded uploaded = upload(gm, content, "Livro.pdf", null);
        JsonNode claim = claim(uploaded.jobId());
        byte[] cleaned = pdf(5 * MIB + 3);
        byte[] first = pdf(3000);
        byte[] second = pdf(2000);
        UUID original = output(uploaded.jobId(), claim, cleaned);
        UUID batch1 = output(uploaded.jobId(), claim, first);
        UUID batch2 = output(uploaded.jobId(), claim, second);

        HttpResponse<String> reported = outcome(uploaded.jobId(), claim, "{\"outcome\":\"done\",\"result\":{"
                + "\"pipelineVersion\":\"1\",\"pageTotal\":25,\"original\":{\"fileId\":\"" + original + "\"},"
                + "\"batches\":[{\"fileId\":\"" + batch1 + "\",\"firstPage\":1,\"lastPage\":20},"
                + "{\"fileId\":\"" + batch2 + "\",\"firstPage\":21,\"lastPage\":25}],\"next\":[]}}");

        assertThat(reported.statusCode()).as(reported.body()).isEqualTo(204);
        VersionRow version = materials.versions.get(uploaded.versionId());
        assertThat(version.state()).isEqualTo("processing");
        assertThat(version.pageTotal()).isEqualTo(25);
        assertThat(version.pipelineVersion()).isEqualTo("1");
        assertThat(version.failureCode()).isNull();
        List<VersionFileRow> stored = OwnerContext.callAs(gm.id(), () -> materials.versionFiles(uploaded.versionId()));
        assertThat(stored).extracting(VersionFileRow::role, VersionFileRow::fileId, VersionFileRow::firstPage,
                        VersionFileRow::lastPage)
                .containsExactly(tuple("original", original, 1, 25),
                        tuple("batch", batch1, 1, 20),
                        tuple("batch", batch2, 21, 25));
        assertThat(stored.getFirst().sizeBytes()).isEqualTo(cleaned.length);
        assertThat(stored.getFirst().pieceCount()).isEqualTo(2);
        assertThat(readBack(gm.id(), original, 2)).isEqualTo(cleaned);
        assertThat(readBack(gm.id(), batch2, 1)).isEqualTo(second);
        // Adopted: no output row is left for the sweep, which leaves the files alone.
        assertThat(jobs.outputs).isEmpty();
        sweep.sweep();
        assertThat(files.fileExists(gm.id(), batch1)).isTrue();
        // The raw upload: marked removing in the report's transaction, its pieces and row gone after the commit.
        assertThat(uploads.rows).doesNotContainKey(uploaded.uploadId());
        assertThat(files.fileExists(gm.id(), uploaded.uploadId())).isFalse();
        assertThat(jobs.row(uploaded.jobId()).state()).isEqualTo("done");
        assertThat(steps(uploaded.versionId())).hasSize(1);

        JsonNode read = json(get(gm, "/api/v1/materials/" + uploaded.materialId()));
        assertThat(read.path("state").asString()).isEqualTo("processing");
        assertThat(read.path("pages").path("done").asInt()).isZero();
        assertThat(read.path("pages").path("total").asInt()).isEqualTo(25);
        assertThat(read.has("failure")).isFalse();
        JsonNode listed = json(get(gm, "/api/v1/materials?state=processing")).path("items").get(0);
        assertThat(listed.path("pages").path("total").asInt()).isEqualTo(25);
    }

    @Test
    void nextStepsWithinTheCapBecomeWaitingIngestionJobsOverTheVersionsFiles() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = upload(gm, pdf(MIB), "Livro.pdf", null);
        JsonNode claim = claim(uploaded.jobId());
        UUID original = output(uploaded.jobId(), claim, pdf(4000));
        UUID batch = output(uploaded.jobId(), claim, pdf(4000));

        HttpResponse<String> reported = outcome(uploaded.jobId(), claim, "{\"outcome\":\"done\",\"result\":{"
                + "\"pipelineVersion\":\"1\",\"pageTotal\":2,\"original\":{\"fileId\":\"" + original + "\"},"
                + "\"batches\":[{\"fileId\":\"" + batch + "\",\"firstPage\":1,\"lastPage\":2}],"
                + "\"next\":[{\"stage\":\"read\",\"firstPage\":1,\"lastPage\":1,\"input\":\"" + batch + "\"},"
                + "{\"stage\":\"read\",\"firstPage\":2,\"lastPage\":2,\"input\":\"" + batch + "\"}]}}");

        assertThat(reported.statusCode()).as(reported.body()).isEqualTo(204);
        List<StepRow> steps = steps(uploaded.versionId());
        assertThat(steps).hasSize(3);
        List<StepRow> next = steps.stream().filter(step -> step.stage().equals("read")).toList();
        assertThat(next).extracting(StepRow::firstPage).containsExactlyInAnyOrder(1, 2);
        assertThat(next).allSatisfy(step -> {
            assertThat(step.inputFileId()).isEqualTo(batch);
            assertThat(jobs.row(step.jobId()).kind()).isEqualTo("ingestion");
            assertThat(jobs.row(step.jobId()).traceId()).isEqualTo(jobs.row(uploaded.jobId()).traceId());
        });
        // One ingestion job at a time: one of them is offered, the other waits.
        assertThat(next.stream().map(step -> jobs.row(step.jobId()).state()).toList())
                .containsExactlyInAnyOrder("offered", "waiting");
        // The next step's claim gets its page range and opens the batch as its input.
        StepRow offered = next.stream().filter(step -> jobs.row(step.jobId()).state().equals("offered")).findFirst()
                .orElseThrow();
        JsonNode nextClaim = claim(offered.jobId());
        assertThat(nextClaim.path("input").path("stage").asString()).isEqualTo("read");
        assertThat(nextClaim.path("input").path("firstPage").asInt()).isEqualTo(offered.firstPage());
        assertThat(nextClaim.path("input").path("pageTotal").asInt()).isEqualTo(2);
        assertThat(nextClaim.path("input").path("pipelineVersion").asString()).isEqualTo("1");
        assertThat(input(offered.jobId(), nextClaim, "source").body()).hasSize(4000);

        // Another page total than the one recorded: refused, nothing changes.
        HttpResponse<String> changedTotal = outcome(offered.jobId(), nextClaim,
                "{\"outcome\":\"done\",\"result\":{\"pipelineVersion\":\"1\",\"pageTotal\":3}}");
        assertThat(changedTotal.statusCode()).isEqualTo(400);
        assertThat(json(changedTotal).path("code").asString()).isEqualTo("job.result_invalid");
        assertThat(jobs.row(offered.jobId()).state()).isEqualTo("running");
        assertThat(materials.versions.get(uploaded.versionId()).pageTotal()).isEqualTo(2);
        assertThat(materials.versions.get(uploaded.versionId()).state()).isEqualTo("processing");
        // Another pipeline version than the chain's first counts as pipeline_changed: the chain restarts.
        assertThat(outcome(offered.jobId(), nextClaim,
                "{\"outcome\":\"done\",\"result\":{\"pipelineVersion\":\"2\",\"pageTotal\":2}}").statusCode())
                .isEqualTo(204);
        VersionRow version = materials.versions.get(uploaded.versionId());
        assertThat(version.state()).isEqualTo("processing");
        assertThat(version.pipelineVersion()).isNull();
        assertThat(version.pageTotal()).isEqualTo(2);
        assertThat(steps(uploaded.versionId())).filteredOn(step -> step.endedAt() == null).singleElement()
                .satisfies(step -> {
                    assertThat(step.stage()).isEqualTo("clean");
                    assertThat(step.inputFileId()).isEqualTo(original);
                });
    }

    // --- failures

    @Test
    void aPasswordProtectedPdfFailsAtOnceAndLeavesNoFileOfTheVersion() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = upload(gm, pdf(MIB), "Protegido.pdf", null);
        JsonNode claim = claim(uploaded.jobId());
        UUID stray = output(uploaded.jobId(), claim, pdf(3000));

        assertThat(outcome(uploaded.jobId(), claim, "{\"outcome\":\"failed\",\"code\":\"ingestion.password_required\","
                + "\"retry\":false}").statusCode()).isEqualTo(204);

        JobRow job = jobs.row(uploaded.jobId());
        assertThat(job.state()).isEqualTo("failed");
        assertThat(job.attempt()).isEqualTo(1);
        VersionRow version = materials.versions.get(uploaded.versionId());
        assertThat(version.state()).isEqualTo("failed");
        assertThat(version.failureCode()).isEqualTo("ingestion.password_required");
        // Story 9.8: not a rejected file.
        assertThat(rejected(gm)).isZero();
        assertThat(uploads.rows).doesNotContainKey(uploaded.uploadId());
        assertThat(files.fileExists(gm.id(), uploaded.uploadId())).isFalse();
        sweep.sweep();
        assertThat(files.fileExists(gm.id(), stray)).isFalse();
        assertThat(jobs.outputs).isEmpty();
        assertThat(materials.files.values()).noneMatch(file -> file.versionId().equals(uploaded.versionId()));

        // The material stays, so the GM sees why.
        JsonNode read = json(get(gm, "/api/v1/materials/" + uploaded.materialId()));
        assertThat(read.path("state").asString()).isEqualTo("failed");
        assertThat(read.path("failure").asString()).isEqualTo("ingestion.password_required");
        assertThat(read.path("name").asString()).isEqualTo("Protegido.pdf");
        assertThat(json(get(gm, "/api/v1/materials?state=failed")).path("items").get(0).path("failure").asString())
                .isEqualTo("ingestion.password_required");
    }

    @Test
    void aFileThatIsNotAPdfInsideFailsAtOnceWithItsCode() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = upload(gm, pdf(MIB), "Quebrado.pdf", null);
        JsonNode claim = claim(uploaded.jobId());

        outcome(uploaded.jobId(), claim, "{\"outcome\":\"failed\",\"code\":\"ingestion.file_unreadable\",\"retry\":false}");

        assertThat(jobs.row(uploaded.jobId()).state()).isEqualTo("failed");
        assertThat(materials.versions.get(uploaded.versionId()).failureCode()).isEqualTo("ingestion.file_unreadable");
        // Story 9.8: counted as a rejected file.
        assertThat(rejected(gm)).isEqualTo(1);
        assertThat(json(get(gm, "/api/v1/materials/" + uploaded.materialId())).path("failure").asString())
                .isEqualTo("ingestion.file_unreadable");
    }

    @Test
    void aFinalFailureWithACodeOutsideIngestionOrNoneIsRecordedAsAStepFailure() throws Exception {
        Gm gm = signUp();
        for (String body : List.of("{\"outcome\":\"failed\",\"code\":\"worker.handler_failed\",\"retry\":false}",
                "{\"outcome\":\"failed\",\"retry\":false}")) {
            Uploaded uploaded = upload(gm, pdf(MIB), "Livro.pdf", null);
            JsonNode claim = claim(uploaded.jobId());

            assertThat(outcome(uploaded.jobId(), claim, body).statusCode()).as(body).isEqualTo(204);

            assertThat(jobs.row(uploaded.jobId()).state()).isEqualTo("failed");
            VersionRow version = materials.versions.get(uploaded.versionId());
            assertThat(version.state()).as(body).isEqualTo("failed");
            assertThat(version.failureCode()).as(body).isEqualTo("ingestion.step_failed");
            assertThat(json(get(gm, "/api/v1/materials/" + uploaded.materialId())).path("failure").asString())
                    .isEqualTo("ingestion.step_failed");
        }
    }

    @Test
    void aStepThatCrashesIsRetriedUpToThreeAttemptsThenFailsTheVersion() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = upload(gm, pdf(MIB), "Livro.pdf", null);
        for (int attempt = 1; attempt <= 3; attempt++) {
            JsonNode claim = claim(uploaded.jobId());
            assertThat(claim.path("attempt").asInt()).isEqualTo(attempt);
            assertThat(outcome(uploaded.jobId(), claim, "{\"outcome\":\"failed\",\"code\":\"ingestion.step_failed\"}")
                    .statusCode()).isEqualTo(204);
            if (attempt < 3) {
                assertThat(jobs.row(uploaded.jobId()).state()).isEqualTo("offered");
                assertThat(materials.versions.get(uploaded.versionId()).state()).isEqualTo("processing");
            }
        }
        assertThat(jobs.row(uploaded.jobId()).state()).isEqualTo("failed");
        VersionRow version = materials.versions.get(uploaded.versionId());
        assertThat(version.state()).isEqualTo("failed");
        assertThat(version.failureCode()).isEqualTo("ingestion.step_failed");
        // Only a password removes the raw upload: a crash keeps it for "Tentar de novo" (Story 1.20).
        assertThat(uploads.row(uploaded.uploadId()).state()).isEqualTo(UploadRow.COMPLETE);
    }

    @Test
    void aReportWhoseNextStepsPassTheCapFailsTheVersionAndAdoptsNothing() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = upload(gm, pdf(MIB), "Livro.pdf", null);
        JsonNode claim = claim(uploaded.jobId());
        UUID original = output(uploaded.jobId(), claim, pdf(4000));
        // One page: at most 4 x 1 + 1 = 5 steps; the clean step and five more are six.
        StringBuilder next = new StringBuilder();
        for (int i = 0; i < 5; i++) {
            next.append(i == 0 ? "" : ",").append("{\"stage\":\"read\",\"firstPage\":1,\"lastPage\":1,\"input\":\"")
                    .append(original).append("\"}");
        }

        HttpResponse<String> reported = outcome(uploaded.jobId(), claim, "{\"outcome\":\"done\",\"result\":{"
                + "\"pipelineVersion\":\"1\",\"pageTotal\":1,\"original\":{\"fileId\":\"" + original + "\"},"
                + "\"next\":[" + next + "]}}");

        assertThat(reported.statusCode()).as(reported.body()).isEqualTo(204);
        VersionRow version = materials.versions.get(uploaded.versionId());
        assertThat(version.state()).isEqualTo("failed");
        assertThat(version.failureCode()).isEqualTo("ingestion.too_many_steps");
        assertThat(steps(uploaded.versionId())).hasSize(1);
        assertThat(materials.files.values()).noneMatch(file -> file.versionId().equals(uploaded.versionId()));
        sweep.sweep();
        assertThat(files.fileExists(gm.id(), original)).isFalse();
        assertThat(json(get(gm, "/api/v1/materials/" + uploaded.materialId())).path("failure").asString())
                .isEqualTo("ingestion.too_many_steps");
    }

    @Test
    void aReportThatCannotBeRecordedIsRefusedAndChangesNothing() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = upload(gm, pdf(MIB), "Livro.pdf", null);
        JsonNode claim = claim(uploaded.jobId());
        UUID original = output(uploaded.jobId(), claim, pdf(4000));
        Uploaded other = upload(signUp(), pdf(MIB), "Outro.pdf", null);
        String unknown = UUID.randomUUID().toString();

        for (String result : List.of("{}", "{\"pipelineVersion\":\"\"}",
                "{\"pipelineVersion\":\"1\",\"original\":{\"fileId\":\"" + original + "\"}}",
                "{\"pipelineVersion\":\"1\",\"pageTotal\":3,\"original\":{\"fileId\":\"" + unknown + "\"}}",
                "{\"pipelineVersion\":\"1\",\"pageTotal\":3,\"original\":{\"fileId\":\"not-an-id\"}}",
                "{\"pipelineVersion\":\"1\",\"pageTotal\":3,\"batches\":[{\"fileId\":\"" + original
                        + "\",\"firstPage\":2,\"lastPage\":4}]}",
                "{\"pipelineVersion\":\"1\",\"pageTotal\":3,\"original\":{\"fileId\":\"" + original + "\"},"
                        + "\"next\":[{\"stage\":\"Read!\",\"input\":\"" + original + "\"}]}",
                "{\"pipelineVersion\":\"1\",\"pageTotal\":3,\"next\":[{\"stage\":\"read\",\"input\":\""
                        + other.uploadId() + "\"}]}")) {
            HttpResponse<String> refused = outcome(uploaded.jobId(), claim, "{\"outcome\":\"done\",\"result\":" + result + "}");
            assertThat(refused.statusCode()).as(result).isEqualTo(400);
            assertThat(json(refused).path("code").asString()).as(result).isEqualTo("job.result_invalid");
        }
        assertThat(jobs.row(uploaded.jobId()).state()).isEqualTo("running");
        VersionRow version = materials.versions.get(uploaded.versionId());
        assertThat(version.state()).isEqualTo("processing");
        assertThat(version.pageTotal()).isNull();
        assertThat(version.pipelineVersion()).isNull();
        assertThat(jobs.outputs).containsKey(original);
        assertThat(uploads.row(uploaded.uploadId()).state()).isEqualTo(UploadRow.COMPLETE);
    }

    // --- Story 1.16: reading pages

    @Test
    void aDigitalPdfOf45PagesGoesThroughThreeTriageAndThreeLayoutStepsToNeedsReview() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = upload(gm, pdf(MIB), "Livro.pdf", null);
        Cleaned cleaned = clean(uploaded, 45, "2");

        assertThat(steps(uploaded.versionId())).filteredOn(step -> step.stage().equals("triage"))
                .extracting(StepRow::firstPage, StepRow::lastPage, StepRow::inputFileId)
                .containsExactlyInAnyOrder(tuple(1, 20, cleaned.batches().get(0)),
                        tuple(21, 40, cleaned.batches().get(1)),
                        tuple(41, 45, cleaned.batches().get(2)));
        List<Integer> done = new ArrayList<>();
        List<String> stages = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            StepRow step = offeredStep(uploaded.versionId());
            JsonNode claim = claim(step.jobId());
            JsonNode input = claim.path("input");
            stages.add(input.path("stage").asString());
            assertThat(input.path("attempt").asInt()).isEqualTo(1);
            assertThat(input.path("pipelineVersion").asString()).isEqualTo("2");
            assertThat(input.path("pageTotal").asInt()).isEqualTo(45);
            VersionFileRow batch = batchOf(gm, uploaded, step.inputFileId());
            assertThat(input.path("inputFileId").asString()).isEqualTo(batch.fileId().toString());
            assertThat(input.path("inputFirstPage").asInt()).isEqualTo(batch.firstPage());
            assertThat(input.path("inputLastPage").asInt()).isEqualTo(batch.lastPage());
            if (input.path("stage").asString().equals("triage")) {
                report(step, claim, triage(step, step.firstPage(), step.lastPage(), List.of()));
            } else {
                report(step, claim, layout(step, claim, step.firstPage(), step.lastPage(), List.of()));
            }
            done.add(json(get(gm, "/api/v1/materials/" + uploaded.materialId())).path("pages").path("done").asInt());
        }

        assertThat(stages).containsExactly("triage", "triage", "triage", "layout", "layout", "layout");
        assertThat(done).containsExactly(0, 0, 0, 20, 40, 45);
        JsonNode read = json(get(gm, "/api/v1/materials/" + uploaded.materialId()));
        assertThat(read.path("state").asString()).isEqualTo("needs_review");
        assertThat(read.path("pages").path("done").asInt()).isEqualTo(45);
        assertThat(read.path("pages").path("total").asInt()).isEqualTo(45);
        assertThat(steps(uploaded.versionId())).hasSize(7).allSatisfy(step -> assertThat(step.endedAt()).isNotNull());
        assertThat(OwnerContext.callAs(gm.id(), () -> materials.versionFiles(uploaded.versionId())))
                .filteredOn(file -> file.role().equals("text")).extracting(VersionFileRow::firstPage)
                .containsExactlyInAnyOrder(1, 21, 41);
        assertThat(outcomes(uploaded.versionId())).extracting(row -> row.value()).containsOnly("read_directly");
        assertThat(layers(uploaded.versionId())).extracting(row -> row.value()).containsOnly("text");
        assertThat(json(get(gm, "/api/v1/materials?state=needs_review")).path("items").get(0).path("pages")
                .path("done").asInt()).isEqualTo(45);
    }

    @Test
    void aMixedPdfReadsItsTextPagesByLayoutAndItsImagePagesByOcrToNeedsReview() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = upload(gm, pdf(MIB), "Misto.pdf", null);
        clean(uploaded, 45, "2");

        List<JsonNode> counts = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            StepRow step = offeredStep(uploaded.versionId());
            JsonNode claim = claim(step.jobId());
            switch (step.stage()) {
                case "triage" -> {
                    List<Integer> images = step.firstPage() == 1 ? List.of(6, 7) : List.of();
                    report(step, claim, triage(step, step.firstPage(), step.lastPage(), images));
                }
                case "ocr" -> report(step, claim, ocr(step, claim, step.firstPage(), step.lastPage(), List.of()));
                default -> report(step, claim, layout(step, claim, step.firstPage(), step.lastPage(), List.of()));
            }
            counts.add(json(get(gm, "/api/v1/materials/" + uploaded.materialId())).path("pages"));
        }

        assertThat(steps(uploaded.versionId())).filteredOn(step -> step.stage().equals("layout"))
                .extracting(StepRow::firstPage, StepRow::lastPage)
                .containsExactlyInAnyOrder(tuple(1, 5),
                        tuple(8, 20), tuple(21, 40),
                        tuple(41, 45));
        assertThat(steps(uploaded.versionId())).filteredOn(step -> step.stage().equals("ocr"))
                .extracting(StepRow::firstPage, StepRow::lastPage, StepRow::inputFileId)
                .containsExactly(tuple(6, 7, steps(uploaded.versionId()).stream()
                        .filter(step -> step.stage().equals("triage") && step.firstPage() == 1).findFirst()
                        .orElseThrow().inputFileId()));
        assertThat(steps(uploaded.versionId())).allSatisfy(step -> assertThat(step.endedAt()).isNotNull());
        // While pages wait, the counts say which kind: the first triage alone sorted 18 text and 2 image pages.
        assertThat(counts.get(0).path("text").path("total").asInt()).isEqualTo(18);
        assertThat(counts.get(0).path("image").path("total").asInt()).isEqualTo(2);
        assertThat(counts.get(0).path("image").path("done").asInt()).isZero();
        JsonNode read = json(get(gm, "/api/v1/materials/" + uploaded.materialId()));
        assertThat(read.path("state").asString()).isEqualTo("needs_review");
        JsonNode pages = read.path("pages");
        assertThat(pages.path("done").asInt()).isEqualTo(45);
        assertThat(pages.path("total").asInt()).isEqualTo(45);
        assertThat(pages.path("text").path("done").asInt()).isEqualTo(43);
        assertThat(pages.path("text").path("total").asInt()).isEqualTo(43);
        assertThat(pages.path("image").path("done").asInt()).isEqualTo(2);
        assertThat(pages.path("image").path("total").asInt()).isEqualTo(2);
        assertThat(pages.path("readDirectly").asInt()).isEqualTo(43);
        assertThat(pages.path("readByOcr").asInt()).isEqualTo(2);
        assertThat(pages.path("unreadable").asInt()).isZero();
        assertThat(layers(uploaded.versionId())).filteredOn(row -> row.value().equals("image"))
                .extracting(row -> row.firstPage(), row -> row.lastPage())
                .containsExactly(tuple(6, 7));
        assertThat(outcomes(uploaded.versionId())).filteredOn(row -> row.value().equals("read_by_ocr"))
                .extracting(row -> row.firstPage(), row -> row.lastPage())
                .containsExactly(tuple(6, 7));
    }

    // --- Story 1.17: reading scanned pages

    @Test
    void aScannedPdfOf25PagesIsReadByThreeOcrStepsToNeedsReview() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = upload(gm, pdf(MIB), "Digitalizado.pdf", null);
        clean(uploaded, 25, "2");
        List<Integer> all = IntStream.rangeClosed(1, 25).boxed().toList();

        List<String> stages = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            StepRow step = offeredStep(uploaded.versionId());
            JsonNode claim = claim(step.jobId());
            stages.add(step.stage());
            if (step.stage().equals("triage")) {
                report(step, claim, triage(step, step.firstPage(), step.lastPage(), all));
            } else {
                // A blank scan on page 13 is unreadable; the chain goes on.
                List<Integer> blank = step.firstPage() == 11 ? List.of(13) : List.of();
                report(step, claim, ocr(step, claim, step.firstPage(), step.lastPage(), blank));
            }
        }

        assertThat(stages).containsExactly("triage", "triage", "ocr", "ocr", "ocr");
        assertThat(steps(uploaded.versionId())).filteredOn(step -> step.stage().equals("ocr"))
                .extracting(StepRow::firstPage, StepRow::lastPage)
                .containsExactlyInAnyOrder(tuple(1, 10), tuple(11, 20), tuple(21, 25));
        JsonNode read = json(get(gm, "/api/v1/materials/" + uploaded.materialId()));
        assertThat(read.path("state").asString()).isEqualTo("needs_review");
        JsonNode pages = read.path("pages");
        assertThat(pages.path("done").asInt()).isEqualTo(25);
        assertThat(pages.path("text").path("total").asInt()).isZero();
        assertThat(pages.path("image").path("done").asInt()).isEqualTo(25);
        assertThat(pages.path("image").path("total").asInt()).isEqualTo(25);
        assertThat(pages.path("readDirectly").asInt()).isZero();
        assertThat(pages.path("readByOcr").asInt()).isEqualTo(24);
        assertThat(pages.path("unreadable").asInt()).isEqualTo(1);
        assertThat(json(get(gm, "/api/v1/materials?state=needs_review")).path("items").get(0).path("pages")
                .path("readByOcr").asInt()).isEqualTo(24);
    }

    @Test
    void anOcrStepInProgressBetweenTextBatchesIsReadingImageWhileLaterTextPagesWait() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = upload(gm, pdf(MIB), "Misto.pdf", null);
        clean(uploaded, 30, "2");
        String path = "/api/v1/materials/" + uploaded.materialId();
        // Before any layer is recorded, the triage in progress reads nothing yet.
        assertThat(json(get(gm, path)).path("pages").path("reading").isNull()).isTrue();
        for (int i = 0; i < 2; i++) {
            StepRow triage = offeredStep(uploaded.versionId());
            JsonNode claim = claim(triage.jobId());
            List<Integer> images = triage.firstPage() == 1 ? IntStream.rangeClosed(9, 20).boxed().toList() : List.of();
            report(triage, claim, triage(triage, triage.firstPage(), triage.lastPage(), images));
        }
        StepRow layout = offeredStep(uploaded.versionId());
        assertThat(layout.stage()).isEqualTo("layout");
        assertThat(json(get(gm, path)).path("pages").path("reading").asString()).isEqualTo("text");
        JsonNode layoutClaim = claim(layout.jobId());
        report(layout, layoutClaim, layout(layout, layoutClaim, 1, 8, List.of()));

        // Batch 1's OCR 9-18 is offered, then running, while batch 2's text pages 21-30 still wait.
        StepRow ocr = offeredStep(uploaded.versionId());
        assertThat(ocr.stage()).isEqualTo("ocr");
        assertThat(json(get(gm, path)).path("pages").path("reading").asString()).isEqualTo("image");
        claim(ocr.jobId());
        JsonNode pages = json(get(gm, path)).path("pages");
        assertThat(pages.path("reading").asString()).isEqualTo("image");
        assertThat(pages.path("text").path("done").asInt()).isEqualTo(8);
        assertThat(pages.path("text").path("total").asInt()).isEqualTo(18);
        assertThat(pages.path("image").path("done").asInt()).isZero();
        assertThat(pages.path("image").path("total").asInt()).isEqualTo(12);
        assertThat(json(get(gm, "/api/v1/materials?state=processing")).path("items").get(0).path("pages")
                .path("reading").asString()).isEqualTo("image");
    }

    @Test
    void twoOwnersScansAreOfferedInTurnOneStepAtATime() throws Exception {
        Gm a = signUp();
        Gm b = signUp();
        Uploaded scanA = upload(a, pdf(MIB), "A.pdf", null);
        Uploaded scanB = upload(b, pdf(MIB), "B.pdf", null);
        Map<UUID, UUID> ownerOf = Map.of(scanA.versionId(), a.id(), scanB.versionId(), b.id());
        List<Integer> all = IntStream.rangeClosed(1, 20).boxed().toList();

        List<UUID> owners = new ArrayList<>();
        List<String> stages = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            StepRow step = offeredStep(List.of(scanA.versionId(), scanB.versionId()));
            owners.add(ownerOf.get(step.versionId()));
            stages.add(step.stage());
            JsonNode claim = claim(step.jobId());
            switch (step.stage()) {
                case "clean" -> cleanReport(step.jobId(), claim, 20, "2");
                case "triage" -> report(step, claim, triage(step, 1, 20, all));
                default -> report(step, claim, ocr(step, claim, step.firstPage(), step.lastPage(), List.of()));
            }
        }

        assertThat(owners).containsExactly(a.id(), b.id(), a.id(), b.id(), a.id(), b.id(), a.id(), b.id());
        assertThat(stages).containsExactly("clean", "clean", "triage", "triage", "ocr", "ocr", "ocr", "ocr");
        assertThat(state(a, scanA)).isEqualTo("needs_review");
        assertThat(state(b, scanB)).isEqualTo("needs_review");
    }

    @Test
    void aLayoutStepThatFailsIsRetriedAsItsSecondAttemptAndAnUnreadablePageIsRecorded() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = upload(gm, pdf(MIB), "Livro.pdf", null);
        clean(uploaded, 20, "2");
        StepRow triage = offeredStep(uploaded.versionId());
        report(triage, claim(triage.jobId()), triage(triage, 1, 20, List.of()));
        StepRow layout = offeredStep(uploaded.versionId());
        JsonNode first = claim(layout.jobId());
        assertThat(outcome(layout.jobId(), first, "{\"outcome\":\"failed\",\"code\":\"ingestion.step_failed\"}")
                .statusCode()).isEqualTo(204);
        assertThat(steps(uploaded.versionId())).filteredOn(step -> step.endedAt() == null).hasSize(1);

        JsonNode second = claim(layout.jobId());
        assertThat(second.path("input").path("attempt").asInt()).isEqualTo(2);
        report(layout, second, layout(layout, second, 1, 20, List.of(9)));

        assertThat(outcomes(uploaded.versionId())).extracting(row -> row.firstPage(), row -> row.lastPage(),
                        row -> row.value())
                .containsExactly(tuple(1, 8, "read_directly"),
                        tuple(9, 9, "unreadable"),
                        tuple(10, 20, "read_directly"));
        JsonNode read = json(get(gm, "/api/v1/materials/" + uploaded.materialId()));
        assertThat(read.path("state").asString()).isEqualTo("needs_review");
        assertThat(read.path("pages").path("done").asInt()).isEqualTo(20);
    }

    @Test
    void aStepWhoseWorkerDiedIsTakenBackWhenItsClaimLapsesAndFinishedStepsAreNotRerun() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = upload(gm, pdf(MIB), "Livro.pdf", null);
        clean(uploaded, 20, "2");
        StepRow triage = offeredStep(uploaded.versionId());
        report(triage, claim(triage.jobId()), triage(triage, 1, 20, List.of()));
        StepRow layout = offeredStep(uploaded.versionId());
        claim(layout.jobId());

        // The worker is killed mid-layout: its claim lapses, and the sweep offers the step again.
        jobs.rows.computeIfPresent(layout.jobId(), (id, row) -> new JobRow(row.id(), row.ownerId(), row.kind(),
                row.lane(), row.state(), row.attempt(), row.traceId(), row.offeredAt(), row.claimId(), row.grantHash(),
                row.claimRenewAt(), Instant.now().minusSeconds(1), row.outcomeCode(), row.createdAt(),
                row.updatedAt(), row.modelProvider(), row.modelId(), row.modelTier()));
        sweep.sweep();
        assertThat(jobs.row(layout.jobId()).state()).isEqualTo("offered");
        assertThat(offeredStep(uploaded.versionId()).jobId()).isEqualTo(layout.jobId());

        JsonNode again = claim(layout.jobId());
        report(layout, again, layout(layout, again, 1, 20, List.of()));

        assertThat(steps(uploaded.versionId())).hasSize(3);
        assertThat(jobs.row(uploaded.jobId()).attempt()).isEqualTo(1);
        assertThat(jobs.row(triage.jobId()).attempt()).isEqualTo(1);
        assertThat(state(gm, uploaded)).isEqualTo("needs_review");
        assertThat(outcomes(uploaded.versionId())).hasSize(1);
    }

    @Test
    void aStepFailedWithPipelineChangedRestartsTheChainFromTheCleanedOriginal() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = upload(gm, pdf(MIB), "Livro.pdf", null);
        Cleaned cleaned = clean(uploaded, 25, "1");
        StepRow firstTriage = offeredStep(uploaded.versionId());
        JsonNode triageClaim = claim(firstTriage.jobId());
        assertThat(triageClaim.path("input").path("pipelineVersion").asString()).isEqualTo("1");
        report(firstTriage, triageClaim, triage(firstTriage, firstTriage.firstPage(), firstTriage.lastPage(), List.of())
                .replace("\"pipelineVersion\":\"2\"", "\"pipelineVersion\":\"1\""));
        assertThat(layers(uploaded.versionId())).isNotEmpty();

        // A worker of pipeline "2" claims the next step of this chain of pipeline "1".
        StepRow secondTriage = offeredStep(uploaded.versionId());
        JsonNode stale = claim(secondTriage.jobId());
        assertThat(outcome(secondTriage.jobId(), stale,
                "{\"outcome\":\"failed\",\"code\":\"ingestion.pipeline_changed\",\"retry\":false}").statusCode())
                .isEqualTo(204);

        VersionRow version = materials.versions.get(uploaded.versionId());
        assertThat(version.state()).isEqualTo("processing");
        assertThat(version.pipelineVersion()).isNull();
        assertThat(version.pageTotal()).isEqualTo(25);
        assertThat(version.failureCode()).isNull();
        assertThat(layers(uploaded.versionId())).isEmpty();
        assertThat(outcomes(uploaded.versionId())).isEmpty();
        assertThat(OwnerContext.callAs(gm.id(), () -> materials.versionFiles(uploaded.versionId())))
                .extracting(VersionFileRow::role, VersionFileRow::fileId)
                .containsExactly(tuple("original", cleaned.original()));
        assertThat(cleaned.batches()).allSatisfy(batch -> assertThat(files.fileExists(gm.id(), batch)).isFalse());
        // The old steps ended; the first layout step's job, which was waiting, is cancelled.
        List<StepRow> steps = steps(uploaded.versionId());
        StepRow oldLayout = steps.stream().filter(step -> step.stage().equals("layout")).findFirst().orElseThrow();
        assertThat(jobs.row(oldLayout.jobId()).state()).isEqualTo("cancelled");
        assertThat(jobs.row(secondTriage.jobId()).state()).isEqualTo("failed");
        assertThat(steps).filteredOn(step -> step.endedAt() == null).singleElement().satisfies(step -> {
            assertThat(step.stage()).isEqualTo("clean");
            assertThat(step.inputFileId()).isEqualTo(cleaned.original());
        });
        assertThat(state(gm, uploaded)).isEqualTo("processing");
        assertThat(json(get(gm, "/api/v1/materials/" + uploaded.materialId())).path("pages").path("done").asInt())
                .isZero();

        // The new clean step reads the stored original; its report replaces it, under the new pipeline version.
        StepRow restart = offeredStep(uploaded.versionId());
        JsonNode claim = claim(restart.jobId());
        assertThat(claim.path("input").has("pipelineVersion")).isFalse();
        assertThat(claim.path("input").path("pageTotal").asInt()).isEqualTo(25);
        assertThat(claim.path("input").path("inputFileId").asString()).isEqualTo(cleaned.original().toString());
        assertThat(input(restart.jobId(), claim, "source").body()).hasSize(cleaned.originalSize());
        Cleaned again = cleanReport(restart.jobId(), claim, 25, "2");
        assertThat(OwnerContext.callAs(gm.id(), () -> materials.versionFiles(uploaded.versionId())))
                .filteredOn(file -> file.role().equals("original")).extracting(VersionFileRow::fileId)
                .containsExactly(again.original());
        assertThat(files.fileExists(gm.id(), cleaned.original())).isFalse();
        assertThat(materials.versions.get(uploaded.versionId()).pipelineVersion()).isEqualTo("2");
        assertThat(jobs.row(oldLayout.jobId()).state()).isEqualTo("cancelled");
    }

    @Test
    void aReportUnderAnotherPipelineVersionRestartsTheChainLikeTheFailure() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = upload(gm, pdf(MIB), "Livro.pdf", null);
        Cleaned cleaned = clean(uploaded, 20, "1");
        StepRow triage = offeredStep(uploaded.versionId());

        report(triage, claim(triage.jobId()), triage(triage, 1, 20, List.of()));

        assertThat(jobs.row(triage.jobId()).state()).isEqualTo("done");
        assertThat(layers(uploaded.versionId())).isEmpty();
        assertThat(materials.versions.get(uploaded.versionId()).pipelineVersion()).isNull();
        assertThat(steps(uploaded.versionId())).filteredOn(step -> step.endedAt() == null).singleElement()
                .satisfies(step -> assertThat(step.inputFileId()).isEqualTo(cleaned.original()));
    }

    @Test
    void aPageGivenASecondLayerOrOutcomeOrTextOverAnUnreadPageIsRefusedAndNothingIsRecorded() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = upload(gm, pdf(MIB), "Livro.pdf", null);
        Cleaned cleaned = clean(uploaded, 20, "2");
        StepRow triage = offeredStep(uploaded.versionId());
        JsonNode triageClaim = claim(triage.jobId());
        UUID batch = cleaned.batches().getFirst();
        for (String result : List.of(
                "{\"pipelineVersion\":\"2\",\"layers\":[" + range(1, 5, "layer", "text") + ","
                        + range(5, 6, "layer", "image") + "]}",
                "{\"pipelineVersion\":\"2\",\"layers\":[" + range(1, 21, "layer", "text") + "]}",
                "{\"pipelineVersion\":\"2\",\"layers\":[" + range(0, 2, "layer", "text") + "]}",
                "{\"pipelineVersion\":\"2\",\"layers\":[" + range(1, 2, "layer", "scan") + "]}",
                "{\"pipelineVersion\":\"2\",\"pages\":[" + range(3, 2, "outcome", "unreadable") + "]}",
                "{\"pipelineVersion\":\"2\",\"pages\":[" + range(1, 2, "outcome", "read") + "]}")) {
            HttpResponse<String> refused = outcome(triage.jobId(), triageClaim,
                    "{\"outcome\":\"done\",\"result\":" + result + "}");
            assertThat(refused.statusCode()).as(result).isEqualTo(400);
            assertThat(json(refused).path("code").asString()).isEqualTo("job.result_invalid");
        }
        assertThat(layers(uploaded.versionId())).isEmpty();
        // Two layout steps over the same pages: the backend does not interpret them, but a page is read once.
        String twice = "{\"stage\":\"layout\",\"firstPage\":1,\"lastPage\":20,\"input\":\"" + batch + "\"}";
        report(triage, triageClaim, "{\"pipelineVersion\":\"2\",\"layers\":[" + range(1, 20, "layer", "text")
                + "],\"next\":[" + twice + "," + twice + "]}");

        StepRow layout = offeredStep(uploaded.versionId());
        JsonNode claim = claim(layout.jobId());
        UUID text = output(layout.jobId(), claim, "{\"pages\":[]}".getBytes(StandardCharsets.UTF_8));
        for (String result : List.of(
                // the same pages twice in one report
                "{\"pipelineVersion\":\"2\",\"pages\":[" + range(1, 10, "outcome", "read_directly") + ","
                        + range(10, 20, "outcome", "read_directly") + "]}",
                // a text file over a page with no outcome, or an unreadable one
                "{\"pipelineVersion\":\"2\",\"pages\":[" + range(1, 10, "outcome", "read_directly") + "],"
                        + "\"texts\":[{\"fileId\":\"" + text + "\",\"firstPage\":1,\"lastPage\":11}]}",
                "{\"pipelineVersion\":\"2\",\"pages\":[" + range(1, 10, "outcome", "read_directly") + ","
                        + range(11, 11, "outcome", "unreadable") + "],"
                        + "\"texts\":[{\"fileId\":\"" + text + "\",\"firstPage\":1,\"lastPage\":11}]}",
                // a layer for a page triage already gave one
                "{\"pipelineVersion\":\"2\",\"layers\":[" + range(4, 4, "layer", "image") + "]}")) {
            HttpResponse<String> refused = outcome(layout.jobId(), claim, "{\"outcome\":\"done\",\"result\":" + result + "}");
            assertThat(refused.statusCode()).as(result).isEqualTo(400);
        }
        assertThat(outcomes(uploaded.versionId())).isEmpty();
        assertThat(jobs.row(layout.jobId()).state()).isEqualTo("running");
        report(layout, claim, "{\"pipelineVersion\":\"2\",\"pages\":[" + range(1, 20, "outcome", "read_directly")
                + "],\"texts\":[{\"fileId\":\"" + text + "\",\"firstPage\":1,\"lastPage\":20}]}");

        // An outcome a second time, from a later report: refused, nothing recorded.
        assertThat(state(gm, uploaded)).isEqualTo("processing");
        StepRow extra = offeredStep(uploaded.versionId());
        JsonNode extraClaim = claim(extra.jobId());
        HttpResponse<String> repeated = outcome(extra.jobId(), extraClaim, "{\"outcome\":\"done\",\"result\":"
                + "{\"pipelineVersion\":\"2\",\"pages\":[" + range(20, 20, "outcome", "unreadable") + "]}}");
        assertThat(repeated.statusCode()).isEqualTo(400);
        assertThat(json(repeated).path("code").asString()).isEqualTo("job.result_invalid");
        assertThat(outcomes(uploaded.versionId())).hasSize(1);
    }

    @Test
    void aTextUploadsReportGivesItsOriginalItsPagesAndItsTextsAndEndsTheChain() throws Exception {
        Gm gm = allowlist(signUp());
        byte[] text = "# Regras\n\nTexto da casa.\n".repeat(300).getBytes(StandardCharsets.UTF_8);
        Uploaded uploaded = upload(gm, text, "regras.md", null);
        JsonNode claim = claim(uploaded.jobId());
        assertThat(claim.path("input").path("stage").asString()).isEqualTo("text");
        assertThat(claim.path("input").path("format").asString()).isEqualTo("markdown");
        assertThat(claim.path("input").has("pipelineVersion")).isFalse();
        assertThat(claim.path("input").has("inputFileId")).isFalse();
        assertThat(input(uploaded.jobId(), claim, "source").body()).isEqualTo(text);
        UUID original = output(uploaded.jobId(), claim, text);
        UUID pages1 = output(uploaded.jobId(), claim, "{\"pages\":[]}".getBytes(StandardCharsets.UTF_8));
        UUID pages2 = output(uploaded.jobId(), claim, "{\"pages\":[]}".getBytes(StandardCharsets.UTF_8));

        HttpResponse<String> reported = outcome(uploaded.jobId(), claim, "{\"outcome\":\"done\",\"result\":{"
                + "\"pipelineVersion\":\"2\",\"pageTotal\":600,\"original\":{\"fileId\":\"" + original + "\"},"
                + "\"pages\":[" + range(1, 600, "outcome", "read_directly") + "],"
                + "\"texts\":[{\"fileId\":\"" + pages1 + "\",\"firstPage\":1,\"lastPage\":500},"
                + "{\"fileId\":\"" + pages2 + "\",\"firstPage\":501,\"lastPage\":600}],\"next\":[]}}");

        assertThat(reported.statusCode()).as(reported.body()).isEqualTo(204);
        JsonNode read = json(get(gm, "/api/v1/materials/" + uploaded.materialId()));
        assertThat(read.path("state").asString()).isEqualTo("needs_review");
        assertThat(read.path("pages").path("done").asInt()).isEqualTo(600);
        assertThat(OwnerContext.callAs(gm.id(), () -> materials.versionFiles(uploaded.versionId())))
                .extracting(VersionFileRow::role, VersionFileRow::fileId, VersionFileRow::firstPage,
                        VersionFileRow::lastPage)
                .containsExactlyInAnyOrder(tuple("original", original, 1, 600),
                        tuple("text", pages1, 1, 500),
                        tuple("text", pages2, 501, 600));
        assertThat(readBack(gm.id(), original, 1)).isEqualTo(text);
        assertThat(uploads.rows).doesNotContainKey(uploaded.uploadId());
        assertThat(layers(uploaded.versionId())).isEmpty();
    }

    @Test
    void aFinalFailureOfOneStepFailsTheVersionAndCancelsItsOtherSteps() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = upload(gm, pdf(MIB), "Livro.pdf", null);
        clean(uploaded, 45, "2");
        StepRow triage = offeredStep(uploaded.versionId());

        assertThat(outcome(triage.jobId(), claim(triage.jobId()),
                "{\"outcome\":\"failed\",\"code\":\"ingestion.step_failed\",\"retry\":false}").statusCode()).isEqualTo(204);

        VersionRow version = materials.versions.get(uploaded.versionId());
        assertThat(version.state()).isEqualTo("failed");
        assertThat(version.failureCode()).isEqualTo("ingestion.step_failed");
        List<StepRow> siblings = steps(uploaded.versionId()).stream()
                .filter(step -> step.stage().equals("triage") && !step.jobId().equals(triage.jobId())).toList();
        assertThat(siblings).hasSize(2)
                .allSatisfy(step -> assertThat(jobs.row(step.jobId()).state()).isEqualTo("cancelled"));
        assertThat(steps(uploaded.versionId())).hasSize(4).allSatisfy(step -> assertThat(step.endedAt()).isNotNull());
    }

    @Test
    void aRestartedTextUploadsFirstReportMayGiveAnotherPageTotalAndEndsInNeedsReview() throws Exception {
        Gm gm = signUp();
        byte[] text = "# Regras\n\nTexto da casa.\n".repeat(50).getBytes(StandardCharsets.UTF_8);
        Uploaded uploaded = upload(gm, text, "regras.md", null);
        JsonNode claim = claim(uploaded.jobId());
        UUID original = output(uploaded.jobId(), claim, text);
        UUID pages = output(uploaded.jobId(), claim, "{\"pages\":[]}".getBytes(StandardCharsets.UTF_8));
        // Pipeline "1" reads pages 1 and 2 of 3, and leaves page 3 to a later step over the original.
        assertThat(outcome(uploaded.jobId(), claim, "{\"outcome\":\"done\",\"result\":{\"pipelineVersion\":\"1\","
                + "\"pageTotal\":3,\"original\":{\"fileId\":\"" + original + "\"},\"pages\":["
                + range(1, 2, "outcome", "read_directly") + "],\"texts\":[{\"fileId\":\"" + pages
                + "\",\"firstPage\":1,\"lastPage\":2}],\"next\":[{\"stage\":\"text\",\"firstPage\":3,\"lastPage\":3,"
                + "\"input\":\"" + original + "\"}]}}").statusCode()).isEqualTo(204);
        StepRow later = offeredStep(uploaded.versionId());
        assertThat(outcome(later.jobId(), claim(later.jobId()),
                "{\"outcome\":\"failed\",\"code\":\"ingestion.pipeline_changed\",\"retry\":false}").statusCode())
                .isEqualTo(204);
        assertThat(materials.versions.get(uploaded.versionId()).pageTotal()).isEqualTo(3);

        // Pipeline "2" splits the same file into 5 pages: its first report sets the new page total.
        StepRow restart = offeredStep(uploaded.versionId());
        assertThat(restart.stage()).isEqualTo("text");
        assertThat(restart.inputFileId()).isEqualTo(original);
        JsonNode again = claim(restart.jobId());
        assertThat(again.path("input").has("pipelineVersion")).isFalse();
        UUID newOriginal = output(restart.jobId(), again, text);
        UUID newPages = output(restart.jobId(), again, "{\"pages\":[]}".getBytes(StandardCharsets.UTF_8));
        report(restart, again, "{\"pipelineVersion\":\"2\",\"pageTotal\":5,\"original\":{\"fileId\":\"" + newOriginal
                + "\"},\"pages\":[" + range(1, 5, "outcome", "read_directly") + "],\"texts\":[{\"fileId\":\""
                + newPages + "\",\"firstPage\":1,\"lastPage\":5}],\"next\":[]}");

        VersionRow version = materials.versions.get(uploaded.versionId());
        assertThat(version.state()).isEqualTo("needs_review");
        assertThat(version.pageTotal()).isEqualTo(5);
        assertThat(version.pipelineVersion()).isEqualTo("2");
        JsonNode read = json(get(gm, "/api/v1/materials/" + uploaded.materialId()));
        assertThat(read.path("pages").path("done").asInt()).isEqualTo(5);
        assertThat(read.path("pages").path("total").asInt()).isEqualTo(5);
        // Only the new original and the new text file remain.
        assertThat(OwnerContext.callAs(gm.id(), () -> materials.versionFiles(uploaded.versionId())))
                .extracting(VersionFileRow::role, VersionFileRow::fileId, VersionFileRow::lastPage)
                .containsExactlyInAnyOrder(tuple("original", newOriginal, 5), tuple("text", newPages, 5));
    }

    @Test
    void anotherOwnersPageLayersAndOutcomesAreNeverSeenNorWritten() throws Exception {
        Gm a = signUp();
        Gm b = signUp();
        Uploaded uploaded = upload(a, pdf(MIB), "Segredo.pdf", null);
        clean(uploaded, 20, "2");
        StepRow triage = offeredStep(uploaded.versionId());
        report(triage, claim(triage.jobId()), triage(triage, 1, 20, List.of(3)));

        OwnerContext.runAs(b.id(), () -> {
            assertThat(materials.pageLayers(uploaded.versionId())).isEmpty();
            assertThat(materials.layerOverlaps(uploaded.versionId(), 1, 20)).isFalse();
            assertThat(materials.outcomesWithin(uploaded.versionId(), 1, 20)).isEmpty();
            assertThat(materials.pagesDone(List.of(uploaded.versionId()))).isEmpty();
        });
        OwnerContext.runAs(a.id(), () -> assertThat(materials.pageLayers(uploaded.versionId())).hasSize(3));
        assertThatThrownBy(() -> OwnerContext.runAs(b.id(), () ->
                new TransactionTemplate(transactions).executeWithoutResult(
                        status -> materials.insertPageOutcome(new PageRangeRow(
                                UUID.randomUUID(), b.id(), uploaded.versionId(), 1, 1, "unreadable",
                                Instant.now())))))
                .isInstanceOf(IllegalStateException.class);
        assertThat(materials.outcomes.values()).noneMatch(row -> row.versionId().equals(uploaded.versionId()));
    }

    // --- Story 1.18: passages

    @Test
    void aPdfOfTwoBatchesHoldsItsPassagesStepUntilEveryPageHasAnOutcomeThenReadsEveryTextFileInPageOrder()
            throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = upload(gm, pdf(MIB), "Livro.pdf", null);
        Cleaned cleaned = cleanReport(uploaded.jobId(), claim(uploaded.jobId()), 25, "2", true);
        assertThat(passagesStep(uploaded.versionId())).satisfies(held -> {
            assertThat(held.jobId()).isNull();
            assertThat(held.inputTexts()).isTrue();
            assertThat(held.inputFileId()).isNull();
            assertThat(held.firstPage()).isEqualTo(1);
            assertThat(held.lastPage()).isEqualTo(25);
            assertThat(held.endedAt()).isNull();
        });

        // Matrix row "Held step": triage and layout of both batches; the passages step gets no job until the last.
        for (int i = 0; i < 4; i++) {
            assertThat(passagesStep(uploaded.versionId()).jobId()).isNull();
            StepRow step = offeredStep(uploaded.versionId());
            JsonNode claim = claim(step.jobId());
            if (step.stage().equals("triage")) {
                report(step, claim, triage(step, step.firstPage(), step.lastPage(), List.of()));
            } else {
                report(step, claim, layout(step, claim, step.firstPage(), step.lastPage(), List.of()));
            }
        }

        StepRow passages = passagesStep(uploaded.versionId());
        assertThat(passages.jobId()).isNotNull();
        assertThat(jobs.row(passages.jobId()).state()).isEqualTo("offered");
        assertThat(jobs.row(passages.jobId()).kind()).isEqualTo("ingestion");
        JsonNode read = json(get(gm, "/api/v1/materials/" + uploaded.materialId()));
        assertThat(read.path("state").asString()).isEqualTo("processing");
        assertThat(read.path("pages").path("done").asInt()).isEqualTo(25);
        assertThat(read.path("pages").path("reading").isNull()).isTrue();

        JsonNode claim = claim(passages.jobId());
        JsonNode input = claim.path("input");
        assertThat(input.path("stage").asString()).isEqualTo("passages");
        assertThat(input.path("input").asString()).isEqualTo("texts");
        assertThat(input.has("inputFileId")).isFalse();
        assertThat(input.path("firstPage").asInt()).isEqualTo(1);
        assertThat(input.path("lastPage").asInt()).isEqualTo(25);
        assertThat(input.path("pageTotal").asInt()).isEqualTo(25);
        // The version's cleaned original, by its name (the worker reads a PDF's bookmarks from it).
        assertThat(input.path("original").asString()).isEqualTo("original");
        HttpResponse<byte[]> original = input(passages.jobId(), claim, "original");
        assertThat(original.statusCode()).isEqualTo(200);
        assertThat(original.body()).isEqualTo(readBack(gm.id(), cleaned.original(), 1));
        List<VersionFileRow> texts = OwnerContext.callAs(gm.id(), () -> materials.versionFiles(uploaded.versionId()))
                .stream().filter(file -> file.role().equals("text")).toList();
        List<String> names = new ArrayList<>();
        input.path("texts").forEach(text -> names.add(text.path("name").asString() + " "
                + text.path("firstPage").asInt() + "-" + text.path("lastPage").asInt()));
        assertThat(names).containsExactly("text-" + texts.get(0).fileId() + " 1-20",
                "text-" + texts.get(1).fileId() + " 21-25");
        for (VersionFileRow text : texts) {
            HttpResponse<byte[]> opened = input(passages.jobId(), claim, "text-" + text.fileId());
            assertThat(opened.statusCode()).isEqualTo(200);
            assertThat(opened.body()).isEqualTo(readBack(gm.id(), text.fileId(), 1));
        }
        // Only the version's text files, by their names: not the source, a batch, nor another version's text file.
        assertThat(input(passages.jobId(), claim, "source").statusCode()).isEqualTo(404);
        assertThat(input(passages.jobId(), claim, "text-" + cleaned.batches().getFirst()).statusCode()).isEqualTo(404);
        assertThat(input(passages.jobId(), claim, "text-" + cleaned.original()).statusCode()).isEqualTo(404);
        assertThat(input(passages.jobId(), claim, "texts").statusCode()).isEqualTo(404);

        // Matrix row "Path across batches": what the worker cut, stored as it reported it.
        report(passages, claim, passagesReport(
                passage(19, "Magic Items\nItems of wonder.", "Magic Items"),
                passage(21, "Vorpal Sword\nA legendary blade.", "Magic Items", "Vorpal Sword"),
                passage(21, "Vorpal Sword\nIts edge.", "Magic Items", "Vorpal Sword"))
                .replace("\"outline\":[]", "\"outline\":[" + section(1, "Magic Items", 19) + ","
                        + section(2, "Vorpal Sword", 21) + "]"));

        assertThat(state(gm, uploaded)).isEqualTo("needs_review");
        assertThat(steps(uploaded.versionId())).allSatisfy(step -> assertThat(step.endedAt()).isNotNull());
        List<PassageRow> stored = passages(uploaded.versionId());
        assertThat(stored).extracting(PassageRow::ordinal, PassageRow::page)
                .containsExactly(tuple(0, 19), tuple(1, 21), tuple(2, 21));
        assertThat(stored).allSatisfy(row -> assertThat(row.ownerId()).isEqualTo(gm.id()));
        // Only an accepted version's passages are read (Story 1.20).
        assertThat(OwnerContext.callAs(gm.id(), () -> TestMaterials.passage(reads, stored.get(1).id()))).isEmpty();
        accept(gm, uploaded);
        Materials.Passage vorpal = OwnerContext.callAs(gm.id(), () -> TestMaterials.passage(reads, stored.get(1).id()))
                .orElseThrow();
        assertThat(vorpal.sectionPath()).containsExactly("Magic Items", "Vorpal Sword");
        assertThat(vorpal.page()).isEqualTo(21);
        assertThat(vorpal.text()).isEqualTo("Vorpal Sword\nA legendary blade.");
        assertThat(vorpal.materialId().toString()).isEqualTo(uploaded.materialId());
        assertThat(vorpal.materialName()).isEqualTo("Livro.pdf");
        assertThat(vorpal.versionId()).isEqualTo(uploaded.versionId());
        assertThat(place(gm, stored.get(1)).path("boxes").get(0).size()).isEqualTo(4);
        assertThat(OwnerContext.callAs(gm.id(), () -> reads.outline(uploaded.versionId()))).hasValueSatisfying(
                sections -> assertThat(sections).containsExactly(new Materials.Section(1, "Magic Items", 19),
                        new Materials.Section(2, "Vorpal Sword", 21)));
        // The ids, the counts and the page: never a text, a title or a path in the log.
        assertThat(logged.list).noneMatch(event -> event.getFormattedMessage().contains("Vorpal")
                || String.valueOf(event.getKeyValuePairs()).contains("Vorpal"));
    }

    @Test
    void aScanWhosePagesAreAllUnreadableStillRunsItsPassagesStepWhichReportsNoneAndNeedsReview() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = upload(gm, pdf(MIB), "Branco.pdf", null);
        cleanReport(uploaded.jobId(), claim(uploaded.jobId()), 12, "2", true);
        List<Integer> all = IntStream.rangeClosed(1, 12).boxed().toList();
        for (int i = 0; i < 3; i++) {
            StepRow step = offeredStep(uploaded.versionId());
            JsonNode claim = claim(step.jobId());
            if (step.stage().equals("triage")) {
                report(step, claim, triage(step, 1, 12, all));
            } else {
                report(step, claim, ocr(step, claim, step.firstPage(), step.lastPage(), all));
            }
        }
        assertThat(OwnerContext.callAs(gm.id(), () -> materials.versionFiles(uploaded.versionId())))
                .noneMatch(file -> file.role().equals("text"));

        // Matrix row "All unreadable": the passages step runs over no text file and reports none.
        StepRow passages = offeredStep(uploaded.versionId());
        assertThat(passages.stage()).isEqualTo("passages");
        JsonNode claim = claim(passages.jobId());
        assertThat(claim.path("input").path("texts").isArray()).isTrue();
        assertThat(claim.path("input").path("texts").size()).isZero();
        report(passages, claim, passagesReport());

        assertThat(state(gm, uploaded)).isEqualTo("needs_review");
        assertThat(passages(uploaded.versionId())).isEmpty();
        assertThat(OwnerContext.callAs(gm.id(), () -> reads.outline(uploaded.versionId()))).hasValue(List.of());
        assertThat(json(get(gm, "/api/v1/materials/" + uploaded.materialId())).path("pages").path("unreadable")
                .asInt()).isEqualTo(12);
    }

    @Test
    void aMarkdownUploadsPassagesStepGetsItsJobFromTheTextReportAndKeepsRangesInItsPages() throws Exception {
        Gm gm = signUp();
        byte[] text = "# A\n\nUnder A.\n\n## B\n\nUnder B.\n".getBytes(StandardCharsets.UTF_8);
        Uploaded uploaded = upload(gm, text, "regras.md", null);
        JsonNode claim = claim(uploaded.jobId());
        UUID original = output(uploaded.jobId(), claim, text);
        byte[] pagesJson = ("{\"pages\":[{\"page\":1,\"headingPath\":[\"A\"],\"text\":\"# A\\n\\nUnder A.\\n\\n\","
                + "\"start\":0,\"end\":15},{\"page\":2,\"headingPath\":[\"A\",\"B\"],\"text\":\"## B\\n\\nUnder B.\\n\","
                + "\"start\":15,\"end\":30}]}").getBytes(StandardCharsets.UTF_8);
        UUID pages = output(uploaded.jobId(), claim, pagesJson);

        // The text step's one report gives every page an outcome: its held passages step gets its job at once.
        report(steps(uploaded.versionId()).getFirst(), claim, "{\"pipelineVersion\":\"2\",\"pageTotal\":2,"
                + "\"original\":{\"fileId\":\"" + original + "\"},\"pages\":[" + range(1, 2, "outcome", "read_directly")
                + "],\"texts\":[{\"fileId\":\"" + pages + "\",\"firstPage\":1,\"lastPage\":2}],\"next\":["
                + passagesStep(2) + "]}");

        assertThat(state(gm, uploaded)).isEqualTo("processing");
        StepRow passages = offeredStep(uploaded.versionId());
        assertThat(passages.stage()).isEqualTo("passages");
        assertThat(passages.inputTexts()).isTrue();
        JsonNode passagesClaim = claim(passages.jobId());
        assertThat(passagesClaim.path("input").path("format").asString()).isEqualTo("markdown");
        assertThat(input(passages.jobId(), passagesClaim, "text-" + pages).body()).isEqualTo(pagesJson);
        // Only a PDF's original is named and served (for its bookmarks): a text upload's is not.
        assertThat(passagesClaim.path("input").has("original")).isFalse();
        assertThat(input(passages.jobId(), passagesClaim, "original").statusCode()).isEqualTo(404);
        report(passages, passagesClaim, passagesReport(
                "{\"page\":1,\"sectionPath\":[\"A\"],\"text\":\"# A\\n\\nUnder A.\",\"range\":[0,13]}",
                "{\"page\":2,\"sectionPath\":[\"A\",\"B\"],\"text\":\"## B\\n\\nUnder B.\",\"range\":[0,14]}")
                .replace("\"outline\":[]", "\"outline\":[" + section(1, "A", 1) + "," + section(2, "B", 2) + "]"));

        assertThat(state(gm, uploaded)).isEqualTo("needs_review");
        List<PassageRow> stored = passages(uploaded.versionId());
        assertThat(stored).extracting(PassageRow::page).containsExactly(1, 2);
        // Matrix row "Markdown": path [A, B], and the range in its page.
        JsonNode place = place(gm, stored.get(1));
        assertThat(place.path("sectionPath").toString()).isEqualTo("[\"A\",\"B\"]");
        assertThat(place.path("range").toString()).isEqualTo("[0,14]");
        assertThat(place.has("boxes")).isFalse();
    }

    @Test
    void aPassagesReportThatCannotBeRecordedIsRefusedAndKeepsNothing() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = upload(gm, pdf(MIB), "Livro.pdf", null);
        StepRow passages = passagesStepAfterReading(uploaded, 3);
        JsonNode claim = claim(passages.jobId());
        String title = "T".repeat(1001);
        String deep = "\"x\",".repeat(32) + "\"x\"";
        for (String result : List.of(
                passagesReport(passage(0, "Texto")),
                passagesReport(passage(4, "Texto")),
                passagesReport(passage(1, "")),
                passagesReport("{\"page\":1,\"sectionPath\":[],\"text\":\"" + "a".repeat(16_385)
                        + "\",\"boxes\":[]}"),
                passagesReport("{\"page\":1,\"sectionPath\":[" + deep + "],\"text\":\"a\",\"boxes\":[]}"),
                passagesReport(passage(1, "Texto", title)),
                passagesReport(passage(1, "Texto", "")),
                passagesReport("{\"page\":1,\"sectionPath\":[],\"text\":\"a\"}"),
                passagesReport("{\"page\":1,\"sectionPath\":[],\"text\":\"a\",\"boxes\":[],\"range\":[0,1]}"),
                passagesReport("{\"page\":1,\"text\":\"a\",\"boxes\":[]}"),
                passagesReport("{\"page\":1,\"sectionPath\":[],\"text\":\"a\",\"boxes\":[[0,0,1.5,1]]}"),
                passagesReport("{\"page\":1,\"sectionPath\":[],\"text\":\"a\",\"boxes\":[[0,0,1]]}"),
                passagesReport("{\"page\":1,\"sectionPath\":[],\"text\":\"a\",\"range\":[3,3]}"),
                passagesReport("{\"page\":1,\"sectionPath\":[1],\"text\":\"a\",\"range\":[0,1]}"),
                passagesReport(passage(1, "Texto")).replace("\"outline\":[]", "\"outline\":[" + section(1, title, 1)
                        + "]"),
                passagesReport(passage(1, "Texto")).replace("\"outline\":[]", "\"outline\":[" + section(1, "A", 4)
                        + "]"),
                passagesReport(passage(1, "Texto")).replace("\"outline\":[]", "\"outline\":[" + section(-1, "A", 1)
                        + "]"),
                passagesReport(passage(1, "Texto")).replace("\"outline\":[]", "\"outline\":[" + section(1001, "A", 1)
                        + "]"),
                passagesReport("{\"page\":1,\"sectionPath\":[],\"text\":\"a\",\"range\":[-1,2]}"),
                passagesReport("{\"page\":1,\"sectionPath\":[],\"text\":\"a\",\"range\":[0,1.5]}"),
                passagesReport(passage(1, "Texto")).replace("\"outline\":[]", "\"outline\":{}"))) {
            HttpResponse<String> refused = outcome(passages.jobId(), claim, "{\"outcome\":\"done\",\"result\":" + result
                    + "}");
            assertThat(refused.statusCode()).as(result.length() > 300 ? result.substring(0, 300) : result)
                    .isEqualTo(400);
            assertThat(json(refused).path("code").asString()).isEqualTo("job.result_invalid");
        }
        assertThat(passages(uploaded.versionId())).isEmpty();
        assertThat(materials.outlines.values()).noneMatch(row -> row.versionId().equals(uploaded.versionId()));
        assertThat(jobs.row(passages.jobId()).state()).isEqualTo("running");
        assertThat(state(gm, uploaded)).isEqualTo("processing");

        // At the limits: 16,384 code points (a character outside the BMP counts once), a path of 32, a title of 1,000.
        String limit = "🐉".repeat(16_384);
        String titles = ("\"" + "T".repeat(1000) + "\",").repeat(31) + "\"" + "T".repeat(1000) + "\"";
        report(passages, claim, passagesReport("{\"page\":3,\"sectionPath\":[" + titles + "],\"text\":\"" + limit
                + "\",\"boxes\":[[0,0,1,1]]}"));
        assertThat(state(gm, uploaded)).isEqualTo("needs_review");
        accept(gm, uploaded);
        assertThat(passages(uploaded.versionId())).singleElement()
                .satisfies(row -> assertThat(OwnerContext.callAs(gm.id(), () -> TestMaterials.passage(reads, row.id()))
                        .orElseThrow().text()).isEqualTo(limit));
    }

    @Test
    void aPassagesStepIsRefusedATextFileOfAnotherVersionOfTheSameOwner() throws Exception {
        Gm gm = signUp();
        Uploaded other = upload(gm, pdf(MIB), "Outro.pdf", null);
        cleanReport(other.jobId(), claim(other.jobId()), 3, "2");
        StepRow otherTriage = offeredStep(other.versionId());
        report(otherTriage, claim(otherTriage.jobId()), triage(otherTriage, 1, 3, List.of()));
        StepRow otherLayout = offeredStep(other.versionId());
        JsonNode otherClaim = claim(otherLayout.jobId());
        report(otherLayout, otherClaim, layout(otherLayout, otherClaim, 1, 3, List.of()));
        assertThat(state(gm, other)).isEqualTo("needs_review");
        UUID theirs = textFileOf(gm, other);

        Uploaded uploaded = upload(gm, pdf(MIB), "Livro.pdf", null);
        StepRow passages = passagesStepAfterReading(uploaded, 3);
        JsonNode claim = claim(passages.jobId());

        assertThat(input(passages.jobId(), claim, "text-" + textFileOf(gm, uploaded)).statusCode()).isEqualTo(200);
        // A text file of the same owner's other version is not this step's input.
        assertThat(input(passages.jobId(), claim, "text-" + theirs).statusCode()).isEqualTo(404);
        // Its original is this version's own, never the other version's.
        UUID mine = originalOf(gm, uploaded);
        assertThat(mine).isNotEqualTo(originalOf(gm, other));
        assertThat(input(passages.jobId(), claim, "original").body()).isEqualTo(readBack(gm.id(), mine, 1));
        assertThat(input(passages.jobId(), claim, "text-" + mine).statusCode()).isEqualTo(404);
    }

    private UUID originalOf(Gm gm, Uploaded uploaded) {
        return OwnerContext.callAs(gm.id(), () -> materials.versionFiles(uploaded.versionId())).stream()
                .filter(file -> file.role().equals("original")).findFirst().orElseThrow().fileId();
    }

    private UUID textFileOf(Gm gm, Uploaded uploaded) {
        return OwnerContext.callAs(gm.id(), () -> materials.versionFiles(uploaded.versionId())).stream()
                .filter(file -> file.role().equals("text")).findFirst().orElseThrow().fileId();
    }

    @Test
    void passagesReportedAgainReplaceTheVersionsPassagesAndOutline() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = upload(gm, pdf(MIB), "Livro.pdf", null);
        // Two held steps over every text file: each one's report carries the version's whole set.
        StepRow first = passagesStepAfterReading(uploaded, 3, 2);
        report(first, claim(first.jobId()), passagesReport(passage(1, "Um", "A"), passage(2, "Dois", "A"))
                .replace("\"outline\":[]", "\"outline\":[" + section(1, "A", 1) + "]"));
        assertThat(passages(uploaded.versionId())).hasSize(2);
        assertThat(state(gm, uploaded)).isEqualTo("processing");

        // Matrix row "Retried report": the second report leaves one set, its own.
        StepRow second = offeredStep(uploaded.versionId());
        assertThat(second.stage()).isEqualTo("passages");
        report(second, claim(second.jobId()), passagesReport(passage(1, "Um", "B"), passage(2, "Dois", "B"),
                passage(3, "Tres", "B")).replace("\"outline\":[]", "\"outline\":[" + section(1, "B", 1) + "]"));

        List<PassageRow> stored = passages(uploaded.versionId());
        assertThat(stored).extracting(PassageRow::ordinal).containsExactly(0, 1, 2);
        assertThat(state(gm, uploaded)).isEqualTo("needs_review");
        accept(gm, uploaded);
        assertThat(stored).extracting(row -> OwnerContext.callAs(gm.id(), () -> TestMaterials.passage(reads, row.id()))
                .orElseThrow().sectionPath()).containsOnly(List.of("B"));
        assertThat(materials.outlines.values()).filteredOn(row -> row.versionId().equals(uploaded.versionId()))
                .hasSize(1);
        assertThat(OwnerContext.callAs(gm.id(), () -> reads.outline(uploaded.versionId()))).hasValue(
                List.of(new Materials.Section(1, "B", 1)));
        assertThat(state(gm, uploaded)).isEqualTo("ready");
    }

    @Test
    void aFinalFailureEndsTheHeldStepWithoutAJob() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = upload(gm, pdf(MIB), "Livro.pdf", null);
        cleanReport(uploaded.jobId(), claim(uploaded.jobId()), 25, "2", true);
        StepRow triage = offeredStep(uploaded.versionId());

        assertThat(outcome(triage.jobId(), claim(triage.jobId()),
                "{\"outcome\":\"failed\",\"code\":\"ingestion.step_failed\",\"retry\":false}").statusCode()).isEqualTo(204);

        assertThat(state(gm, uploaded)).isEqualTo("failed");
        assertThat(passagesStep(uploaded.versionId())).satisfies(held -> {
            assertThat(held.jobId()).isNull();
            assertThat(held.endedAt()).isNotNull();
        });
        assertThat(steps(uploaded.versionId())).allSatisfy(step -> assertThat(step.endedAt()).isNotNull());
        assertThat(jobs.rows.values()).noneMatch(row -> row.state().equals("offered") || row.state().equals("waiting"));
    }

    @Test
    void aRestartEndsTheHeldStepAndRemovesThePassagesAndOutline() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = upload(gm, pdf(MIB), "Livro.pdf", null);
        Cleaned cleaned = cleanReport(uploaded.jobId(), claim(uploaded.jobId()), 25, "2", true);
        StepRow held = passagesStep(uploaded.versionId());
        // Passages an earlier chain left (the restart must not keep them for the new one).
        UUID passageId = UUID.randomUUID();
        UUID outlineId = UUID.randomUUID();
        OwnerContext.runAs(gm.id(), () -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
            materials.insertPassages(List.of(new PassageRow(passageId, gm.id(), uploaded.versionId(), 0, 1,
                    new byte[] {1}, new byte[] {2}, Instant.now())));
            materials.insertOutline(new OutlineRow(outlineId, gm.id(), uploaded.versionId(), new byte[] {3},
                    Instant.now()));
        }));
        StepRow triage = offeredStep(uploaded.versionId());

        assertThat(outcome(triage.jobId(), claim(triage.jobId()),
                "{\"outcome\":\"failed\",\"code\":\"ingestion.pipeline_changed\",\"retry\":false}").statusCode())
                .isEqualTo(204);

        assertThat(state(gm, uploaded)).isEqualTo("processing");
        assertThat(materials.steps.get(held.id())).satisfies(ended -> {
            assertThat(ended.jobId()).isNull();
            assertThat(ended.endedAt()).isNotNull();
        });
        assertThat(materials.passages).doesNotContainKey(passageId);
        assertThat(materials.outlines).doesNotContainKey(outlineId);
        assertThat(steps(uploaded.versionId())).filteredOn(step -> step.endedAt() == null).singleElement()
                .satisfies(step -> {
                    assertThat(step.stage()).isEqualTo("clean");
                    assertThat(step.inputFileId()).isEqualTo(cleaned.original());
                });
    }

    @Test
    void anotherOwnersPassagesAndOutlineAreNeverSeenNorWritten() throws Exception {
        Gm a = signUp();
        Gm b = signUp();
        Uploaded uploaded = upload(a, pdf(MIB), "Segredo.pdf", null);
        StepRow passages = passagesStepAfterReading(uploaded, 2);
        report(passages, claim(passages.jobId()), passagesReport(passage(1, "Segredo", "Capítulo"))
                .replace("\"outline\":[]", "\"outline\":[" + section(1, "Capítulo", 1) + "]"));
        PassageRow theirs = passages(uploaded.versionId()).getFirst();
        accept(a, uploaded);

        // Matrix row "Two owners": B asks for A's passage id and A's outline.
        OwnerContext.runAs(b.id(), () -> {
            assertThat(TestMaterials.passage(reads, theirs.id())).isEmpty();
            assertThat(reads.outline(uploaded.versionId())).isEmpty();
            assertThat(materials.findPassage(theirs.id())).isEmpty();
            assertThat(materials.passages(uploaded.versionId())).isEmpty();
            assertThat(materials.findOutline(uploaded.versionId())).isEmpty();
        });
        OwnerContext.runAs(a.id(), () -> {
            assertThat(TestMaterials.passage(reads, theirs.id())).isPresent();
            assertThat(reads.outline(uploaded.versionId())).isPresent();
        });
        // B cannot write a passage or an outline naming A's version, nor remove A's.
        assertThatThrownBy(() -> OwnerContext.runAs(b.id(), () -> new TransactionTemplate(transactions)
                .executeWithoutResult(status -> materials.insertPassages(List.of(new PassageRow(UUID.randomUUID(),
                        b.id(), uploaded.versionId(), 7, 1, new byte[] {1}, new byte[] {2}, Instant.now()))))))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> OwnerContext.runAs(b.id(), () -> new TransactionTemplate(transactions)
                .executeWithoutResult(status -> materials.insertOutline(new OutlineRow(UUID.randomUUID(), b.id(),
                        uploaded.versionId(), new byte[] {3}, Instant.now())))))
                .isInstanceOf(IllegalStateException.class);
        OwnerContext.runAs(b.id(), () -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
            assertThat(materials.deletePassages(uploaded.versionId())).isZero();
            assertThat(materials.deleteOutline(uploaded.versionId())).isFalse();
        }));
        assertThat(passages(uploaded.versionId())).hasSize(1);
        // There is no public route to a passage: the material's read names none.
        assertThat(get(b, "/api/v1/materials/" + uploaded.materialId()).statusCode()).isEqualTo(404);
        assertThat(get(a, "/api/v1/materials/" + uploaded.materialId()).body()).doesNotContain("Segredo\"")
                .doesNotContain("Capítulo").doesNotContain(theirs.id().toString());
    }

    // --- Story 1.18 helpers

    private static String passagesStep(int total) {
        return "{\"stage\":\"passages\",\"firstPage\":1,\"lastPage\":" + total + ",\"input\":\"texts\"}";
    }

    /** The version's one passages step. */
    private StepRow passagesStep(UUID versionId) {
        return steps(versionId).stream().filter(step -> step.stage().equals("passages")).reduce((first, second) -> {
            throw new AssertionError("two passages steps");
        }).orElseThrow(() -> new AssertionError("no passages step"));
    }

    private StepRow passagesStepAfterReading(Uploaded uploaded, int total) throws Exception {
        return passagesStepAfterReading(uploaded, total, 1);
    }

    /**
     * A PDF of {@code total} pages (one batch) cleaned with {@code held} passages steps, triaged and read: answers
     * the passages step that is offered.
     */
    private StepRow passagesStepAfterReading(Uploaded uploaded, int total, int held) throws Exception {
        JsonNode claim = claim(uploaded.jobId());
        UUID original = output(uploaded.jobId(), claim, pdf(4000));
        UUID batch = output(uploaded.jobId(), claim, pdf(3000));
        StringBuilder next = new StringBuilder("{\"stage\":\"triage\",\"firstPage\":1,\"lastPage\":" + total
                + ",\"input\":\"" + batch + "\"}");
        for (int i = 0; i < held; i++) {
            next.append(',').append(passagesStep(total));
        }
        report(steps(uploaded.versionId()).getFirst(), claim, "{\"pipelineVersion\":\"2\",\"pageTotal\":" + total
                + ",\"original\":{\"fileId\":\"" + original + "\"},\"batches\":[{\"fileId\":\"" + batch
                + "\",\"firstPage\":1,\"lastPage\":" + total + "}],\"next\":[" + next + "]}");
        StepRow triage = offeredStep(uploaded.versionId());
        report(triage, claim(triage.jobId()), triage(triage, 1, total, List.of()));
        StepRow layout = offeredStep(uploaded.versionId());
        JsonNode layoutClaim = claim(layout.jobId());
        report(layout, layoutClaim, layout(layout, layoutClaim, 1, total, List.of()));
        StepRow passages = offeredStep(uploaded.versionId());
        assertThat(passages.stage()).isEqualTo("passages");
        return passages;
    }

    private static String passagesReport(String... passages) {
        return "{\"pipelineVersion\":\"2\",\"passages\":[" + String.join(",", passages) + "],\"outline\":[],"
                + "\"next\":[]}";
    }

    private static String passage(int page, String text, String... path) {
        StringBuilder titles = new StringBuilder();
        for (String title : path) {
            titles.append(titles.isEmpty() ? "" : ",").append('"').append(title).append('"');
        }
        return "{\"page\":" + page + ",\"sectionPath\":[" + titles + "],\"text\":\"" + text.replace("\n", "\\n")
                + "\",\"boxes\":[[0.1,0.2,0.9,0.3]]}";
    }

    private static String section(int level, String title, int page) {
        return "{\"level\":" + level + ",\"title\":\"" + title + "\",\"page\":" + page + "}";
    }

    private List<PassageRow> passages(UUID versionId) {
        return materials.passages.values().stream().filter(row -> row.versionId().equals(versionId))
                .sorted(Comparator.comparingInt(PassageRow::ordinal)).toList();
    }

    /** A stored passage's place, decrypted as the owner. */
    private JsonNode place(Gm gm, PassageRow row) {
        return JSON.readTree(vault.decrypt(new Binding("passage", "place", row.id(), gm.id()), row.place()));
    }

    // --- Story 1.19: page views

    @Test
    void aDigitalPagesViewIsServedOnTheReviewGroundWithItsLinesItsPassagesAndItsWebpPicture() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = upload(gm, pdf(MIB), "Livro.pdf", null);
        cleanReport(uploaded.jobId(), claim(uploaded.jobId()), 13, "2", true);
        StepRow triage = offeredStep(uploaded.versionId());
        report(triage, claim(triage.jobId()), triage(triage, 1, 13, List.of()));
        StepRow layout = offeredStep(uploaded.versionId());
        JsonNode layoutClaim = claim(layout.jobId());
        List<String> views = new ArrayList<>();
        byte[] page13 = webp(3000);
        for (int page = 1; page <= 13; page++) {
            views.add(pictureView(layout, layoutClaim, page, page == 13 ? page13 : webp(1000 + page),
                    "Plate | 1,500 gp | " + page));
        }
        report(layout, layoutClaim, withViews(layout(layout, layoutClaim, 1, 13, List.of()), views));

        // Matrix row "Not reviewable": the version is still processing (its passages step runs).
        assertThat(state(gm, uploaded)).isEqualTo("processing");
        assertThat(pageOf(gm, uploaded, 13, "review").statusCode()).isEqualTo(404);
        assertThat(pictureOf(gm, uploaded, 13, "review").statusCode()).isEqualTo(404);
        StepRow passages = offeredStep(uploaded.versionId());
        report(passages, claim(passages.jobId()), passagesReport(passage(12, "Doze", "Armor"),
                passage(13, "Armor\nArmor | Cost | AC", "Equipment", "Armor"), passage(13, "Plate", "Armor")));
        assertThat(state(gm, uploaded)).isEqualTo("needs_review");

        // Matrix row "Digital page": page 13's picture size, its lines with boxes and its own passages, in order.
        HttpResponse<String> read = pageOf(gm, uploaded, 13, "review");
        assertThat(read.statusCode()).as(read.body()).isEqualTo(200);
        assertThat(read.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        JsonNode page = json(read);
        assertThat(page.path("page").asInt()).isEqualTo(13);
        assertThat(page.path("pageTotal").asInt()).isEqualTo(13);
        assertThat(page.path("picture").toString()).isEqualTo("{\"width\":1545,\"height\":2000}");
        assertThat(page.path("lines").toString())
                .isEqualTo("[{\"text\":\"Plate | 1,500 gp | 13\",\"box\":[0.1,0.2,0.9,0.25]}]");
        assertThat(page.path("text").isNull()).isTrue();
        List<PassageRow> stored = passages(uploaded.versionId());
        assertThat(page.path("passages").toString()).isEqualTo("[{\"id\":\"" + stored.get(1).id()
                + "\",\"boxes\":[[0.1,0.2,0.9,0.3]]},{\"id\":\"" + stored.get(2).id() + "\",\"boxes\":[[0.1,0.2,0.9,0.3]]}]");
        HttpResponse<byte[]> picture = pictureOf(gm, uploaded, 13, "review");
        assertThat(picture.statusCode()).isEqualTo(200);
        assertThat(picture.body()).isEqualTo(page13);
        assertThat(picture.headers().firstValue("Content-Type").orElseThrow()).isEqualTo("image/webp");
        assertThat(picture.headers().firstValue("Content-Length").orElseThrow()).isEqualTo("3000");
        assertThat(picture.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        assertThat(picture.headers().firstValue("X-Content-Type-Options").orElseThrow()).isEqualTo("nosniff");
        assertThat(json(pageOf(gm, uploaded, 1, "review")).path("passages").size()).isZero();

        // Each picture is a file of its page; each view's lines are stored only encrypted.
        assertThat(OwnerContext.callAs(gm.id(), () -> materials.versionFiles(uploaded.versionId())))
                .filteredOn(file -> file.role().equals("picture")).hasSize(13)
                .allSatisfy(file -> assertThat(file.firstPage()).isEqualTo(file.lastPage()));
        assertThat(pageViews(uploaded.versionId())).hasSize(13).allSatisfy(view -> {
            assertThat(new String(view.content(), StandardCharsets.UTF_8)).doesNotContain("Plate");
            assertThat(view.width()).isEqualTo(1545);
        });
        assertThat(logged.list).noneMatch(event -> event.getFormattedMessage().contains("Plate")
                || String.valueOf(event.getKeyValuePairs()).contains("Plate"));

        // Matrix row "Ground": none or another one is page.ground_unknown; a page outside 1..13 is not found.
        for (String ground : new String[] {null, "scope", "reference", "REVIEW", ""}) {
            HttpResponse<String> refused = pageOf(gm, uploaded, 13, ground);
            assertThat(refused.statusCode()).as(ground).isEqualTo(400);
            assertThat(json(refused).path("code").asString()).isEqualTo("page.ground_unknown");
            assertThat(pictureOf(gm, uploaded, 13, ground).statusCode()).as(ground).isEqualTo(400);
        }
        for (String number : List.of("0", "14", "-1", "013", "1.0", "x", "99999999")) {
            HttpResponse<String> missing = get(gm, "/api/v1/materials/" + uploaded.materialId() + "/pages/" + number
                    + "?ground=review");
            assertThat(missing.statusCode()).as(number).isEqualTo(404);
            assertThat(json(missing).path("code").asString()).isEqualTo("request.not_found");
        }
    }

    @Test
    void aBlankScanHasAPictureWithNoLinesAndACrashedPageHasNoViewAtAll() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = upload(gm, pdf(MIB), "Scan.pdf", null);
        clean(uploaded, 10, "2");
        StepRow triage = offeredStep(uploaded.versionId());
        report(triage, claim(triage.jobId()), triage(triage, 1, 10, List.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 10)));
        StepRow ocr = offeredStep(uploaded.versionId());
        assertThat(outcome(ocr.jobId(), claim(ocr.jobId()), "{\"outcome\":\"failed\",\"code\":\"ingestion.step_failed\"}")
                .statusCode()).isEqualTo(204);
        // The retried step reads page by page: page 9's child crashed (unreadable, no view), page 7 is a blank scan.
        JsonNode second = claim(ocr.jobId());
        List<String> views = new ArrayList<>();
        for (int page = 1; page <= 10; page++) {
            if (page == 7) {
                UUID blank = output(ocr.jobId(), second, webp(900));
                views.add("{\"page\":7,\"picture\":{\"fileId\":\"" + blank + "\",\"width\":1545,\"height\":2000},"
                        + "\"lines\":[]}");
            } else if (page != 9) {
                views.add(pictureView(ocr, second, page, webp(1200), "Capítulo " + page));
            }
        }
        report(ocr, second, withViews(ocr(ocr, second, 1, 10, List.of(7, 9)), views));
        assertThat(state(gm, uploaded)).isEqualTo("needs_review");

        // Matrix row "Blank scan": its picture, no lines.
        JsonNode blank = json(pageOf(gm, uploaded, 7, "review"));
        assertThat(blank.path("picture").path("width").asInt()).isEqualTo(1545);
        assertThat(blank.path("lines").size()).isZero();
        assertThat(pictureOf(gm, uploaded, 7, "review").statusCode()).isEqualTo(200);
        // Matrix row "Crashed page": no view, so no picture; from Story 1.20 the page answers as unreadable, empty.
        HttpResponse<String> crashed = pageOf(gm, uploaded, 9, "review");
        assertThat(crashed.statusCode()).isEqualTo(200);
        assertThat(json(crashed).path("picture").isNull()).isTrue();
        assertThat(json(crashed).path("text").isNull()).isTrue();
        assertThat(json(crashed).path("lines").size()).isZero();
        assertThat(json(crashed).path("passages").size()).isZero();
        assertThat(json(crashed).path("outcome").asString()).isEqualTo("unreadable");
        assertThat(blank.path("outcome").asString()).isEqualTo("unreadable");
        assertThat(json(pageOf(gm, uploaded, 10, "review")).path("outcome").asString()).isEqualTo("read_by_ocr");
        assertThat(pictureOf(gm, uploaded, 9, "review").statusCode()).isEqualTo(404);
        // Matrix row "Retried batch": one view per page, the retry's.
        assertThat(pageViews(uploaded.versionId())).extracting(PageViewRow::page)
                .containsExactlyInAnyOrder(1, 2, 3, 4, 5, 6, 7, 8, 10);
        assertThat(json(pageOf(gm, uploaded, 10, "review")).path("lines").get(0).path("text").asString())
                .isEqualTo("Capítulo 10");
    }

    @Test
    void aTextPageIsServedAsItsTextWithNoPictureAndItsPassagesRanges() throws Exception {
        Gm gm = signUp();
        byte[] text = "# A\n\nUnder A.\n\n## B\n\nUnder B.\n".getBytes(StandardCharsets.UTF_8);
        Uploaded uploaded = upload(gm, text, "regras.md", null);
        JsonNode claim = claim(uploaded.jobId());
        UUID original = output(uploaded.jobId(), claim, text);
        UUID pages = output(uploaded.jobId(), claim, "{\"pages\":[]}".getBytes(StandardCharsets.UTF_8));
        report(steps(uploaded.versionId()).getFirst(), claim, "{\"pipelineVersion\":\"2\",\"pageTotal\":2,"
                + "\"original\":{\"fileId\":\"" + original + "\"},\"pages\":[" + range(1, 2, "outcome", "read_directly")
                + "],\"texts\":[{\"fileId\":\"" + pages + "\",\"firstPage\":1,\"lastPage\":2}],"
                + "\"pageViews\":[{\"page\":1,\"text\":\"# A\\n\\nUnder A.\\n\\n\"},"
                + "{\"page\":2,\"text\":\"## B\\n\\nUnder B.\\n\"}],\"next\":[" + passagesStep(2) + "]}");
        StepRow passages = offeredStep(uploaded.versionId());
        report(passages, claim(passages.jobId()), passagesReport(
                "{\"page\":2,\"sectionPath\":[\"A\",\"B\"],\"text\":\"## B\\n\\nUnder B.\",\"range\":[0,14]}"));
        assertThat(state(gm, uploaded)).isEqualTo("needs_review");

        // Matrix row "Text page": no picture, its text, and its passage's range.
        JsonNode page = json(pageOf(gm, uploaded, 2, "review"));
        assertThat(page.path("picture").isNull()).isTrue();
        assertThat(page.path("text").asString()).isEqualTo("## B\n\nUnder B.\n");
        assertThat(page.path("lines").size()).isZero();
        assertThat(page.path("pageTotal").asInt()).isEqualTo(2);
        assertThat(page.path("passages").toString()).isEqualTo("[{\"id\":\""
                + passages(uploaded.versionId()).getFirst().id() + "\",\"range\":[0,14]}]");
        HttpResponse<byte[]> picture = pictureOf(gm, uploaded, 2, "review");
        assertThat(picture.statusCode()).isEqualTo(404);
        assertThat(new String(picture.body(), StandardCharsets.UTF_8)).contains("request.not_found");
        assertThat(pageViews(uploaded.versionId())).allSatisfy(view -> assertThat(view.pictureFileId()).isNull());
    }

    @Test
    void aReportWithAnInvalidPageViewIsRefusedAndKeepsNothing() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = upload(gm, pdf(MIB), "Livro.pdf", null);
        clean(uploaded, 4, "2");
        StepRow triage = offeredStep(uploaded.versionId());
        report(triage, claim(triage.jobId()), triage(triage, 1, 4, List.of()));
        StepRow layout = offeredStep(uploaded.versionId());
        JsonNode claim = claim(layout.jobId());
        UUID picture = output(layout.jobId(), claim, webp(1000));
        String layoutReport = layout(layout, claim, 1, 4, List.of());
        // A picture another job sent back (the triage step's), never this claim's.
        UUID otherJobs = OwnerContext.callAs(gm.id(), () -> materials.versionFiles(uploaded.versionId())).stream()
                .filter(file -> file.role().equals("batch")).findFirst().orElseThrow().fileId();
        String good = "\"picture\":{\"fileId\":\"" + picture + "\",\"width\":10,\"height\":10}";
        String line = "{\"text\":\"a\",\"box\":[0,0,1,1]}";
        List<String> refused = List.of(
                // Matrix row "Bad report": a box outside 0..1, and a picture file not this claim's.
                "{\"page\":1," + good + ",\"lines\":[{\"text\":\"a\",\"box\":[0,0,1.2,1]}]}",
                "{\"page\":1,\"picture\":{\"fileId\":\"" + otherJobs + "\",\"width\":10,\"height\":10},\"lines\":[]}",
                "{\"page\":1,\"picture\":{\"fileId\":\"" + UUID.randomUUID() + "\",\"width\":10,\"height\":10},"
                        + "\"lines\":[]}",
                "{\"page\":5," + good + ",\"lines\":[]}",
                "{\"page\":0," + good + ",\"lines\":[]}",
                "{\"page\":1," + good + ",\"lines\":[]},{\"page\":1,\"text\":\"b\"}",
                "{\"page\":1,\"picture\":{\"fileId\":\"" + picture + "\",\"width\":0,\"height\":10},\"lines\":[]}",
                "{\"page\":1,\"picture\":{\"fileId\":\"" + picture + "\",\"width\":10,\"height\":10001},\"lines\":[]}",
                "{\"page\":1," + good + "}",
                "{\"page\":1," + good + ",\"lines\":[{\"text\":\"\",\"box\":[0,0,1,1]}]}",
                "{\"page\":1," + good + ",\"lines\":[{\"text\":\"" + "a".repeat(4097) + "\",\"box\":[0,0,1,1]}]}",
                "{\"page\":1," + good + ",\"lines\":[{\"text\":\"a\",\"box\":[0,0,1]}]}",
                "{\"page\":1," + good + ",\"lines\":[" + String.join(",", java.util.Collections.nCopies(10_001, line))
                        + "]}",
                "{\"page\":1," + good + ",\"lines\":[],\"text\":\"a\"}",
                "{\"page\":1}",
                "{\"page\":1,\"text\":\"" + "a".repeat(16_385) + "\"}",
                "{\"page\":1,\"text\":3}",
                "\"page\"");
        for (String views : refused) {
            HttpResponse<String> answer = outcome(layout.jobId(), claim, "{\"outcome\":\"done\",\"result\":"
                    + layoutReport.replace("\"next\":[]", "\"pageViews\":[" + views + "],\"next\":[]") + "}");
            assertThat(answer.statusCode()).as(views.length() > 200 ? views.substring(0, 200) : views).isEqualTo(400);
            assertThat(json(answer).path("code").asString()).isEqualTo("job.result_invalid");
        }
        assertThat(pageViews(uploaded.versionId())).isEmpty();
        assertThat(outcomes(uploaded.versionId())).isEmpty();
        assertThat(OwnerContext.callAs(gm.id(), () -> materials.versionFiles(uploaded.versionId())))
                .noneMatch(file -> file.role().equals("picture") || file.role().equals("text"));
        assertThat(logged.list).anyMatch(event -> String.valueOf(event.getKeyValuePairs())
                .contains("ingestion.page_view_invalid"));

        // The same report with valid views is recorded: page 4 a text page is fine, at the limits.
        report(layout, claim, layoutReport.replace("\"next\":[]", "\"pageViews\":[{\"page\":1," + good
                + ",\"lines\":[" + line + "]},{\"page\":4,\"text\":\"" + "a".repeat(16_384) + "\"}],\"next\":[]"));
        assertThat(pageViews(uploaded.versionId())).extracting(PageViewRow::page).containsExactlyInAnyOrder(1, 4);
    }

    @Test
    void aRestartRemovesThePageViewsAndTheirPictures() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = upload(gm, pdf(MIB), "Livro.pdf", null);
        Cleaned cleaned = clean(uploaded, 25, "2");
        StepRow triage = offeredStep(uploaded.versionId());
        report(triage, claim(triage.jobId()), triage(triage, 1, 20, List.of()));
        StepRow layout = offeredStep(uploaded.versionId());
        JsonNode claim = claim(layout.jobId());
        report(layout, claim, withViews(layout(layout, claim, 1, 20, List.of()),
                List.of(pictureView(layout, claim, 3, webp(1500), "Três"))));
        assertThat(pageViews(uploaded.versionId())).hasSize(1);
        UUID picture = pageViews(uploaded.versionId()).getFirst().pictureFileId();
        StepRow second = offeredStep(uploaded.versionId());

        assertThat(outcome(second.jobId(), claim(second.jobId()),
                "{\"outcome\":\"failed\",\"code\":\"ingestion.pipeline_changed\",\"retry\":false}").statusCode())
                .isEqualTo(204);

        assertThat(pageViews(uploaded.versionId())).isEmpty();
        assertThat(OwnerContext.callAs(gm.id(), () -> materials.versionFiles(uploaded.versionId())))
                .extracting(VersionFileRow::fileId).containsExactly(cleaned.original());
        assertThat(materials.files.values()).noneMatch(file -> file.fileId().equals(picture));
        assertThat(logged.list).anyMatch(event -> event.getFormattedMessage().equals("ingestion.restarted")
                && event.getKeyValuePairs().stream().anyMatch(pair -> pair.key.equals("pageViews")
                        && Integer.valueOf(1).equals(pair.value)));
    }

    @Test
    void aPictureIsNeverTheInputOfANextStep() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = upload(gm, pdf(MIB), "Livro.pdf", null);
        clean(uploaded, 25, "2");
        StepRow triage = offeredStep(uploaded.versionId());
        report(triage, claim(triage.jobId()), triage(triage, 1, 20, List.of()));
        StepRow layout = offeredStep(uploaded.versionId());
        JsonNode claim = claim(layout.jobId());
        report(layout, claim, withViews(layout(layout, claim, 1, 20, List.of()),
                List.of(pictureView(layout, claim, 3, webp(1500), "Três"))));
        UUID picture = pageViews(uploaded.versionId()).getFirst().pictureFileId();
        StepRow second = offeredStep(uploaded.versionId());
        int steps = steps(uploaded.versionId()).size();

        HttpResponse<String> refused = outcome(second.jobId(), claim(second.jobId()), "{\"outcome\":\"done\",\"result\":"
                + "{\"pipelineVersion\":\"2\",\"next\":[{\"stage\":\"layout\",\"firstPage\":21,\"lastPage\":25,"
                + "\"input\":\"" + picture + "\"}]}}");

        assertThat(refused.statusCode()).as(refused.body()).isEqualTo(400);
        assertThat(json(refused).path("code").asString()).isEqualTo("job.result_invalid");
        assertThat(steps(uploaded.versionId())).hasSize(steps);
    }

    @Test
    void anotherOwnersPageAndPictureAreNotFoundAndLeakNoId() throws Exception {
        Gm a = signUp();
        Gm b = signUp();
        Uploaded uploaded = upload(a, pdf(MIB), "Segredo.pdf", null);
        clean(uploaded, 2, "2");
        StepRow triage = offeredStep(uploaded.versionId());
        report(triage, claim(triage.jobId()), triage(triage, 1, 2, List.of()));
        StepRow layout = offeredStep(uploaded.versionId());
        JsonNode claim = claim(layout.jobId());
        report(layout, claim, withViews(layout(layout, claim, 1, 2, List.of()),
                List.of(pictureView(layout, claim, 1, webp(1000), "Segredo"))));
        assertThat(state(a, uploaded)).isEqualTo("needs_review");
        assertThat(pageOf(a, uploaded, 1, "review").statusCode()).isEqualTo(200);
        PageViewRow theirs = pageViews(uploaded.versionId()).getFirst();

        // Matrix row "Two owners": B asks A's page and picture: the same not found as an unknown or malformed id.
        JsonNode expected = json(get(b, "/api/v1/materials/" + UUID.randomUUID() + "/pages/1?ground=review"));
        for (String material : List.of(uploaded.materialId(), UUID.randomUUID().toString(), "not-a-uuid")) {
            for (String path : List.of("/api/v1/materials/" + material + "/pages/1?ground=review",
                    "/api/v1/materials/" + material + "/pages/1/picture?ground=review")) {
                HttpResponse<String> answer = get(b, path);
                assertThat(answer.statusCode()).as(path).isEqualTo(404);
                assertThat(json(answer).path("code").asString()).isEqualTo(expected.path("code").asString());
                assertThat(answer.body()).doesNotContain(uploaded.materialId()).doesNotContain("Segredo")
                        .doesNotContain(theirs.id().toString()).doesNotContain(uploaded.versionId().toString());
            }
        }
        OwnerContext.runAs(b.id(), () -> {
            assertThat(materials.findPageView(uploaded.versionId(), 1)).isEmpty();
            assertThat(reads.page(UUID.fromString(uploaded.materialId()), 1, Materials.Ground.REVIEW)).isEmpty();
            assertThat(reads.picture(UUID.fromString(uploaded.materialId()), 1, Materials.Ground.REVIEW)).isEmpty();
        });
        // B cannot write a page view naming A's version, nor remove A's.
        assertThatThrownBy(() -> OwnerContext.runAs(b.id(), () -> new TransactionTemplate(transactions)
                .executeWithoutResult(status -> materials.insertPageView(new PageViewRow(UUID.randomUUID(), b.id(),
                        uploaded.versionId(), 2, null, null, null, new byte[] {1}, Instant.now())))))
                .isInstanceOf(IllegalStateException.class);
        OwnerContext.runAs(b.id(), () -> new TransactionTemplate(transactions).executeWithoutResult(status ->
                assertThat(materials.deletePageViews(uploaded.versionId())).isZero()));
        assertThat(pageViews(uploaded.versionId())).hasSize(1);
    }

    @Test
    void aFailedVersionServesNoPage() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = upload(gm, pdf(MIB), "Livro.pdf", null);
        clean(uploaded, 25, "2");
        StepRow triage = offeredStep(uploaded.versionId());
        report(triage, claim(triage.jobId()), triage(triage, 1, 20, List.of()));
        StepRow layout = offeredStep(uploaded.versionId());
        JsonNode claim = claim(layout.jobId());
        report(layout, claim, withViews(layout(layout, claim, 1, 20, List.of()),
                List.of(pictureView(layout, claim, 1, webp(1000), "Um"))));
        StepRow next = offeredStep(uploaded.versionId());
        assertThat(outcome(next.jobId(), claim(next.jobId()),
                "{\"outcome\":\"failed\",\"code\":\"ingestion.step_failed\",\"retry\":false}").statusCode())
                .isEqualTo(204);

        assertThat(state(gm, uploaded)).isEqualTo("failed");
        assertThat(pageViews(uploaded.versionId())).hasSize(1);
        assertThat(pageOf(gm, uploaded, 1, "review").statusCode()).isEqualTo(404);
        assertThat(pictureOf(gm, uploaded, 1, "review").statusCode()).isEqualTo(404);
    }

    // --- Story 1.19 helpers

    /** A WebP file's first bytes, then zeros: the backend never parses a picture. */
    private static byte[] webp(int size) {
        byte[] content = new byte[size];
        byte[] head = {'R', 'I', 'F', 'F', 0, 0, 0, 0, 'W', 'E', 'B', 'P', 'V', 'P', '8', ' '};
        System.arraycopy(head, 0, content, 0, head.length);
        return content;
    }

    /** A picture page's view: a picture sent back on this claim, 1545 by 2000 pixels, and one line. */
    private String pictureView(StepRow step, JsonNode claim, int page, byte[] picture, String line) throws Exception {
        UUID file = output(step.jobId(), claim, picture);
        return "{\"page\":" + page + ",\"picture\":{\"fileId\":\"" + file + "\",\"width\":1545,\"height\":2000},"
                + "\"lines\":[{\"text\":\"" + line + "\",\"box\":[0.1,0.2,0.9,0.25]}]}";
    }

    /** A reading report (which ends with an empty {@code next}) with these page views. */
    private static String withViews(String report, List<String> views) {
        return report.replace("\"next\":[]", "\"pageViews\":[" + String.join(",", views) + "],\"next\":[]");
    }

    private HttpResponse<String> pageOf(Gm gm, Uploaded uploaded, int page, String ground) throws Exception {
        return get(gm, "/api/v1/materials/" + uploaded.materialId() + "/pages/" + page
                + (ground == null ? "" : "?ground=" + ground));
    }

    private HttpResponse<byte[]> pictureOf(Gm gm, Uploaded uploaded, int page, String ground) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(uri("/api/v1/materials/" + uploaded.materialId() + "/pages/" + page
                        + "/picture" + (ground == null ? "" : "?ground=" + ground)))
                .header("Authorization", "Bearer " + CREDENTIAL).header("X-Session-Token", gm.session())
                .header("Accept", "image/avif,image/webp,*/*").GET().build();
        return client.send(request, HttpResponse.BodyHandlers.ofByteArray());
    }

    private List<PageViewRow> pageViews(UUID versionId) {
        return materials.pageViews.values().stream().filter(row -> row.versionId().equals(versionId))
                .sorted(Comparator.comparingInt(PageViewRow::page)).toList();
    }

    // --- Story 1.20: the quality report and the GM's actions

    @Test
    void acceptMakesTheVersionReadyOnceAndOnlyThenAreItsPassagesRead() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = upload(gm, pdf(MIB), "Livro.pdf", null);
        StepRow passages = passagesStepAfterReading(uploaded, 2);
        report(passages, claim(passages.jobId()), passagesReport(passage(1, "Texto", "A"))
                .replace("\"outline\":[]", "\"outline\":[" + section(1, "A", 1) + "]"));
        assertThat(state(gm, uploaded)).isEqualTo("needs_review");
        UUID passageId = passages(uploaded.versionId()).getFirst().id();

        // Matrix row "Nothing to reprocess": no page is unreadable, so no reprocess, and a post of it is refused.
        assertThat(actions(gm, uploaded)).containsExactly("accept", "discard");
        refused(act(gm, uploaded, "reprocess"), "material.action_unavailable");
        refused(act(gm, uploaded, "retry"), "material.action_unavailable");
        assertThat(state(gm, uploaded)).isEqualTo("needs_review");
        // Matrix row "Passage gate": a version that needs review gives no passage.
        assertThat(OwnerContext.callAs(gm.id(), () -> TestMaterials.passage(reads, passageId))).isEmpty();

        // Matrix row "Accept".
        HttpResponse<String> accepted = act(gm, uploaded, "accept");
        assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(200);
        assertThat(accepted.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        assertThat(json(accepted).path("state").asString()).isEqualTo("ready");
        assertThat(json(accepted).path("actions").toString()).isEqualTo("[\"reprocess\"]");
        assertThat(json(accepted).path("id").asString()).isEqualTo(uploaded.materialId());
        assertThat(OwnerContext.callAs(gm.id(), () -> TestMaterials.passage(reads, passageId))).isPresent();
        // The report stays readable, and so do the pages.
        assertThat(get(gm, "/api/v1/materials/" + uploaded.materialId() + "/report").statusCode()).isEqualTo(200);

        // Matrix row "Accept twice"; and a ready version is never discarded in place (AD-15). Story 3.4: its
        // reprocess is a new version (acceptedVersionReprocessIsANewVersionFromACopiedOriginal).
        for (String action : List.of("accept", "retry", "discard")) {
            refused(act(gm, uploaded, action), "material.action_unavailable");
        }
        assertThat(state(gm, uploaded)).isEqualTo("ready");
        assertThat(logged.list).noneMatch(event -> event.getFormattedMessage().contains("Texto")
                || String.valueOf(event.getKeyValuePairs()).contains("Texto"));
    }

    @Test
    void acceptingANewerVersionSupersedesTheReadyOneBeforeIt() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = upload(gm, pdf(MIB), "Livro.pdf", null);
        clean(uploaded, 1, "2");
        readUntilReview(gm, uploaded, List.of(), List.of());
        accept(gm, uploaded);
        // A newer version of the same material that needs review (only Story 3.x creates one through the API).
        UUID newer = UUID.randomUUID();
        Instant later = materials.versions.get(uploaded.versionId()).createdAt().plusSeconds(60);
        OwnerContext.runAs(gm.id(), () -> new TransactionTemplate(transactions).executeWithoutResult(status ->
                materials.insertVersion(new VersionRow(newer, gm.id(), UUID.fromString(uploaded.materialId()),
                        "needs_review", "pdf", 1L, later, later, 1, "2", null))));
        assertThat(actions(gm, uploaded)).containsExactly("accept", "discard");

        accept(gm, uploaded);

        assertThat(materials.versions.get(newer).state()).isEqualTo("ready");
        assertThat(materials.versions.get(uploaded.versionId()).state()).isEqualTo("superseded");
    }

    // --- Story 3.4: replace a material, reprocess an accepted version

    @Test
    void aReplacementGoesThroughReviewWhileTheOldVersionServesAndItsAcceptSupersedesTheOldOne() throws Exception {
        Gm gm = signUp();
        Uploaded first = upload(gm, pdf(MIB), "Livro.pdf", null);
        cleanReport(first.jobId(), claim(first.jobId()), 1, "2", true);
        readUntilReview(gm, first, List.of(), List.of(1));
        accept(gm, first);
        // Its index changes would hold the ingestion lane: this test reads ingestion only.
        endEveryUnendedJob();
        UUID oldPassage = passages(first.versionId()).getFirst().id();

        // Matrix row "Replace": a new uploading version of the same material, which the material shows.
        Uploaded second = replace(gm, first.materialId(), pdf(MIB + 5), "Livro 2a impressao.pdf");

        assertThat(second.materialId()).isEqualTo(first.materialId());
        assertThat(second.versionId()).isNotEqualTo(first.versionId());
        assertThat(materials.materials).containsKey(UUID.fromString(first.materialId()));
        assertThat(materials.versions.get(first.versionId()).state()).isEqualTo("ready");
        JsonNode waiting = json(get(gm, "/api/v1/materials/" + first.materialId()));
        assertThat(waiting.path("state").asString()).isEqualTo("waiting");
        assertThat(waiting.path("name").asString()).isEqualTo("Livro.pdf");
        assertThat(waiting.path("size").asLong()).isEqualTo(MIB + 5);
        assertThat(waiting.path("serving").toString()).isEqualTo("{\"pages\":1,\"size\":" + MIB + "}");
        assertThat(waiting.path("actions").size()).isZero();
        // The old version keeps serving while the new one is processed.
        assertThat(OwnerContext.callAs(gm.id(), () -> TestMaterials.passage(reads, oldPassage))).isPresent();

        cleanReport(second.jobId(), claim(second.jobId()), 1, "2", true);
        readUntilReview(gm, second, List.of(), List.of(1));
        JsonNode review = json(get(gm, "/api/v1/materials/" + first.materialId()));
        assertThat(review.path("state").asString()).isEqualTo("needs_review");
        assertThat(review.path("serving").path("pages").asInt()).isEqualTo(1);
        assertThat(actions(gm, second)).containsExactly("accept", "discard");
        assertThat(OwnerContext.callAs(gm.id(), () -> TestMaterials.passage(reads, oldPassage))).isPresent();
        UUID newPassage = passages(second.versionId()).getFirst().id();
        assertThat(OwnerContext.callAs(gm.id(), () -> TestMaterials.passage(reads, newPassage))).isEmpty();
        // The review ground serves the version under review.
        assertThat(pageOf(gm, second, 1, "review").statusCode()).isEqualTo(200);

        // Matrix row "Accept replacement": new ready, old superseded with its rows kept.
        HttpResponse<String> accepted = act(gm, second, "accept");

        assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(200);
        assertThat(json(accepted).path("state").asString()).isEqualTo("ready");
        assertThat(json(accepted).path("serving").isNull()).isTrue();
        assertThat(json(accepted).path("actions").toString()).isEqualTo("[\"reprocess\"]");
        assertThat(materials.versions.get(second.versionId()).state()).isEqualTo("ready");
        assertThat(materials.versions.get(first.versionId()).state()).isEqualTo("superseded");
        assertThat(passages(first.versionId())).extracting(PassageRow::id).containsExactly(oldPassage);
        assertThat(OwnerContext.callAs(gm.id(), () -> TestMaterials.passage(reads, newPassage))).isPresent();
        assertThat(OwnerContext.callAs(gm.id(), () -> TestMaterials.passage(reads, oldPassage))).isEmpty();
        assertThat(indexChanges(second.versionId())).isNotEmpty();
        assertThat(logged.list).noneMatch(event -> event.getFormattedMessage().contains("impressao")
                || String.valueOf(event.getKeyValuePairs()).contains("impressao"));
    }

    @Test
    void aDiscardedOrExpiredReplacementLeavesTheMaterialReadyOnTheOldVersion() throws Exception {
        Gm gm = signUp();
        Uploaded first = upload(gm, pdf(MIB), "Livro.pdf", null);
        cleanReport(first.jobId(), claim(first.jobId()), 1, "2", true);
        readUntilReview(gm, first, List.of(), List.of(1));
        accept(gm, first);
        // Its index changes would hold the ingestion lane: this test reads ingestion only.
        endEveryUnendedJob();
        UUID oldPassage = passages(first.versionId()).getFirst().id();

        // Matrix row "Discard replacement".
        Uploaded second = replace(gm, first.materialId(), pdf(MIB), "Livro.pdf");
        cleanReport(second.jobId(), claim(second.jobId()), 1, "2", true);
        readUntilReview(gm, second, List.of(), List.of(1));
        HttpResponse<String> discarded = act(gm, second, "discard");

        assertThat(discarded.statusCode()).as(discarded.body()).isEqualTo(200);
        assertThat(json(discarded).path("state").asString()).isEqualTo("ready");
        assertThat(json(discarded).path("serving").isNull()).isTrue();
        assertThat(json(discarded).path("actions").toString()).isEqualTo("[\"reprocess\"]");
        assertThat(materials.versions.get(second.versionId()).state()).isEqualTo("discarded");
        assertThat(materials.versions.get(first.versionId()).state()).isEqualTo("ready");
        assertThat(OwnerContext.callAs(gm.id(), () -> TestMaterials.passage(reads, oldPassage))).isPresent();
        assertThat(pageOf(gm, first, 1, "review").statusCode()).isEqualTo(200);
        List<String> ready = new ArrayList<>();
        json(get(gm, "/api/v1/materials?state=ready")).path("items")
                .forEach(item -> ready.add(item.path("id").asString()));
        assertThat(ready).contains(first.materialId());

        // An unfinished replacement that the upload sweep expires.
        HttpResponse<String> created = send("POST", "/api/v1/uploads", null, session(gm), "Tus-Resumable", TUS,
                "Upload-Length", "1000", "Upload-Metadata", replacementMetadata("Livro.pdf", first.materialId()));
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        assertThat(state(gm, first)).isEqualTo("uploading");
        String location = created.headers().firstValue("Location").orElseThrow();
        UUID open = UUID.fromString(location.substring(location.lastIndexOf('/') + 1));
        uploads.change(open, row -> expiring(row, Instant.now().minusSeconds(1)));
        uploadSweep.sweep();

        assertThat(state(gm, first)).isEqualTo("ready");
        assertThat(materials.versions.get(first.versionId()).state()).isEqualTo("ready");
        assertThat(json(get(gm, "/api/v1/materials/" + first.materialId())).path("serving").isNull()).isTrue();
    }

    @Test
    void aReplacementIsRefusedWhileAVersionIsOnItsWayOrWhenNoneIsReady() throws Exception {
        Gm gm = signUp();
        Uploaded first = upload(gm, pdf(MIB), "Livro.pdf", null);
        int versions = materials.versions.size();

        // Matrix row "Busy": the first version is still on its way (waiting, then needs review).
        refused(replacement(gm, first.materialId()), "material.version_in_progress");
        cleanReport(first.jobId(), claim(first.jobId()), 1, "2", true);
        readUntilReview(gm, first, List.of(), List.of());
        refused(replacement(gm, first.materialId()), "material.version_in_progress");
        assertThat(materials.versions).hasSize(versions);

        // Matrix row "Not ready": every version discarded.
        assertThat(act(gm, first, "discard").statusCode()).isEqualTo(200);
        refused(replacement(gm, first.materialId()), "material.not_ready");
        assertThat(materials.versions).hasSize(versions);
        assertThat(state(gm, first)).isEqualTo("discarded");
    }

    @Test
    void acceptedVersionReprocessIsANewVersionFromACopiedOriginal() throws Exception {
        Gm gm = signUp();
        Uploaded first = upload(gm, pdf(MIB), "Livro.pdf", null);
        Cleaned cleaned = cleanReport(first.jobId(), claim(first.jobId()), 1, "2", true);
        readUntilReview(gm, first, List.of(), List.of());
        accept(gm, first);
        // Its index changes would hold the ingestion lane: this test reads ingestion only.
        endEveryUnendedJob();
        VersionRow acceptedRow = materials.versions.get(first.versionId());
        List<VersionFileRow> acceptedFiles = materials.files.values().stream()
                .filter(file -> file.versionId().equals(first.versionId())).toList();
        List<PassageRow> acceptedPassages = passages(first.versionId());
        List<IndexChangeRow> acceptedChanges = indexChanges(first.versionId());
        byte[] original = readBack(gm.id(), cleaned.original(), 1);

        // Matrix row "Reprocess accepted".
        HttpResponse<String> reprocessed = act(gm, first, "reprocess");

        assertThat(reprocessed.statusCode()).as(reprocessed.body()).isEqualTo(200);
        assertThat(json(reprocessed).path("state").asString()).isEqualTo("waiting");
        assertThat(json(reprocessed).path("serving").toString()).isEqualTo("{\"pages\":1,\"size\":" + MIB + "}");
        assertThat(json(reprocessed).path("actions").size()).isZero();
        VersionRow fresh = materials.versions.values().stream()
                .filter(version -> version.materialId().toString().equals(first.materialId())
                        && !version.id().equals(first.versionId())).findFirst().orElseThrow();
        assertThat(fresh.state()).isEqualTo("waiting");
        assertThat(fresh.format()).isEqualTo("pdf");
        assertThat(fresh.pageTotal()).isEqualTo(1);
        assertThat(fresh.pipelineVersion()).isNull();
        VersionFileRow copy = materials.files.values().stream().filter(file -> file.versionId().equals(fresh.id()))
                .collect(java.util.stream.Collectors.collectingAndThen(java.util.stream.Collectors.toList(),
                        List::getFirst));
        assertThat(copy.role()).isEqualTo("original");
        assertThat(copy.fileId()).isNotEqualTo(cleaned.original());
        assertThat(readBack(gm.id(), copy.fileId(), copy.pieceCount())).isEqualTo(original);
        // The accepted version is not changed in any way.
        assertThat(materials.versions.get(first.versionId())).isEqualTo(acceptedRow);
        assertThat(materials.files.values().stream().filter(file -> file.versionId().equals(first.versionId())))
                .containsExactlyInAnyOrderElementsOf(acceptedFiles);
        assertThat(readBack(gm.id(), cleaned.original(), 1)).isEqualTo(original);
        assertThat(passages(first.versionId())).isEqualTo(acceptedPassages);
        assertThat(indexChanges(first.versionId())).isEqualTo(acceptedChanges);
        // While it is on its way, neither another reprocess nor a replacement starts.
        refused(act(gm, first, "reprocess"), "material.action_unavailable");
        refused(replacement(gm, first.materialId()), "material.version_in_progress");

        // Its first step reads the copy as a restart does: the clean stage, from the stored original.
        StepRow step = steps(fresh.id()).getFirst();
        assertThat(step.stage()).isEqualTo("clean");
        assertThat(step.inputFileId()).isEqualTo(copy.fileId());
        JsonNode claim = claim(step.jobId());
        assertThat(claim.path("input").path("input").asString()).isEqualTo("source");
        assertThat(claim.path("input").path("inputFileId").asString()).isEqualTo(copy.fileId().toString());
        assertThat(claim.path("input").has("pipelineVersion")).isFalse();
        assertThat(input(step.jobId(), claim, "source").body()).isEqualTo(original);
        Uploaded again = new Uploaded(first.materialId(), fresh.id(), null, step.jobId());
        cleanReport(step.jobId(), claim, 1, "2", true);
        // The clean report's original replaces the copy, whose pieces go.
        assertThat(files.fileExists(gm.id(), copy.fileId())).isFalse();
        assertThat(files.fileExists(gm.id(), cleaned.original())).isTrue();
        readUntilReview(gm, again, List.of(), List.of());
        accept(gm, again);

        assertThat(materials.versions.get(fresh.id()).state()).isEqualTo("ready");
        assertThat(materials.versions.get(first.versionId()).state()).isEqualTo("superseded");
        assertThat(passages(first.versionId())).isEqualTo(acceptedPassages);
    }

    @Test
    void anotherOwnersMaterialIsNeverReplacedNorReprocessed() throws Exception {
        Gm gm = signUp();
        Gm other = signUp();
        Uploaded first = upload(gm, pdf(MIB), "Livro.pdf", null);
        cleanReport(first.jobId(), claim(first.jobId()), 1, "2", true);
        readUntilReview(gm, first, List.of(), List.of());
        accept(gm, first);
        // Its index changes would hold the ingestion lane: this test reads ingestion only.
        endEveryUnendedJob();
        int versions = materials.versions.size();

        // Matrix row "Other owner".
        HttpResponse<String> replaced = replacement(other, first.materialId());
        assertThat(replaced.statusCode()).as(replaced.body()).isEqualTo(404);
        assertThat(json(replaced).path("code").asString()).isEqualTo("request.not_found");
        HttpResponse<String> set = send("POST", "/api/v1/image-sets", ("{\"name\":\"Fotos\",\"material\":\""
                + first.materialId() + "\",\"images\":[{\"name\":\"a.jpg\",\"length\":10}]}")
                .getBytes(StandardCharsets.UTF_8), session(other), "Content-Type", "application/json");
        assertThat(set.statusCode()).as(set.body()).isEqualTo(404);
        HttpResponse<String> reprocessed = act(other, first, "reprocess");
        assertThat(reprocessed.statusCode()).as(reprocessed.body()).isEqualTo(404);
        assertThat(materials.versions).hasSize(versions);
        assertThat(state(gm, first)).isEqualTo("ready");
    }

    @Test
    void anImageSetReplacesAMaterialAsANewVersionOfIt() throws Exception {
        Gm gm = signUp();
        Uploaded first = upload(gm, pdf(MIB), "Livro.pdf", null);
        cleanReport(first.jobId(), claim(first.jobId()), 1, "2", true);
        readUntilReview(gm, first, List.of(), List.of());
        accept(gm, first);
        // Its index changes would hold the ingestion lane: this test reads ingestion only.
        endEveryUnendedJob();
        int materialsBefore = materials.materials.size();

        HttpResponse<String> created = send("POST", "/api/v1/image-sets", ("{\"name\":\"Livro.pdf\",\"material\":\""
                + first.materialId() + "\",\"images\":[{\"name\":\"a.jpg\",\"length\":1000}]}")
                .getBytes(StandardCharsets.UTF_8), session(gm), "Content-Type", "application/json");

        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        assertThat(json(created).path("materialId").asString()).isEqualTo(first.materialId());
        UUID setId = UUID.fromString(json(created).path("id").asString());
        assertThat(materials.versions.get(setId).materialId()).hasToString(first.materialId());
        assertThat(materials.materials).hasSize(materialsBefore);
        UUID member = UUID.fromString(json(created).path("images").get(0).path("uploadId").asString());
        assertThat(sendImage(gm, member, jpeg(1000)).statusCode()).isEqualTo(201);
        assertThat(materials.versions.get(setId).state()).isEqualTo("waiting");
        assertThat(json(get(gm, "/api/v1/materials/" + first.materialId())).path("serving").path("pages").asInt())
                .isEqualTo(1);
        assertThat(materials.versions.get(first.versionId()).state()).isEqualTo("ready");
        // A set that names the material with anything else said about it is refused.
        HttpResponse<String> mixed = send("POST", "/api/v1/image-sets", ("{\"name\":\"x\",\"kind\":\"other\","
                + "\"material\":\"" + first.materialId() + "\",\"images\":[{\"name\":\"a.jpg\",\"length\":10}]}")
                .getBytes(StandardCharsets.UTF_8), session(gm), "Content-Type", "application/json");
        assertThat(mixed.statusCode()).as(mixed.body()).isEqualTo(400);
        assertThat(json(mixed).path("code").asString()).isEqualTo("upload.metadata_invalid");
    }

    /** A replacement of the material {@code materialId}, completed: as {@link #upload}, its new version's ids. */
    private Uploaded replace(Gm gm, String materialId, byte[] content, String name) throws Exception {
        return upload(gm, content, name, null, replacementMetadata(name, materialId));
    }

    /** The creation of a 1000-byte replacement of {@code materialId}, as answered. */
    private HttpResponse<String> replacement(Gm gm, String materialId) throws Exception {
        return send("POST", "/api/v1/uploads", null, session(gm), "Tus-Resumable", TUS, "Upload-Length", "1000",
                "Upload-Metadata", replacementMetadata("Livro.pdf", materialId));
    }

    private static String replacementMetadata(String name, String materialId) {
        Base64.Encoder base64 = Base64.getEncoder();
        return "filename " + base64.encodeToString(name.getBytes(StandardCharsets.UTF_8)) + ",material "
                + base64.encodeToString(materialId.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void reprocessReadsTheUnreadablePagesAgainByCopiesOfTheStepsThatReadThem() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = upload(gm, pdf(MIB), "Livro.pdf", null);
        List<UUID> batches = cleanIn(uploaded, 45, true, 30, 45);
        readUntilReview(gm, uploaded, List.of(9, 40, 41), List.of(8, 9));
        assertThat(actions(gm, uploaded)).containsExactly("accept", "reprocess", "discard");
        UUID pictureOf9 = pageViews(uploaded.versionId()).stream().filter(view -> view.page() == 9).findFirst()
                .orElseThrow().pictureFileId();

        // The report: the outline, the unreadable pages as runs, and the facts.
        HttpResponse<String> answer = get(gm, "/api/v1/materials/" + uploaded.materialId() + "/report");
        assertThat(answer.statusCode()).isEqualTo(200);
        assertThat(answer.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        assertThat(json(answer).toString()).isEqualTo("{\"outline\":[{\"level\":1,\"title\":\"A\",\"page\":1}],"
                + "\"unreadable\":[{\"firstPage\":9,\"lastPage\":9},{\"firstPage\":40,\"lastPage\":41}],"
                + "\"warnings\":[{\"code\":\"report.pages_unreadable\",\"count\":3},"
                + "{\"code\":\"report.pages_unopened\",\"count\":2}],\"records\":[]}");
        int stepsBefore = steps(uploaded.versionId()).size();

        // Matrix row "Reprocess": pages 9 and 40-41, read by two layout steps, give two new steps.
        HttpResponse<String> reprocessed = act(gm, uploaded, "reprocess");
        assertThat(reprocessed.statusCode()).as(reprocessed.body()).isEqualTo(200);
        assertThat(json(reprocessed).path("state").asString()).isEqualTo("processing");
        assertThat(json(reprocessed).path("actions").size()).isZero();
        List<StepRow> added = steps(uploaded.versionId()).stream().filter(step -> step.endedAt() == null)
                .sorted(Comparator.comparing(StepRow::firstPage)).toList();
        assertThat(steps(uploaded.versionId())).hasSize(stepsBefore + 3);
        assertThat(added).extracting(StepRow::stage, StepRow::firstPage, StepRow::lastPage, StepRow::inputFileId,
                        StepRow::inputTexts)
                .containsExactly(tuple("passages", 1, 45, null, true), tuple("layout", 9, 9, batches.get(0), false),
                        tuple("layout", 40, 41, batches.get(1), false));
        assertThat(added.getFirst().jobId()).isNull();
        // Its unreadable outcomes go, with those pages' views and pictures, and the passages and outline (held).
        assertThat(outcomes(uploaded.versionId())).noneMatch(range -> range.value().equals("unreadable"));
        assertThat(pageViews(uploaded.versionId())).extracting(PageViewRow::page).containsExactly(8);
        assertThat(materials.files.values()).noneMatch(file -> file.fileId().equals(pictureOf9));
        assertThat(files.fileExists(gm.id(), pictureOf9)).isFalse();
        assertThat(passages(uploaded.versionId())).isEmpty();
        assertThat(materials.outlines.values()).noneMatch(row -> row.versionId().equals(uploaded.versionId()));
        assertThat(get(gm, "/api/v1/materials/" + uploaded.materialId() + "/report").statusCode()).isEqualTo(404);

        // The copies read the pages in one child (attempt 1), and the chain's end brings the version back.
        StepRow nine = offeredStep(uploaded.versionId());
        JsonNode nineClaim = claim(nine.jobId());
        assertThat(nineClaim.path("attempt").asInt()).isEqualTo(1);
        assertThat(nineClaim.path("input").path("firstPage").asInt()).isEqualTo(9);
        assertThat(nineClaim.path("input").path("inputFileId").asString()).isEqualTo(batches.get(0).toString());
        report(nine, nineClaim, withViews(layout(nine, nineClaim, 9, 9, List.of()),
                List.of(pictureView(nine, nineClaim, 9, webp(1000), "Nove"))));
        readUntilReview(gm, uploaded, List.of(), List.of());
        assertThat(json(get(gm, "/api/v1/materials/" + uploaded.materialId() + "/report")).path("unreadable").size())
                .isZero();
        assertThat(actions(gm, uploaded)).containsExactly("accept", "discard");
        assertThat(json(pageOf(gm, uploaded, 9, "review")).path("lines").get(0).path("text").asString())
                .isEqualTo("Nove");
        assertThat(passages(uploaded.versionId())).hasSize(1);
    }

    @Test
    void reprocessAfterATriageCrashCopiesTheTriageStep() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = upload(gm, pdf(MIB), "Scan.pdf", null);
        Cleaned cleaned = clean(uploaded, 10, "2");
        StepRow triage = offeredStep(uploaded.versionId());
        // The retried triage read page by page, and page 7's child crashed: no layer, unreadable.
        report(triage, claim(triage.jobId()), "{\"pipelineVersion\":\"2\",\"layers\":[" + range(1, 6, "layer", "text")
                + "," + range(8, 10, "layer", "text") + "],\"pages\":[" + range(7, 7, "outcome", "unreadable") + "],"
                + "\"next\":[" + nextStep(triage, "layout", 1, 6) + "," + nextStep(triage, "layout", 8, 10) + "]}");
        readUntilReview(gm, uploaded, List.of(), List.of());
        assertThat(json(get(gm, "/api/v1/materials/" + uploaded.materialId() + "/report")).path("warnings").toString())
                .isEqualTo("[{\"code\":\"report.pages_unreadable\",\"count\":1},"
                        + "{\"code\":\"report.pages_unopened\",\"count\":1},"
                        + "{\"code\":\"report.outline_empty\",\"count\":0}]");

        // Matrix row "Reprocess, triage crash": page 7 has no layer, so only triage covers it.
        assertThat(act(gm, uploaded, "reprocess").statusCode()).isEqualTo(200);

        assertThat(steps(uploaded.versionId())).filteredOn(step -> step.endedAt() == null).singleElement()
                .satisfies(step -> {
                    assertThat(step.stage()).isEqualTo("triage");
                    assertThat(step.firstPage()).isEqualTo(7);
                    assertThat(step.lastPage()).isEqualTo(7);
                    assertThat(step.inputFileId()).isEqualTo(cleaned.batches().getFirst());
                });
        readUntilReview(gm, uploaded, List.of(), List.of());
        assertThat(layers(uploaded.versionId())).extracting(PageRangeRow::firstPage).contains(7);
        assertThat(actions(gm, uploaded)).containsExactly("accept", "discard");
    }

    @Test
    void aBlankPageComesBackUnreadableAndReprocessPastTheStepCapIsRefusedAndChangesNothing() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = upload(gm, pdf(MIB), "Branco.pdf", null);
        clean(uploaded, 1, "2");
        readUntilReview(gm, uploaded, List.of(1), List.of());
        // One page: at most 4 x 1 + 1 = 5 steps. Clean, triage and layout are 3; each reprocess adds one.
        for (int round = 0; round < 2; round++) {
            assertThat(act(gm, uploaded, "reprocess").statusCode()).isEqualTo(200);
            readUntilReview(gm, uploaded, List.of(1), List.of());
            assertThat(json(get(gm, "/api/v1/materials/" + uploaded.materialId() + "/report")).path("unreadable")
                    .toString()).isEqualTo("[{\"firstPage\":1,\"lastPage\":1}]");
        }
        assertThat(steps(uploaded.versionId())).hasSize(5);

        HttpResponse<String> answer = act(gm, uploaded, "reprocess");

        refused(answer, "ingestion.too_many_steps");
        assertThat(steps(uploaded.versionId())).hasSize(5);
        assertThat(state(gm, uploaded)).isEqualTo("needs_review");
        assertThat(outcomes(uploaded.versionId())).extracting(PageRangeRow::value).containsExactly("unreadable");
    }

    @Test
    void retryStartsAFailedVersionAgainFromItsOriginal() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = upload(gm, pdf(MIB), "Livro.pdf", null);
        Cleaned cleaned = clean(uploaded, 25, "2");
        StepRow triage = offeredStep(uploaded.versionId());
        report(triage, claim(triage.jobId()), triage(triage, triage.firstPage(), triage.lastPage(), List.of()));
        StepRow next = offeredStep(uploaded.versionId());
        assertThat(outcome(next.jobId(), claim(next.jobId()),
                "{\"outcome\":\"failed\",\"code\":\"ingestion.step_failed\",\"retry\":false}").statusCode())
                .isEqualTo(204);
        assertThat(state(gm, uploaded)).isEqualTo("failed");
        assertThat(actions(gm, uploaded)).containsExactly("retry", "discard");
        assertThat(get(gm, "/api/v1/materials/" + uploaded.materialId() + "/report").statusCode()).isEqualTo(404);

        // Matrix row "Retry": processing, from the original.
        HttpResponse<String> retried = act(gm, uploaded, "retry");

        assertThat(retried.statusCode()).as(retried.body()).isEqualTo(200);
        assertThat(json(retried).path("state").asString()).isEqualTo("processing");
        assertThat(json(retried).path("actions").size()).isZero();
        assertThat(json(retried).has("failure")).isFalse();
        StepRow first = offeredStep(uploaded.versionId());
        assertThat(first.stage()).isEqualTo("clean");
        assertThat(first.inputFileId()).isEqualTo(cleaned.original());
        assertThat(layers(uploaded.versionId())).isEmpty();
        assertThat(OwnerContext.callAs(gm.id(), () -> materials.versionFiles(uploaded.versionId())))
                .extracting(VersionFileRow::role).containsExactly("original");
        assertThat(materials.versions.get(uploaded.versionId()).pipelineVersion()).isNull();
        JsonNode claim = claim(first.jobId());
        assertThat(claim.path("input").path("inputFileId").asString()).isEqualTo(cleaned.original().toString());
        cleanReport(first.jobId(), claim, 25, "3");
        assertThat(state(gm, uploaded)).isEqualTo("processing");
        refused(act(gm, uploaded, "retry"), "material.action_unavailable");
    }

    @Test
    void retryWithoutAnOriginalStartsAgainFromTheRawUpload() throws Exception {
        Gm gm = signUp();
        byte[] content = pdf(MIB + 5);
        Uploaded uploaded = upload(gm, content, "Livro.pdf", null);
        assertThat(outcome(uploaded.jobId(), claim(uploaded.jobId()),
                "{\"outcome\":\"failed\",\"code\":\"ingestion.step_failed\",\"retry\":false}").statusCode())
                .isEqualTo(204);
        assertThat(actions(gm, uploaded)).containsExactly("retry", "discard");

        HttpResponse<String> retried = act(gm, uploaded, "retry");
        assertThat(retried.statusCode()).as(retried.body()).isEqualTo(200);

        StepRow first = offeredStep(uploaded.versionId());
        assertThat(first.stage()).isEqualTo("clean");
        assertThat(first.inputFileId()).isEqualTo(uploaded.uploadId());
        JsonNode claim = claim(first.jobId());
        HttpResponse<byte[]> source = input(first.jobId(), claim, "source");
        assertThat(source.statusCode()).isEqualTo(200);
        assertThat(source.body()).isEqualTo(content);
    }

    @Test
    void aVersionThatNeedsAPasswordCanOnlyBeDiscarded() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = upload(gm, pdf(MIB), "Fechado.pdf", null);
        assertThat(outcome(uploaded.jobId(), claim(uploaded.jobId()),
                "{\"outcome\":\"failed\",\"code\":\"ingestion.password_required\",\"retry\":false}").statusCode())
                .isEqualTo(204);

        // Matrix row "Retry impossible": nothing remains to start from.
        assertThat(actions(gm, uploaded)).containsExactly("discard");
        refused(act(gm, uploaded, "retry"), "material.action_unavailable");
        assertThat(state(gm, uploaded)).isEqualTo("failed");

        HttpResponse<String> discarded = act(gm, uploaded, "discard");
        assertThat(discarded.statusCode()).isEqualTo(200);
        assertThat(json(discarded).path("state").asString()).isEqualTo("discarded");
        assertThat(json(discarded).path("actions").size()).isZero();
    }

    @Test
    void discardRemovesEverythingTheVersionHeldButItsSteps() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = upload(gm, pdf(MIB), "Livro.pdf", null);
        cleanReport(uploaded.jobId(), claim(uploaded.jobId()), 3, "2", true);
        readUntilReview(gm, uploaded, List.of(3), List.of(1, 2, 3));
        List<VersionFileRow> stored = OwnerContext.callAs(gm.id(), () -> materials.versionFiles(uploaded.versionId()));
        assertThat(stored).extracting(VersionFileRow::role).contains("original", "batch", "text", "picture");
        UUID passageId = passages(uploaded.versionId()).getFirst().id();
        int steps = steps(uploaded.versionId()).size();

        // Matrix row "Discard": nothing of the version is left but its row and its steps.
        HttpResponse<String> discarded = act(gm, uploaded, "discard");

        assertThat(discarded.statusCode()).as(discarded.body()).isEqualTo(200);
        assertThat(json(discarded).path("state").asString()).isEqualTo("discarded");
        assertNothingLeft(gm, uploaded, stored);
        assertThat(steps(uploaded.versionId())).hasSize(steps);
        // Matrix row "Passage gate": empty after discard.
        assertThat(OwnerContext.callAs(gm.id(), () -> TestMaterials.passage(reads, passageId))).isEmpty();
        assertThat(get(gm, "/api/v1/materials/" + uploaded.materialId() + "/report").statusCode()).isEqualTo(404);
        assertThat(pageOf(gm, uploaded, 1, "review").statusCode()).isEqualTo(404);
        for (String action : List.of("accept", "reprocess", "retry", "discard")) {
            refused(act(gm, uploaded, action), "material.action_unavailable");
        }
        assertThat(logged.list).noneMatch(event -> event.getFormattedMessage().contains("Livro")
                || String.valueOf(event.getKeyValuePairs()).contains("Livro"));
    }

    @Test
    void discardingAFailedVersionRemovesItsRawUpload() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = upload(gm, pdf(MIB), "Livro.pdf", null);
        assertThat(outcome(uploaded.jobId(), claim(uploaded.jobId()),
                "{\"outcome\":\"failed\",\"code\":\"ingestion.step_failed\",\"retry\":false}").statusCode())
                .isEqualTo(204);
        assertThat(files.fileExists(gm.id(), uploaded.uploadId())).isTrue();

        assertThat(act(gm, uploaded, "discard").statusCode()).isEqualTo(200);

        assertThat(uploads.rows).doesNotContainKey(uploaded.uploadId());
        assertThat(files.fileExists(gm.id(), uploaded.uploadId())).isFalse();
        assertThat(materials.versions.get(uploaded.versionId()).removalPending()).isFalse();
    }

    @Test
    void aDiscardInterruptedBeforeItsRemovalIsFinishedByTheSweep() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = upload(gm, pdf(MIB), "Livro.pdf", null);
        cleanReport(uploaded.jobId(), claim(uploaded.jobId()), 2, "2", true);
        readUntilReview(gm, uploaded, List.of(), List.of(1, 2));
        List<VersionFileRow> stored = OwnerContext.callAs(gm.id(), () -> materials.versionFiles(uploaded.versionId()));
        // The discard's transaction committed, and the backend stopped before the removal ran.
        OwnerContext.runAs(gm.id(), () -> new TransactionTemplate(transactions).executeWithoutResult(status ->
                materials.discardVersion(uploaded.versionId(), Instant.now())));
        assertThat(materials.versions.get(uploaded.versionId()).removalPending()).isTrue();
        assertThat(pageViews(uploaded.versionId())).hasSize(2);
        assertThat(state(gm, uploaded)).isEqualTo("discarded");

        // Matrix row "Discard interrupted": the sweep finishes it, once.
        assertThat(removals.sweep()).isEqualTo(1);

        assertNothingLeft(gm, uploaded, stored);
        assertThat(removals.sweep()).isZero();
    }

    @Test
    void anotherOwnerCannotActOnAMaterialNorReadItsReport() throws Exception {
        Gm a = signUp();
        Gm b = signUp();
        Uploaded uploaded = upload(a, pdf(MIB), "Segredo.pdf", null);
        clean(uploaded, 2, "2");
        // Matrix row "Report state": a version still processing has no report.
        assertThat(get(a, "/api/v1/materials/" + uploaded.materialId() + "/report").statusCode()).isEqualTo(404);
        readUntilReview(a, uploaded, List.of(2), List.of());
        JsonNode expected = json(get(b, "/api/v1/materials/" + UUID.randomUUID() + "/report"));

        // Matrix row "Two owners": B posts each action on A's material, and reads A's report: not found, as an
        // unknown or a malformed id; nothing changes.
        for (String material : List.of(uploaded.materialId(), UUID.randomUUID().toString(), "not-a-uuid")) {
            for (String path : List.of("/report", "/accept", "/reprocess", "/retry", "/discard")) {
                HttpResponse<String> answer = send(path.equals("/report") ? "GET" : "POST",
                        "/api/v1/materials/" + material + path, null, session(b));
                assertThat(answer.statusCode()).as(material + path).isEqualTo(404);
                assertThat(json(answer).path("code").asString()).isEqualTo(expected.path("code").asString())
                        .isEqualTo("request.not_found");
                assertThat(answer.body()).doesNotContain(uploaded.materialId()).doesNotContain("Segredo")
                        .doesNotContain(uploaded.versionId().toString());
            }
        }
        assertThat(state(a, uploaded)).isEqualTo("needs_review");
        assertThat(actions(a, uploaded)).containsExactly("accept", "reprocess", "discard");
        assertThat(steps(uploaded.versionId())).allSatisfy(step -> assertThat(step.endedAt()).isNotNull());
        OwnerContext.runAs(b.id(), () -> assertThat(reads.report(UUID.fromString(uploaded.materialId()))).isEmpty());
    }

    @Test
    void aFailedVersionAtItsStepCapCanOnlyBeDiscardedAndARetryIsRefusedChangingNothing() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = upload(gm, pdf(MIB), "Livro.pdf", null);
        clean(uploaded, 1, "2");
        StepRow triage = offeredStep(uploaded.versionId());
        assertThat(outcome(triage.jobId(), claim(triage.jobId()),
                "{\"outcome\":\"failed\",\"code\":\"ingestion.step_failed\",\"retry\":false}").statusCode())
                .isEqualTo(204);
        assertThat(actions(gm, uploaded)).containsExactly("retry", "discard");
        // One page: at most 4 x 1 + 1 = 5 steps. Clean and triage are 2; three more ended steps reach the cap.
        endedSteps(gm, uploaded, 3, 1, 1, UUID.randomUUID(), Instant.now());
        assertThat(steps(uploaded.versionId())).hasSize(5);
        Map<UUID, JobRow> jobsBefore = Map.copyOf(jobs.rows);

        assertThat(actions(gm, uploaded)).containsExactly("discard");
        refused(act(gm, uploaded, "retry"), "ingestion.too_many_steps");

        assertThat(state(gm, uploaded)).isEqualTo("failed");
        assertThat(steps(uploaded.versionId())).hasSize(5);
        assertThat(jobs.rows).isEqualTo(jobsBefore);
    }

    @Test
    void reprocessCopiesTheNewerCoveringStepWhenANarrowerOnesInputIsGone() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = upload(gm, pdf(MIB), "Livro.pdf", null);
        Cleaned cleaned = clean(uploaded, 20, "2");
        readUntilReview(gm, uploaded, List.of(9), List.of());
        // A step of an earlier chain over page 9 alone, whose input batch a restart removed: never copied.
        endedSteps(gm, uploaded, 1, 9, 9, UUID.randomUUID(), Instant.parse("2026-01-01T00:00:00Z"));

        HttpResponse<String> reprocessed = act(gm, uploaded, "reprocess");

        assertThat(reprocessed.statusCode()).as(reprocessed.body()).isEqualTo(200);
        assertThat(steps(uploaded.versionId())).filteredOn(step -> step.endedAt() == null).singleElement()
                .satisfies(step -> {
                    assertThat(step.stage()).isEqualTo("layout");
                    assertThat(step.firstPage()).isEqualTo(9);
                    assertThat(step.lastPage()).isEqualTo(9);
                    assertThat(step.inputFileId()).isEqualTo(cleaned.batches().getFirst());
                });
    }

    @Test
    void aDiscardWhoseRemovalFailsStillAnswersDiscardedAndTheSweepFinishesIt() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = upload(gm, pdf(MIB), "Livro.pdf", null);
        cleanReport(uploaded.jobId(), claim(uploaded.jobId()), 3, "2", true);
        readUntilReview(gm, uploaded, List.of(), List.of(1, 2));
        List<VersionFileRow> stored = OwnerContext.callAs(gm.id(), () -> materials.versionFiles(uploaded.versionId()));
        Path blocker = block(gm, stored.getFirst());

        HttpResponse<String> discarded = act(gm, uploaded, "discard");

        assertThat(discarded.statusCode()).as(discarded.body()).isEqualTo(200);
        assertThat(json(discarded).path("state").asString()).isEqualTo("discarded");
        assertThat(materials.versions.get(uploaded.versionId()).removalPending()).isTrue();
        assertThat(materials.files.values()).anyMatch(file -> file.versionId().equals(uploaded.versionId()));
        assertThat(logged.list).anyMatch(event -> event.getFormattedMessage().contains("material.removal_deferred"));

        unblock(blocker);
        removals.sweep();

        assertNothingLeft(gm, uploaded, stored);
    }

    @Test
    void aSweepOverTwoPendingVersionsRemovesOneWhenTheOtherFails() throws Exception {
        Gm gm = signUp();
        Uploaded failing = upload(gm, pdf(MIB), "Um.pdf", null);
        cleanReport(failing.jobId(), claim(failing.jobId()), 3, "2", true);
        readUntilReview(gm, failing, List.of(), List.of(1));
        Uploaded removed = upload(gm, pdf(MIB), "Dois.pdf", null);
        cleanReport(removed.jobId(), claim(removed.jobId()), 3, "2", true);
        readUntilReview(gm, removed, List.of(), List.of(1));
        List<VersionFileRow> failingFiles = OwnerContext.callAs(gm.id(), () -> materials.versionFiles(failing.versionId()));
        List<VersionFileRow> removedFiles = OwnerContext.callAs(gm.id(), () -> materials.versionFiles(removed.versionId()));
        // Both discards committed, and the backend stopped before either removal.
        for (Uploaded uploaded : List.of(failing, removed)) {
            OwnerContext.runAs(gm.id(), () -> new TransactionTemplate(transactions).executeWithoutResult(status ->
                    materials.discardVersion(uploaded.versionId(), Instant.now())));
        }
        Path blocker = block(gm, failingFiles.getFirst());

        removals.sweep();

        assertNothingLeft(gm, removed, removedFiles);
        assertThat(materials.versions.get(failing.versionId()).removalPending()).isTrue();
        assertThat(materials.files.values()).anyMatch(file -> file.versionId().equals(failing.versionId()));
        assertThat(logged.list).anyMatch(event -> event.getFormattedMessage().contains("material.removal_failed"));

        unblock(blocker);
        removals.sweep();

        assertNothingLeft(gm, failing, failingFiles);
    }

    @Value("${gmshield.files.dir}")
    private Path filesDir;

    /** {@code count} ended steps of the version over pages {@code first} to {@code last} of {@code input}. */
    private void endedSteps(Gm gm, Uploaded uploaded, int count, int first, int last, UUID input, Instant at) {
        OwnerContext.runAs(gm.id(), () -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
            for (int i = 0; i < count; i++) {
                materials.insertStep(new StepRow(UUID.randomUUID(), gm.id(), uploaded.versionId(), UUID.randomUUID(),
                        "ocr", first, last, input, at, at));
            }
        }));
    }

    /** A folder with a file inside the stored file's folder: the file store cannot remove it until it is unblocked. */
    private Path block(Gm gm, VersionFileRow file) throws Exception {
        Path blocker = filesDir.resolve(gm.id().toString()).resolve(file.fileId().toString()).resolve("blocker");
        Files.createDirectories(blocker);
        Files.write(blocker.resolve("x"), new byte[] {1});
        return blocker;
    }

    private static void unblock(Path blocker) throws Exception {
        Files.delete(blocker.resolve("x"));
        Files.delete(blocker);
    }

    // --- Story 1.20 helpers

    @Autowired
    private io.github.gmshield.materials.service.VersionRemovalSweep removals;

    private HttpResponse<String> act(Gm gm, Uploaded uploaded, String action) throws Exception {
        return send("POST", "/api/v1/materials/" + uploaded.materialId() + "/" + action, null, session(gm));
    }

    private void accept(Gm gm, Uploaded uploaded) throws Exception {
        HttpResponse<String> accepted = act(gm, uploaded, "accept");
        assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(200);
    }

    private List<String> actions(Gm gm, Uploaded uploaded) throws Exception {
        List<String> found = new ArrayList<>();
        json(get(gm, "/api/v1/materials/" + uploaded.materialId())).path("actions")
                .forEach(action -> found.add(action.asString()));
        return found;
    }

    private static void refused(HttpResponse<String> answer, String code) {
        assertThat(answer.statusCode()).as(answer.body()).isEqualTo(409);
        assertThat(json(answer).path("code").asString()).isEqualTo(code);
    }

    /** No page view, passage, outline, range, version file (row or pieces) or raw upload of the version is left. */
    private void assertNothingLeft(Gm gm, Uploaded uploaded, List<VersionFileRow> stored) {
        UUID version = uploaded.versionId();
        assertThat(materials.versions.get(version).state()).isEqualTo("discarded");
        assertThat(materials.versions.get(version).removalPending()).isFalse();
        assertThat(pageViews(version)).isEmpty();
        assertThat(passages(version)).isEmpty();
        assertThat(materials.outlines.values()).noneMatch(row -> row.versionId().equals(version));
        assertThat(layers(version)).isEmpty();
        assertThat(outcomes(version)).isEmpty();
        assertThat(materials.files.values()).noneMatch(file -> file.versionId().equals(version));
        assertThat(stored).isNotEmpty().allSatisfy(file -> assertThat(files.fileExists(gm.id(), file.fileId()))
                .as(file.role()).isFalse());
        assertThat(uploads.rows.values()).noneMatch(row -> row.versionId().equals(version));
        assertThat(files.fileExists(gm.id(), uploaded.uploadId())).isFalse();
    }

    /** A clean report of {@code total} pages in batches ending at {@code lasts}, a triage step per batch: the batches. */
    private List<UUID> cleanIn(Uploaded uploaded, int total, boolean passages, int... lasts) throws Exception {
        JsonNode claim = claim(uploaded.jobId());
        UUID original = output(uploaded.jobId(), claim, pdf(4000));
        List<UUID> batches = new ArrayList<>();
        List<String> batchJson = new ArrayList<>();
        List<String> next = new ArrayList<>();
        int first = 1;
        for (int last : lasts) {
            UUID batch = output(uploaded.jobId(), claim, pdf(3000));
            batches.add(batch);
            batchJson.add("{\"fileId\":\"" + batch + "\",\"firstPage\":" + first + ",\"lastPage\":" + last + "}");
            next.add("{\"stage\":\"triage\",\"firstPage\":" + first + ",\"lastPage\":" + last + ",\"input\":\""
                    + batch + "\"}");
            first = last + 1;
        }
        if (passages) {
            next.add(passagesStep(total));
        }
        report(steps(uploaded.versionId()).getFirst(), claim, "{\"pipelineVersion\":\"2\",\"pageTotal\":" + total
                + ",\"original\":{\"fileId\":\"" + original + "\"},\"batches\":[" + String.join(",", batchJson)
                + "],\"next\":[" + String.join(",", next) + "]}");
        return batches;
    }

    /**
     * Runs the version's offered steps until it needs review: triage finds every page a text page, layout reads every
     * page but {@code unreadable}, with a picture view of each page of {@code views}, and passages reports one passage
     * on page 1 and one section.
     */
    private void readUntilReview(Gm gm, Uploaded uploaded, List<Integer> unreadable, List<Integer> views)
            throws Exception {
        for (int round = 0; round < 20 && !state(gm, uploaded).equals("needs_review"); round++) {
            StepRow step = offeredStep(uploaded.versionId());
            JsonNode claim = claim(step.jobId());
            String result;
            if (step.stage().equals("triage")) {
                result = triage(step, step.firstPage(), step.lastPage(), List.of());
            } else if (step.stage().equals("layout")) {
                List<String> pictures = new ArrayList<>();
                for (int page : views) {
                    if (page >= step.firstPage() && page <= step.lastPage()) {
                        pictures.add(pictureView(step, claim, page, webp(1000), "Linha " + page));
                    }
                }
                result = withViews(layout(step, claim, step.firstPage(), step.lastPage(), unreadable.stream()
                        .filter(page -> page >= step.firstPage() && page <= step.lastPage()).toList()), pictures);
            } else {
                assertThat(step.stage()).isEqualTo("passages");
                result = passagesReport(passage(1, "Um", "A")).replace("\"outline\":[]", "\"outline\":["
                        + section(1, "A", 1) + "]");
            }
            report(step, claim, result);
        }
        assertThat(state(gm, uploaded)).isEqualTo("needs_review");
    }

    // --- Story 4.2: records

    @Autowired
    private InMemoryRecordStore records;
    @Autowired
    private InMemoryUsageStore usage;
    @Autowired
    private ExtractedRecords extracted;

    @Test
    void aRecordsStepReadsOnlyItsPagesPassagesWithTheTypeNamesAndItsRecordsAreStoredEncryptedWithTheirUsage()
            throws Exception {
        Gm gm = signUp();
        UUID system = starterSystem(gm);
        Uploaded uploaded = upload(gm, pdf(MIB), "Livro.pdf", null, "filename "
                + Base64.getEncoder().encodeToString("Livro.pdf".getBytes(StandardCharsets.UTF_8)) + ",system "
                + Base64.getEncoder().encodeToString(system.toString().getBytes(StandardCharsets.UTF_8)));
        cleanReport(uploaded.jobId(), claim(uploaded.jobId()), 25, "2", true);
        for (int i = 0; i < 4; i++) {
            StepRow step = offeredStep(uploaded.versionId());
            JsonNode claim = claim(step.jobId());
            report(step, claim, step.stage().equals("triage") ? triage(step, step.firstPage(), step.lastPage(), List.of())
                    : layout(step, claim, step.firstPage(), step.lastPage(), List.of()));
        }
        StepRow passages = passagesStep(uploaded.versionId());
        // The passages report names one records step per ten pages, each over the passages of its pages.
        report(passages, claim(passages.jobId()), passagesReport(passage(3, "Intro", "Prefácio"),
                passage(12, "Fireball\nfake:record spell Fireball", "Magias", "Fireball"),
                passage(15, "Shield\nA ward.", "Magias", "Shield"), passage(21, "Grappling\nA rule.", "Regras"))
                .replace("\"next\":[]", "\"next\":[" + recordsStep(1, 10) + "," + recordsStep(11, 20) + ","
                        + recordsStep(21, 25) + "]"));
        List<PassageRow> stored = passages(uploaded.versionId());
        assertThat(state(gm, uploaded)).isEqualTo("processing");
        assertThat(steps(uploaded.versionId()).stream().filter(StepRow::inputPassages))
                .extracting(StepRow::stage, StepRow::firstPage, StepRow::lastPage, StepRow::inputFileId)
                .containsExactlyInAnyOrder(tuple("records", 1, 10, null), tuple("records", 11, 20, null),
                        tuple("records", 21, 25, null));

        UUID callId = UUID.randomUUID();
        for (int round = 0; round < 3; round++) {
            StepRow step = offeredStep(uploaded.versionId());
            assertThat(step.stage()).isEqualTo("records");
            // Only a records step calls a model: a claim that states no provider is refused, and the job ends failed.
            JsonNode claim = claimWithModel(step.jobId());
            JsonNode input = claim.path("input");
            assertThat(claim.path("model").path("provider").asString()).isEqualTo("azure-openai");
            assertThat(jobs.row(step.jobId()).modelProvider()).isEqualTo("azure-openai");
            assertThat(input.path("stage").asString()).isEqualTo("records");
            assertThat(input.path("input").asString()).isEqualTo("passages");
            assertThat(input.path("recordTypes").toString()).isEqualTo("[\"rule\",\"spell\",\"item\"]");
            assertThat(input.path("recordTypeNames").toString())
                    .isEqualTo("{\"rule\":\"rule\",\"spell\":\"spell\",\"item\":\"item\"}");
            assertThat(input.path("firstPage").asInt()).isEqualTo(step.firstPage());
            assertThat(input.path("lastPage").asInt()).isEqualTo(step.lastPage());
            assertThat(input.has("inputFileId")).isFalse();
            assertThat(input(step.jobId(), claim, "source").statusCode()).isEqualTo(404);
            assertThat(input(step.jobId(), claim, "texts").statusCode()).isEqualTo(404);
            HttpResponse<byte[]> opened = input(step.jobId(), claim, "passages");
            assertThat(opened.statusCode()).isEqualTo(200);
            List<JsonNode> lines = new String(opened.body(), StandardCharsets.UTF_8).lines().map(JSON::readTree).toList();
            // Matrix row "Spell pages": only the passages of the step's own pages, with their backend ids.
            assertThat(lines).allSatisfy(line -> assertThat(line.path("page").asInt())
                    .isBetween(step.firstPage(), step.lastPage()));
            if (step.firstPage() == 1) {
                assertThat(lines).extracting(line -> line.path("id").asString())
                        .containsExactly(stored.get(0).id().toString());
                // Matrix row "Prose only": no record, and the passages stay.
                report(step, claim, "{\"pipelineVersion\":\"2\",\"records\":[],\"next\":[]}");
            } else if (step.firstPage() == 11) {
                assertThat(lines).extracting(line -> line.path("id").asString(), line -> line.path("text").asString(),
                        line -> line.path("sectionPath").toString()).containsExactly(
                        tuple(stored.get(1).id().toString(), "Fireball\nfake:record spell Fireball",
                                "[\"Magias\",\"Fireball\"]"),
                        tuple(stored.get(2).id().toString(), "Shield\nA ward.", "[\"Magias\",\"Shield\"]"));
                // The usage comes with the outcome, counted once per worker-minted call id however often it is sent.
                HttpResponse<String> reported = outcome(step.jobId(), claim, "{\"outcome\":\"done\",\"result\":"
                        + recordsReport(record("spell", "Fireball", stored.get(1).id(), "Level", "3"),
                        record("spell", "Shield", stored.get(2).id(), "Level", "1", "Casting time", "1 reaction"))
                        + ",\"usage\":[" + callUsage(callId) + "," + callUsage(callId) + "]}");
                assertThat(reported.statusCode()).as(reported.body()).isEqualTo(204);
            } else {
                report(step, claim, recordsReport(record("rule", "Grappling", stored.get(3).id(), "Check",
                        "Athletics")));
            }
        }

        assertThat(state(gm, uploaded)).isEqualTo("needs_review");
        assertThat(usage.rows.get(callId)).satisfies(row -> {
            assertThat(row.ownerId()).isEqualTo(gm.id());
            assertThat(row.provider()).isEqualTo("azure-openai");
            assertThat(row.input()).isEqualTo(1200);
        });
        assertThat(usage.rows.values().stream().filter(row -> row.callId().equals(callId))).hasSize(1);
        List<RecordRow> rows = recordsOf(uploaded.versionId());
        assertThat(rows).extracting(RecordRow::type, RecordRow::firstPage, RecordRow::passageIds).containsExactly(
                tuple("spell", 12, List.of(stored.get(1).id())), tuple("spell", 15, List.of(stored.get(2).id())),
                tuple("rule", 21, List.of(stored.get(3).id())));
        assertThat(rows).allSatisfy(row -> assertThat(row.ownerId()).isEqualTo(gm.id()));
        RecordRow shield = rows.get(1);
        // Matrix row "Encrypted": the name and the fields are vault ciphertexts, bound to the record.
        assertThat(new String(shield.name(), StandardCharsets.ISO_8859_1)).doesNotContain("Shield");
        assertThat(new String(shield.fields(), StandardCharsets.ISO_8859_1)).doesNotContain("reaction");
        assertThat(vault.decryptText(new Binding("record", "name", shield.id(), gm.id()), shield.name()))
                .isEqualTo("Shield");
        assertThat(JSON.readTree(vault.decrypt(new Binding("record", "fields", shield.id(), gm.id()), shield.fields()))
                .toString()).isEqualTo("[{\"name\":\"Level\",\"value\":\"1\"},{\"name\":\"Casting time\","
                        + "\"value\":\"1 reaction\"}]");
        assertThat(passages(uploaded.versionId())).isEqualTo(stored);

        // The quality report lists the counts by type; the records tab counts nothing until the GM accepts.
        JsonNode reportView = json(get(gm, "/api/v1/materials/" + uploaded.materialId() + "/report"));
        assertThat(reportView.path("records").toString())
                .isEqualTo("[{\"type\":\"rule\",\"count\":1},{\"type\":\"spell\",\"count\":2}]");
        assertThat(reportView.path("warnings").toString()).doesNotContain("records_unread");
        assertThat(recordCounts(gm, system)).containsEntry("spell", 0L).containsEntry("rule", 0L);
        accept(gm, uploaded);
        assertThat(recordCounts(gm, system)).containsEntry("rule", 1L).containsEntry("spell", 2L)
                .containsEntry("item", 0L).containsEntry("creature", 0L);
        // Ids and counts only: never a name, a field or a passage's text in the log.
        assertThat(logged.list).noneMatch(event -> event.getFormattedMessage().contains("Shield")
                || String.valueOf(event.getKeyValuePairs()).contains("Shield")
                || String.valueOf(event.getKeyValuePairs()).contains("reaction"));
    }

    @Test
    void aCampaignMaterialsRecordsCountUnderItsSystemOnceAccepted() throws Exception {
        Gm gm = signUp();
        UUID system = starterSystem(gm);
        String campaign = json(get(gm, "/api/v1/campaigns")).path("items").get(0).path("id").asString();
        Uploaded uploaded = upload(gm, pdf(MIB), "Campanha.pdf", null, "filename "
                + Base64.getEncoder().encodeToString("Campanha.pdf".getBytes(StandardCharsets.UTF_8)) + ",campaign "
                + Base64.getEncoder().encodeToString(campaign.getBytes(StandardCharsets.UTF_8)));
        StepRow passages = passagesStepAfterReading(uploaded, 2);
        report(passages, claim(passages.jobId()), passagesReport(passage(1, "Bless", "Magias"))
                .replace("\"next\":[]", "\"next\":[" + recordsStep(1, 2) + "]"));
        StepRow step = offeredStep(uploaded.versionId());
        report(step, claimWithModel(step.jobId()), recordsReport(record("spell", "Bless",
                passages(uploaded.versionId()).getFirst().id())));
        assertThat(state(gm, uploaded)).isEqualTo("needs_review");
        assertThat(recordCounts(gm, system)).containsEntry("spell", 0L);

        accept(gm, uploaded);

        // The material belongs to the system's campaign, not to the system itself: its records count there too.
        assertThat(recordCounts(gm, system)).containsEntry("spell", 1L).containsEntry("rule", 0L);
    }

    @Autowired
    private io.github.gmshield.limits.data.InMemorySettingStore changedSettings;

    /** Story 9.10. */
    @Test
    void aRecordsStepOfAnAllowlistedAccountGetsTheLightweightModelWhileTheCeilingIsReached() throws Exception {
        Gm gm = allowlist(signUp());
        Uploaded uploaded = upload(gm, pdf(MIB), "Livro.pdf", null);
        StepRow passages = passagesStepAfterReading(uploaded, 2);
        report(passages, claim(passages.jobId()), passagesReport(passage(1, "Um", "A"))
                .replace("\"next\":[]", "\"next\":[" + recordsStep(1, 1) + "," + recordsStep(2, 2) + "]"));
        StepRow before = offeredStep(uploaded.versionId());
        JsonNode full = claimWithModel(before.jobId());
        assertThat(full.path("model").path("tier").asString()).isEqualTo("full");
        report(before, full, "{\"pipelineVersion\":\"2\",\"records\":[],\"next\":[]}");
        java.time.LocalDate month = java.time.LocalDate.now(java.time.ZoneOffset.UTC).withDayOfMonth(1);
        changedSettings.set("spending_ceiling", 1L);
        usage.installationCosts.put(month, 10_000_000L);
        try {
            StepRow after = offeredStep(uploaded.versionId());

            assertThat(claimWithModel(after.jobId()).path("model").path("tier").asString()).isEqualTo("lightweight");
            assertThat(jobs.row(after.jobId()).modelTier()).isEqualTo("lightweight");
        } finally {
            changedSettings.rows.clear();
            usage.installationCosts.clear();
        }
    }

    @Test
    void aRecordsStepClaimedWithoutTheProviderEndsAndOnlyItsPagesAreUnread() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = upload(gm, pdf(MIB), "Livro.pdf", null);
        StepRow passages = passagesStepAfterReading(uploaded, 2);
        report(passages, claim(passages.jobId()), passagesReport(passage(1, "Um", "A"))
                .replace("\"next\":[]", "\"next\":[" + recordsStep(1, 2) + "]"));
        StepRow step = offeredStep(uploaded.versionId());
        // No provider stated: the claim is refused, no attempt is used, and the step ends as a failed records step.
        HttpResponse<String> refused = worker("POST", "/internal/v1/jobs/" + step.jobId() + "/claims", null);
        assertThat(refused.statusCode()).as(refused.body()).isEqualTo(409);
        assertThat(jobs.row(step.jobId()).state()).isEqualTo("failed");
        assertThat(state(gm, uploaded)).isEqualTo("needs_review");
        assertThat(json(get(gm, "/api/v1/materials/" + uploaded.materialId() + "/report")).path("warnings").toString())
                .contains("{\"code\":\"report.records_unread\",\"count\":2}");
    }

    @Test
    void aRecordsReportThatBreaksARuleIsRefusedAndKeepsNothing() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = upload(gm, pdf(MIB), "Livro.pdf", null);
        StepRow passages = passagesStepAfterReading(uploaded, 12);
        // A records step over a file, or another stage over passages, is refused with the passages report.
        for (String next : List.of("{\"stage\":\"records\",\"firstPage\":1,\"lastPage\":10,\"input\":\""
                + UUID.randomUUID() + "\"}", "{\"stage\":\"layout\",\"firstPage\":1,\"lastPage\":10,\"input\":"
                + "\"passages\"}", "{\"stage\":\"records\",\"input\":\"passages\"}")) {
            HttpResponse<String> answer = outcome(passages.jobId(), claim(passages.jobId()), "{\"outcome\":\"done\","
                    + "\"result\":" + passagesReport(passage(1, "Um", "A")).replace("\"next\":[]", "\"next\":["
                    + next + "]") + "}");
            assertThat(answer.statusCode()).as(next).isEqualTo(400);
            assertThat(json(answer).path("code").asString()).isEqualTo("job.result_invalid");
            jobs.rows.computeIfPresent(passages.jobId(), (id, row) -> row.released("offered", null, row.updatedAt()));
        }
        // A step that is not a records step reports no records, not even none.
        HttpResponse<String> withRecords = outcome(passages.jobId(), claim(passages.jobId()), "{\"outcome\":\"done\","
                + "\"result\":" + passagesReport(passage(1, "Um", "A")).replace("\"next\":[]", "\"next\":[],"
                + "\"records\":[]") + "}");
        assertThat(withRecords.statusCode()).as(withRecords.body()).isEqualTo(400);
        assertThat(json(withRecords).path("code").asString()).isEqualTo("job.result_invalid");
        jobs.rows.computeIfPresent(passages.jobId(), (id, row) -> row.released("offered", null, row.updatedAt()));
        assertThat(passages(uploaded.versionId())).isEmpty();
        report(passages, claim(passages.jobId()), passagesReport(passage(2, "Um", "A"), passage(11, "Dois", "B"))
                .replace("\"next\":[]", "\"next\":[" + recordsStep(1, 10) + "," + recordsStep(11, 12) + "]"));
        List<PassageRow> stored = passages(uploaded.versionId());
        StepRow step = offeredStep(uploaded.versionId());
        JsonNode claim = claimWithModel(step.jobId());
        UUID own = step.firstPage() == 1 ? stored.get(0).id() : stored.get(1).id();
        UUID otherRun = step.firstPage() == 1 ? stored.get(1).id() : stored.get(0).id();
        // Matrix row "Bad output": a type that is no key's text (Story 4.4 part B: a key the step may not extract is
        // dropped, not refused), a blank name, a passage id that was not given, a bad field.
        for (String bad : List.of(record("Monster", "Goblin", own), record("3d6", "Goblin", own),
                record("spell", "  ", own), record("spell", "Fireball", otherRun),
                record("spell", "Fireball", UUID.randomUUID()), record("spell", "Fireball", own, "Level", " "),
                "{\"type\":\"spell\",\"name\":\"Fireball\",\"fields\":[],\"passageIds\":[]}",
                "{\"type\":\"spell\",\"name\":\"Fireball\",\"fields\":[],\"passageIds\":[\"" + own + "\",\"" + own
                        + "\"]}")) {
            HttpResponse<String> answer = outcome(step.jobId(), claim, "{\"outcome\":\"done\",\"result\":"
                    + recordsReport(record("spell", "Shield", own), bad) + "}");
            assertThat(answer.statusCode()).as(bad).isEqualTo(400);
            assertThat(json(answer).path("code").asString()).isEqualTo("job.result_invalid");
        }
        // A records step must report records; a step that is not one must not.
        assertThat(outcome(step.jobId(), claim, "{\"outcome\":\"done\",\"result\":{\"pipelineVersion\":\"2\","
                + "\"next\":[]}}").statusCode()).isEqualTo(400);
        // And it reports nothing but its records: passages would replace the version's, next steps start new ones.
        for (String extra : List.of("\"passages\":[" + passage(2, "Outro", "A") + "],\"outline\":[]",
                "\"next\":[" + recordsStep(1, 10) + "]", "\"pages\":[{\"firstPage\":1,\"lastPage\":1,"
                        + "\"outcome\":\"read_directly\"}]")) {
            HttpResponse<String> answer = outcome(step.jobId(), claim, "{\"outcome\":\"done\",\"result\":"
                    + recordsReport(record("spell", "Shield", own)).replace("\"next\":[]", extra.startsWith("\"next")
                    ? extra : "\"next\":[]," + extra) + "}");
            assertThat(answer.statusCode()).as(extra).isEqualTo(400);
            assertThat(json(answer).path("code").asString()).isEqualTo("job.result_invalid");
        }
        assertThat(passages(uploaded.versionId())).isEqualTo(stored);
        assertThat(steps(uploaded.versionId())).filteredOn(StepRow::inputPassages).hasSize(2);
        assertThat(recordsOf(uploaded.versionId())).isEmpty();
        report(step, claim, recordsReport(record("spell", "Shield", own)));
        assertThat(recordsOf(uploaded.versionId())).hasSize(1);
        StepRow second = offeredStep(uploaded.versionId());
        JsonNode secondClaim = claimWithModel(second.jobId());
        report(second, secondClaim, "{\"pipelineVersion\":\"2\",\"records\":[],\"next\":[]}");
        assertThat(state(gm, uploaded)).isEqualTo("needs_review");
        assertThat(logged.list).noneMatch(event -> String.valueOf(event.getKeyValuePairs()).contains("Goblin"));
    }

    @Test
    void aRecordsStepThatFailsForGoodLeavesTheVersionWithItsPassagesAndWarnsRecordsUnread() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = upload(gm, pdf(MIB), "Livro.pdf", null);
        StepRow passages = passagesStepAfterReading(uploaded, 14);
        report(passages, claim(passages.jobId()), passagesReport(passage(2, "Um", "A"), passage(12, "Dois", "B"))
                .replace("\"next\":[]", "\"next\":[" + recordsStep(1, 10) + "," + recordsStep(11, 14) + "]"));
        for (int round = 0; round < 2; round++) {
            StepRow step = offeredStep(uploaded.versionId());
            JsonNode claim = claimWithModel(step.jobId());
            if (step.firstPage() == 1) {
                // An outage is retried; a refusal (or a truncation) ends the step at once, with its usage.
                HttpResponse<String> outage = outcome(step.jobId(), claim, "{\"outcome\":\"failed\",\"code\":"
                        + "\"model.unavailable\"}");
                assertThat(outage.statusCode()).as(outage.body()).isEqualTo(204);
                assertThat(jobs.row(step.jobId()).state()).isIn("waiting", "offered");
                jobs.rows.computeIfPresent(step.jobId(), (id, row) -> row.released("offered", null, row.updatedAt()));
                JsonNode again = claimWithModel(step.jobId());
                UUID call = UUID.randomUUID();
                HttpResponse<String> refused = outcome(step.jobId(), again, "{\"outcome\":\"failed\",\"code\":"
                        + "\"model.refused\",\"retry\":false,\"usage\":[" + callUsage(call) + "]}");
                assertThat(refused.statusCode()).as(refused.body()).isEqualTo(204);
                assertThat(jobs.row(step.jobId()).state()).isEqualTo("failed");
                assertThat(usage.rows).containsKey(call);
            } else {
                report(step, claim, recordsReport(record("item", "Rope", passages(uploaded.versionId()).get(1).id())));
            }
        }
        // Matrix row "Step fails for good": the version completes with its passages, and the report warns.
        assertThat(state(gm, uploaded)).isEqualTo("needs_review");
        assertThat(passages(uploaded.versionId())).hasSize(2);
        JsonNode reportView = json(get(gm, "/api/v1/materials/" + uploaded.materialId() + "/report"));
        assertThat(reportView.path("warnings").toString()).contains("{\"code\":\"report.records_unread\",\"count\":10}");
        assertThat(reportView.path("records").toString()).isEqualTo("[{\"type\":\"item\",\"count\":1}]");
        assertThat(actions(gm, uploaded)).contains("accept");
        assertThat(logged.list).anyMatch(event -> event.getFormattedMessage().equals("ingestion.records_unread"));
    }

    @Test
    void reprocessAndARestartAndADiscardRemoveTheVersionsRecordsFirst() throws Exception {
        Gm gm = signUp();
        // Reprocess: page 2 unreadable; the records go, and so do the unread marks.
        Uploaded uploaded = upload(gm, pdf(MIB), "Livro.pdf", null);
        withRecords(gm, uploaded, List.of(2));
        assertThat(recordsOf(uploaded.versionId())).hasSize(1);
        assertThat(steps(uploaded.versionId())).anyMatch(StepRow::recordsUnread);
        HttpResponse<String> reprocessed = act(gm, uploaded, "reprocess");
        assertThat(reprocessed.statusCode()).as(reprocessed.body()).isEqualTo(200);
        assertThat(recordsOf(uploaded.versionId())).isEmpty();
        assertThat(passages(uploaded.versionId())).isEmpty();
        assertThat(steps(uploaded.versionId())).noneMatch(StepRow::recordsUnread);
        // The reprocess's steps would hold the ingestion lane.
        endEveryUnendedJob();

        // A restart (a report under another pipeline) removes them too.
        Uploaded restarted = upload(gm, pdf(MIB), "Outro.pdf", null);
        StepRow passages = passagesStepAfterReading(restarted, 3);
        report(passages, claim(passages.jobId()), passagesReport(passage(1, "Um", "A"), passage(3, "Tres", "B"))
                .replace("\"next\":[]", "\"next\":[" + recordsStep(1, 1) + "," + recordsStep(2, 3) + "]"));
        StepRow first = offeredStep(restarted.versionId());
        assertThat(first.firstPage()).isEqualTo(1);
        report(first, claimWithModel(first.jobId()), recordsReport(record("spell", "Bless",
                passages(restarted.versionId()).get(0).id())));
        assertThat(recordsOf(restarted.versionId())).hasSize(1);
        StepRow second = offeredStep(restarted.versionId());
        report(second, claimWithModel(second.jobId()), "{\"pipelineVersion\":\"3\",\"records\":[],\"next\":[]}");
        assertThat(steps(restarted.versionId())).filteredOn(step -> step.endedAt() == null)
                .extracting(StepRow::stage).containsExactly("clean");
        assertThat(recordsOf(restarted.versionId())).isEmpty();
        assertThat(passages(restarted.versionId())).isEmpty();
        endEveryUnendedJob();

        // A discard removes them with the rest of the version.
        Uploaded discarded = upload(gm, pdf(MIB), "Terceiro.pdf", null);
        withRecords(gm, discarded, List.of());
        assertThat(recordsOf(discarded.versionId())).hasSize(1);
        HttpResponse<String> gone = act(gm, discarded, "discard");
        assertThat(gone.statusCode()).as(gone.body()).isEqualTo(200);
        assertThat(recordsOf(discarded.versionId())).isEmpty();
        assertThat(passages(discarded.versionId())).isEmpty();
    }

    @Test
    void theSameRunReportedAgainReplacesItsRecordsAndAnotherOwnerSeesNone() throws Exception {
        Gm gm = signUp();
        Gm other = signUp();
        Uploaded uploaded = upload(gm, pdf(MIB), "Livro.pdf", null);
        withRecords(gm, uploaded, List.of());
        UUID passageId = passages(uploaded.versionId()).getFirst().id();
        List<ExtractedRecords.Extracted> two = List.of(
                new ExtractedRecords.Extracted("spell", "Bless", List.of(), List.of(passageId), 1),
                new ExtractedRecords.Extracted("item", "Rope", List.of(new ExtractedRecords.Field("Weight", "10 lb")),
                        List.of(passageId), 1));
        // Matrix row "Repeat": the same run's records are replaced, never added to.
        for (int round = 0; round < 2; round++) {
            OwnerContext.callAs(gm.id(), () -> new TransactionTemplate(transactions).execute(status ->
                    extracted.replaceRange(uploaded.versionId(), 1, 2, two)));
        }
        assertThat(recordsOf(uploaded.versionId())).extracting(RecordRow::type).containsExactly("spell", "item");
        // Another owner's call sees and removes nothing of it.
        assertThat(OwnerContext.callAs(other.id(), () -> extracted.countsByType(List.of(uploaded.versionId()))))
                .isEmpty();
        Integer removed = OwnerContext.callAs(other.id(), () -> new TransactionTemplate(transactions).execute(status ->
                extracted.removeVersion(uploaded.versionId())));
        assertThat(removed).isZero();
        assertThat(OwnerContext.callAs(gm.id(), () -> extracted.countsByType(List.of(uploaded.versionId()))))
                .containsEntry("spell", 1L).containsEntry("item", 1L);
    }

    /**
     * A PDF of two pages read to review, {@code unreadable} pages unreadable, with one passage on page 1 and one records
     * step over both pages that reports one spell from it; with an unreadable page, a second records step (pages 2 to
     * 2) fails for good first.
     */
    private void withRecords(Gm gm, Uploaded uploaded, List<Integer> unreadable) throws Exception {
        JsonNode cleanClaim = claim(uploaded.jobId());
        UUID original = output(uploaded.jobId(), cleanClaim, pdf(4000));
        UUID batch = output(uploaded.jobId(), cleanClaim, pdf(3000));
        report(steps(uploaded.versionId()).getFirst(), cleanClaim, "{\"pipelineVersion\":\"2\",\"pageTotal\":2,"
                + "\"original\":{\"fileId\":\"" + original + "\"},\"batches\":[{\"fileId\":\"" + batch
                + "\",\"firstPage\":1,\"lastPage\":2}],\"next\":[{\"stage\":\"triage\",\"firstPage\":1,\"lastPage\":2,"
                + "\"input\":\"" + batch + "\"}," + passagesStep(2) + "]}");
        StepRow triage = offeredStep(uploaded.versionId());
        report(triage, claim(triage.jobId()), triage(triage, 1, 2, List.of()));
        StepRow layout = offeredStep(uploaded.versionId());
        JsonNode layoutClaim = claim(layout.jobId());
        report(layout, layoutClaim, layout(layout, layoutClaim, 1, 2, unreadable));
        StepRow passages = offeredStep(uploaded.versionId());
        String next = unreadable.isEmpty() ? recordsStep(1, 2) : recordsStep(1, 1) + "," + recordsStep(2, 2);
        report(passages, claim(passages.jobId()), passagesReport(passage(1, "Um", "A"))
                .replace("\"outline\":[]", "\"outline\":[" + section(1, "A", 1) + "]")
                .replace("\"next\":[]", "\"next\":[" + next + "]"));
        for (int round = 0; round < (unreadable.isEmpty() ? 1 : 2); round++) {
            StepRow step = offeredStep(uploaded.versionId());
            JsonNode claim = claimWithModel(step.jobId());
            if (step.firstPage() == 2) {
                assertThat(outcome(step.jobId(), claim, "{\"outcome\":\"failed\",\"code\":\"model.truncated\","
                        + "\"retry\":false}").statusCode()).isEqualTo(204);
            } else {
                report(step, claim, recordsReport(record("spell", "Bless", passages(uploaded.versionId()).getFirst()
                        .id(), "Level", "1")));
            }
        }
        assertThat(state(gm, uploaded)).isEqualTo("needs_review");
    }

    private static String recordsStep(int first, int last) {
        return "{\"stage\":\"records\",\"firstPage\":" + first + ",\"lastPage\":" + last + ",\"input\":\"passages\"}";
    }

    private static String recordsReport(String... found) {
        return "{\"pipelineVersion\":\"2\",\"records\":[" + String.join(",", found) + "],\"next\":[]}";
    }

    /** A record of {@code type} named {@code name} from one passage, with fields as name, value, name, value... */
    private static String record(String type, String name, UUID passageId, String... fields) {
        StringBuilder pairs = new StringBuilder();
        for (int i = 0; i + 1 < fields.length; i += 2) {
            pairs.append(pairs.isEmpty() ? "" : ",").append("{\"name\":\"").append(fields[i])
                    .append("\",\"value\":\"").append(fields[i + 1]).append("\"}");
        }
        return "{\"type\":\"" + type + "\",\"name\":\"" + name + "\",\"fields\":[" + pairs + "],\"passageIds\":[\""
                + passageId + "\"]}";
    }

    private static String callUsage(UUID callId) {
        return "{\"callId\":\"" + callId + "\",\"responseId\":\"chatcmpl-1\",\"input\":1200,\"cacheRead\":0,"
                + "\"cacheWrite\":0,\"output\":300,\"reasoning\":0}";
    }

    /** A claim that states the provider the test mode resolves: a records step calls a model. */
    private JsonNode claimWithModel(UUID jobId) throws Exception {
        HttpResponse<String> claimed = worker("POST", "/internal/v1/jobs/" + jobId + "/claims",
                "{\"providers\":[\"azure-openai\"]}".getBytes(StandardCharsets.UTF_8), "Content-Type",
                "application/json");
        assertThat(claimed.statusCode()).as(claimed.body()).isEqualTo(201);
        return json(claimed);
    }

    private List<RecordRow> recordsOf(UUID versionId) {
        return records.records.values().stream().filter(row -> row.versionId().equals(versionId))
                .sorted(Comparator.comparingInt(RecordRow::firstPage).thenComparingInt(RecordRow::ordinal)).toList();
    }

    private UUID starterSystem(Gm gm) throws Exception {
        return UUID.fromString(json(get(gm, "/api/v1/systems")).path("items").get(0).path("id").asString());
    }

    /** The record count of each core type of the system's records tab. */
    private Map<String, Long> recordCounts(Gm gm, UUID system) throws Exception {
        Map<String, Long> counts = new LinkedHashMap<>();
        json(get(gm, "/api/v1/systems/" + system + "/record-types")).path("items")
                .forEach(item -> counts.put(item.path("core").asString(), item.path("records").asLong()));
        return counts;
    }

    // --- Story 4.4 (part A): ontology proposals

    @Autowired
    private InMemoryOntologyStore ontology;
    @Autowired
    private InMemoryKnowledgeStore knowledge;
    @Autowired
    private io.github.gmshield.library.service.SystemDeletion systemDeletion;
    @Autowired
    private io.github.gmshield.library.data.InMemoryDeletionStore deletionRows;

    private static final String TALENTS = "Talentos são habilidades especiais que um personagem aprende.\n"
            + "Pontos de Vida (PV): medem a saúde do personagem.\n"
            + "Truque, Magia, Spell, Feitiço, Perícia e Ofício são palavras deste livro.";

    @Test
    void aRecordsStepProposesATypeAndATermQuotedFromItsPassagesStoredEncryptedOnTheTabAndTheMaterialPage()
            throws Exception {
        Gm gm = signUp();
        Gm other = signUp();
        UUID system = starterSystem(gm);
        Uploaded uploaded = uploadTo(gm, "Livro.pdf", system);
        // Matrix rows "Type found" and "Term found": the quotes are found across the passage's line break.
        withProposals(gm, uploaded, TALENTS, passage -> proposal("record_type", "Talento", "",
                example(passage, "Talentos são habilidades"), example(passage, "um   personagem aprende. Pontos")) + ","
                + proposal("term", "Pontos de Vida", "Pontos de Vida (PV): medem a saúde do personagem.",
                example(passage, "Pontos de Vida (PV)")));

        JsonNode tab = json(get(gm, "/api/v1/systems/" + system + "/proposals"));
        assertThat(tab.path("total").asLong()).isEqualTo(2);
        // Both were stored in one millisecond, and ids of one millisecond sort randomly (Ids): pick each by its kind.
        boolean typeFirst = tab.path("items").get(0).path("kind").asString().equals("record_type");
        JsonNode type = tab.path("items").get(typeFirst ? 0 : 1);
        assertThat(type.path("kind").asString()).isEqualTo("record_type");
        assertThat(type.path("name").asString()).isEqualTo("Talento");
        assertThat(type.path("definition").isNull()).isTrue();
        assertThat(type.path("state").asString()).isEqualTo("pending");
        assertThat(type.path("systemId").asString()).isEqualTo(system.toString());
        assertThat(type.path("materialId").asString()).isEqualTo(uploaded.materialId());
        assertThat(type.path("materialName").asString()).isEqualTo("Livro.pdf");
        assertThat(type.path("examples").toString()).isEqualTo("[{\"page\":1,\"quote\":\"Talentos são habilidades\"},"
                + "{\"page\":1,\"quote\":\"um   personagem aprende. Pontos\"}]");
        JsonNode term = tab.path("items").get(typeFirst ? 1 : 0);
        assertThat(term.path("kind").asString()).isEqualTo("term");
        assertThat(term.path("definition").asString()).isEqualTo("Pontos de Vida (PV): medem a saúde do personagem.");
        assertThat(json(get(gm, "/api/v1/materials/" + uploaded.materialId() + "/proposals"))).isEqualTo(tab);
        // A proposal joins nothing by itself: no type and no term yet.
        assertThat(json(get(gm, "/api/v1/systems/" + system + "/record-types")).path("total").asLong()).isEqualTo(8);
        assertThat(json(get(gm, "/api/v1/systems/" + system + "/terms")).path("total").asLong()).isZero();

        // Stored encrypted: no name, definition or example in plaintext.
        for (ProposalRow row : proposalsOf(uploaded.materialId())) {
            String stored = new String(row.name(), StandardCharsets.ISO_8859_1) + new String(row.examples(),
                    StandardCharsets.ISO_8859_1) + (row.definition() == null ? ""
                    : new String(row.definition(), StandardCharsets.ISO_8859_1));
            assertThat(stored).doesNotContain("Talento").doesNotContain("Pontos").doesNotContain("habilidades");
        }
        // Another owner: not found, as an unknown id.
        assertThat(get(other, "/api/v1/systems/" + system + "/proposals").statusCode()).isEqualTo(404);
        assertThat(get(other, "/api/v1/materials/" + uploaded.materialId() + "/proposals").statusCode()).isEqualTo(404);
        assertThat(get(other, "/api/v1/systems/" + system + "/terms").statusCode()).isEqualTo(404);
        assertThat(decide(other, "approval", type.path("id").asString(), "{\"version\":0}").statusCode())
                .isEqualTo(404);
        assertThat(logged.list).anyMatch(event -> event.getFormattedMessage().equals("ingestion.proposals_recorded"));
        assertThat(logged.list).noneMatch(event -> event.getFormattedMessage().contains("Talento")
                || String.valueOf(event.getKeyValuePairs()).contains("Talento"));
    }

    @Autowired
    private io.github.gmshield.library.data.InMemoryLibraryStore libraryRows;

    /**
     * Story 10.4: a version of a file the sample library's setup took in is accepted on reaching review, its pending
     * proposal approved as proposed; another material's version stays in review with its proposal pending.
     */
    @Test
    void aSampleLibraryFileReachingReviewIsAcceptedWithItsProposalApprovedAndAnotherStaysInReview() throws Exception {
        // Another material, not marked, first: it ends in review, so no job of it is in the marked one's way.
        Gm gm = signUp();
        UUID system = starterSystem(gm);
        Uploaded unmarked = uploadTo(gm, "Livro.pdf", system);
        withProposals(gm, unmarked, TALENTS, passage -> proposal("record_type", "Talento", "",
                example(passage, "Talentos")));
        Uploaded marked = uploadTo(gm, "Exemplo.pdf", system);
        libraryRows.sampleFiles.put(marked.materialId(), UUID.fromString(marked.materialId()));
        StepRow step = recordsStepOf(gm, marked, TALENTS, List.of());
        report(step, claimWithModel(step.jobId()), proposalsReport(proposal("term", "Pontos de Vida",
                "medem a saúde", example(passages(marked.versionId()).getFirst().id(), "Pontos de Vida"))));

        assertThat(state(gm, marked)).isEqualTo("ready");
        assertThat(proposalsOf(marked.materialId())).singleElement().extracting(ProposalRow::state)
                .isEqualTo("approved");
        assertThat(state(gm, unmarked)).isEqualTo("needs_review");
        assertThat(proposalsOf(unmarked.materialId())).singleElement().extracting(ProposalRow::state)
                .isEqualTo("pending");
    }

    @Test
    void aKnownARepeatedOrAnUnverifiedProposalIsDroppedAndARepeatWithinTheVersionAddsExamples() throws Exception {
        Gm gm = signUp();
        UUID system = starterSystem(gm);
        Uploaded first = uploadTo(gm, "Livro.pdf", system);
        withProposals(gm, first, TALENTS, passage -> proposal("term", "Pontos de Vida", "medem a saúde",
                example(passage, "Pontos de Vida")) + "," + proposal("record_type", "Truque", "",
                example(passage, "Truque")));
        approve(gm, pending(gm, system, "Pontos de Vida"), "{\"version\":0}");

        Uploaded second = uploadTo(gm, "Bestiario.pdf", system);
        withProposals(gm, second, TALENTS, passage -> String.join(",",
                // Matrix row "Known": a core name in pt-BR and in en, and the approved term (case and space aside).
                proposal("record_type", "Magia", "", example(passage, "Magia")),
                proposal("record_type", " SPELL ", "", example(passage, "Spell")),
                proposal("term", "pontos de vida", "medem a saúde", example(passage, "Pontos de Vida")),
                // A name the passage never writes, beside a real quote, is dropped too.
                proposal("record_type", "Admin", "", example(passage, "Talentos são")),
                // Matrix row "Unverified quote": a quote not in the passage, a passage of no page of the step, and a
                // term whose definition is not in the passage are dropped; a proposal left with one example stays.
                proposal("record_type", "Perícia", "", example(passage, "Perícias são testes")),
                proposal("record_type", "Ofício", "", example(UUID.randomUUID(), "Talentos")),
                proposal("term", "Mana", "Mana é a energia mágica", example(passage, "personagem")),
                proposal("record_type", "Talento", "", example(passage, "Talentos são"),
                        example(passage, "nunca escrito")),
                // A repeat within the report adds its examples to the first, up to three.
                proposal("record_type", "talento", "", example(passage, "Talentos são habilidades especiais"),
                        example(passage, "aprende"), example(passage, "personagem"))));
        JsonNode listed = json(get(gm, "/api/v1/materials/" + second.materialId() + "/proposals"));
        assertThat(listed.path("items")).extracting(item -> item.path("name").asString()).containsExactly("Talento");
        assertThat(listed.path("items").get(0).path("examples")).extracting(item -> item.path("quote").asString())
                .containsExactly("Talentos são", "Talentos são habilidades especiais", "aprende");
        // The first material's type proposal is its own: the same name from another material is another proposal.
        assertThat(json(get(gm, "/api/v1/systems/" + system + "/proposals")).path("total").asLong()).isEqualTo(2);

        // Matrix row "Repeated": the same material proposes it again in the same version (another records step): its
        // new example joins the pending proposal's.
        UUID passage = passages(first.versionId()).getFirst().id();
        StepRow again = repeatRecordsStep(first);
        report(again, claimWithModel(again.jobId()), proposalsReport(proposal("record_type", "Truque", "",
                example(passage, "Truque, Magia"))));
        assertThat(pendingNamed(gm, system, "Truque").path("examples")).extracting(item -> item.path("quote")
                .asString()).containsExactly("Truque", "Truque, Magia");
        assertThat(logged.list).anyMatch(event -> event.getFormattedMessage().equals("ingestion.proposals_recorded")
                && hasPair(event, "dropped", 8) && hasPair(event, "examplesDropped", 3));
    }

    @Test
    void approvingMakesATypeWithAStableKeyOrATermWithItsOriginAndRefusesATakenOrInvalidName() throws Exception {
        Gm gm = signUp();
        UUID system = starterSystem(gm);
        Uploaded uploaded = uploadTo(gm, "Livro.pdf", system);
        withProposals(gm, uploaded, TALENTS, passage -> String.join(",",
                proposal("record_type", "Talento", "", example(passage, "Talentos")),
                proposal("record_type", "Habilidade", "", example(passage, "habilidades")),
                proposal("term", "Pontos de Vida", "Pontos de Vida (PV): medem a saúde", example(passage, "PV")),
                proposal("term", "Saúde", "medem a saúde", example(passage, "saúde"))));

        // Matrix row "Approve": renamed to "Feat", the key is its slug.
        String talent = pending(gm, system, "Talento");
        assertThat(decide(gm, "approval", talent, "{\"version\":0,\"name\":\"  \"}").statusCode()).isEqualTo(400);
        assertThat(code(decide(gm, "approval", talent, "{\"version\":0,\"name\":\"Magia\"}")))
                .isEqualTo("ontology.name_taken");
        assertThat(code(decide(gm, "approval", talent, "{\"version\":0,\"name\":\"" + "x".repeat(121) + "\"}")))
                .isEqualTo("ontology.name_invalid");
        JsonNode approved = approve(gm, talent, "{\"version\":0,\"name\":\"Feat\"}");
        assertThat(approved.path("proposal").path("state").asString()).isEqualTo("approved");
        assertThat(approved.path("proposal").path("version").asLong()).isEqualTo(1);
        JsonNode type = json(get(gm, "/api/v1/record-types/" + approved.path("resultId").asString()));
        assertThat(type.path("name").asString()).isEqualTo("Feat");
        assertThat(type.path("key").asString()).isEqualTo("feat");
        assertThat(type.path("core").isNull()).isTrue();
        assertThat(type.path("origin").toString()).isEqualTo("{\"kind\":\"proposal\",\"proposalId\":\"" + talent
                + "\",\"materialId\":\"" + uploaded.materialId() + "\",\"materialName\":\"Livro.pdf\"}");
        // A rename keeps the key; the core types' origin is core.
        HttpResponse<String> renamed = send("PATCH", "/api/v1/record-types/" + type.path("id").asString(),
                "{\"version\":0,\"name\":\"Façanha\"}".getBytes(StandardCharsets.UTF_8), session(gm), "Content-Type",
                "application/json");
        assertThat(renamed.statusCode()).as(renamed.body()).isEqualTo(200);
        assertThat(json(renamed).path("key").asString()).isEqualTo("feat");
        JsonNode types = json(get(gm, "/api/v1/systems/" + system + "/record-types"));
        assertThat(types.path("total").asLong()).isEqualTo(9);
        assertThat(types.path("items").get(0).path("origin").toString()).isEqualTo("{\"kind\":\"core\","
                + "\"proposalId\":null,\"materialId\":null,\"materialName\":null}");
        assertThat(types.path("items").get(0).path("key").asString()).isEqualTo("rule");
        // The approved type's name is taken for another proposal now, and a type's name refuses a term.
        assertThat(code(decide(gm, "approval", pending(gm, system, "Habilidade"), "{\"version\":0,\"name\":\"FAÇANHA \"}")))
                .isEqualTo("ontology.name_taken");
        String hp = pending(gm, system, "Pontos de Vida");
        assertThat(code(decide(gm, "approval", hp, "{\"version\":0,\"name\":\"Façanha\"}")))
                .isEqualTo("ontology.name_taken");

        // A term, as proposed, with its quoted definition and origin.
        JsonNode term = approve(gm, hp, "{\"version\":0}");
        JsonNode terms = json(get(gm, "/api/v1/systems/" + system + "/terms"));
        assertThat(terms.path("total").asLong()).isEqualTo(1);
        assertThat(terms.path("items").get(0).path("id").asString()).isEqualTo(term.path("resultId").asString());
        assertThat(terms.path("items").get(0).path("name").asString()).isEqualTo("Pontos de Vida");
        assertThat(terms.path("items").get(0).path("definition").asString())
                .isEqualTo("Pontos de Vida (PV): medem a saúde");
        assertThat(terms.path("items").get(0).path("aliases").toString()).isEqualTo("[]");
        assertThat(terms.path("items").get(0).path("origin").path("proposalId").asString()).isEqualTo(hp);
        // A type's name cannot become a term, nor a term's a type's.
        assertThat(code(decide(gm, "approval", pending(gm, system, "Saúde"), "{\"version\":0,\"name\":\"Façanha\"}")))
                .isEqualTo("ontology.name_taken");
        assertThat(code(decide(gm, "approval", pending(gm, system, "Habilidade"),
                "{\"version\":0,\"name\":\"pontos de vida\"}"))).isEqualTo("ontology.name_taken");
        // Stored encrypted: a term's name and definition.
        TermRow row = ontology.terms.values().stream().filter(found -> found.proposalId().equals(UUID.fromString(hp)))
                .findFirst().orElseThrow();
        assertThat(new String(row.name(), StandardCharsets.ISO_8859_1) + new String(row.definition(),
                StandardCharsets.ISO_8859_1)).doesNotContain("Pontos").doesNotContain("saúde");
        assertThat(logged.list).anyMatch(event -> event.getFormattedMessage().equals("knowledge.proposal_approved"));

        // A rename of a type that is not core checks the whole name space: a term, an alias, a core name in pt-BR.
        approve(gm, "merge", pending(gm, system, "Saúde"), "{\"version\":0,\"targetId\":\"" + term.path("resultId")
                .asString() + "\"}");
        for (String taken : List.of("Pontos de Vida", " saúde ", "Magia")) {
            HttpResponse<String> refused = send("PATCH", "/api/v1/record-types/" + type.path("id").asString(),
                    ("{\"version\":1,\"name\":\"" + taken + "\"}").getBytes(StandardCharsets.UTF_8), session(gm),
                    "Content-Type", "application/json");
            assertThat(refused.statusCode()).as(taken).isEqualTo(409);
            assertThat(code(refused)).as(taken).isEqualTo("ontology.record_type_name_taken");
        }
        // A name whose slug is a core key gets a suffix: a core key is never an approved type's.
        JsonNode spellLike = approve(gm, pending(gm, system, "Habilidade"), "{\"version\":0,\"name\":\"Spell!\"}");
        assertThat(json(get(gm, "/api/v1/record-types/" + spellLike.path("resultId").asString())).path("key")
                .asString()).isEqualTo("spell_2");
    }

    @Test
    void mergingATermProposalAddsAnAliasAndATypeProposalOnlyClosesWhileAWrongTargetIsRefused() throws Exception {
        Gm gm = signUp();
        UUID system = starterSystem(gm);
        UUID otherSystem = UUID.fromString(json(send("POST", "/api/v1/systems", "{\"name\":\"Outro\"}"
                .getBytes(StandardCharsets.UTF_8), session(gm), "Content-Type", "application/json")).path("id")
                .asString());
        Uploaded uploaded = uploadTo(gm, "Livro.pdf", system);
        withProposals(gm, uploaded, TALENTS, passage -> String.join(",",
                proposal("term", "Pontos de Vida", "Pontos de Vida (PV): medem a saúde", example(passage, "PV")),
                proposal("term", "PV", "Pontos de Vida (PV)", example(passage, "(PV)")),
                proposal("record_type", "Feitiço", "", example(passage, "Feitiço"))));
        String term = approve(gm, pending(gm, system, "Pontos de Vida"), "{\"version\":0}").path("resultId").asString();
        String spell = json(get(gm, "/api/v1/systems/" + system + "/record-types")).path("items").get(1).path("id")
                .asString();
        String otherSpell = json(get(gm, "/api/v1/systems/" + otherSystem + "/record-types")).path("items").get(1)
                .path("id").asString();
        String pv = pending(gm, system, "PV");
        String feitico = pending(gm, system, "Feitiço");

        // Matrix row "Merge", refused: a target of the other kind, of another system, unknown or malformed.
        for (String target : List.of(spell, UUID.randomUUID().toString(), "nada")) {
            assertThat(code(decide(gm, "merge", pv, "{\"version\":0,\"targetId\":\"" + target + "\"}")))
                    .isEqualTo("ontology.merge_target_invalid");
        }
        for (String target : List.of(term, otherSpell)) {
            assertThat(code(decide(gm, "merge", feitico, "{\"version\":0,\"targetId\":\"" + target + "\"}")))
                    .isEqualTo("ontology.merge_target_invalid");
        }
        assertThat(decide(gm, "merge", pv, "{\"version\":0}").statusCode()).isEqualTo(400);

        JsonNode merged = approve(gm, "merge", pv, "{\"version\":0,\"targetId\":\"" + term + "\"}");
        assertThat(merged.path("proposal").path("state").asString()).isEqualTo("merged");
        assertThat(merged.path("resultId").asString()).isEqualTo(term);
        JsonNode terms = json(get(gm, "/api/v1/systems/" + system + "/terms"));
        assertThat(terms.path("total").asLong()).isEqualTo(1);
        assertThat(terms.path("items").get(0).path("aliases").toString()).isEqualTo("[\"PV\"]");
        TermAliasRow alias = ontology.aliases.values().stream().findFirst().orElseThrow();
        assertThat(new String(alias.name(), StandardCharsets.ISO_8859_1)).doesNotContain("PV");
        // A type proposal merged into a type (a core one here) only closes: no type is added.
        approve(gm, "merge", feitico, "{\"version\":0,\"targetId\":\"" + spell + "\"}");
        assertThat(json(get(gm, "/api/v1/systems/" + system + "/record-types")).path("total").asLong()).isEqualTo(8);
        assertThat(json(get(gm, "/api/v1/systems/" + system + "/proposals")).path("total").asLong()).isZero();
    }

    @Test
    void aRejectedProposalIsNotRaisedAgainOnReprocessAndAStaleDecisionIsRefused() throws Exception {
        Gm gm = signUp();
        UUID system = starterSystem(gm);
        Uploaded uploaded = uploadTo(gm, "Livro.pdf", system);
        withProposals(gm, uploaded, TALENTS, List.of(2), passage -> String.join(",",
                proposal("record_type", "Talento", "", example(passage, "Talentos")),
                proposal("record_type", "Perícia", "", example(passage, "Perícia"))));
        String talent = pending(gm, system, "Talento");
        String skill = pending(gm, system, "Perícia");

        // Matrix row "Stale": a decision on an older version, or a second decision, is refused and changes nothing.
        assertThat(code(decide(gm, "rejection", talent, "{\"version\":3}"))).isEqualTo("request.stale_version");
        JsonNode rejected = approve(gm, "rejection", talent, "{\"version\":0}");
        assertThat(rejected.path("proposal").path("state").asString()).isEqualTo("rejected");
        assertThat(rejected.path("resultId").isNull()).isTrue();
        assertThat(code(decide(gm, "approval", talent, "{\"version\":0}"))).isEqualTo("request.stale_version");
        assertThat(code(decide(gm, "approval", talent, "{\"version\":1}"))).isEqualTo("request.stale_version");
        assertThat(json(get(gm, "/api/v1/systems/" + system + "/record-types")).path("total").asLong()).isEqualTo(8);

        // Matrix rows "Reject, then reprocess" and "Version cleared": the pending one goes, the rejected one stays
        // and is not raised again when the reprocessed version proposes both again.
        HttpResponse<String> reprocessed = act(gm, uploaded, "reprocess");
        assertThat(reprocessed.statusCode()).as(reprocessed.body()).isEqualTo(200);
        assertThat(ontology.proposals).doesNotContainKey(UUID.fromString(skill));
        assertThat(ontology.proposals.get(UUID.fromString(talent)).state()).isEqualTo("rejected");
        assertThat(ontology.proposals.get(UUID.fromString(talent)).versionId()).isNull();
        StepRow layout = offeredStep(uploaded.versionId());
        JsonNode layoutClaim = claim(layout.jobId());
        report(layout, layoutClaim, layout(layout, layoutClaim, 2, 2, List.of()));
        StepRow passages = offeredStep(uploaded.versionId());
        report(passages, claim(passages.jobId()), passagesReport(passage(1, TALENTS, "A"))
                .replace("\"next\":[]", "\"next\":[" + recordsStep(1, 2) + "]"));
        UUID passage = passages(uploaded.versionId()).getFirst().id();
        StepRow records = offeredStep(uploaded.versionId());
        report(records, claimWithModel(records.jobId()), proposalsReport(String.join(",",
                proposal("record_type", "Talento", "", example(passage, "Talentos")),
                proposal("record_type", "Perícia", "", example(passage, "Perícia")))));
        assertThat(json(get(gm, "/api/v1/systems/" + system + "/proposals")).path("items"))
                .extracting(item -> item.path("name").asString()).containsExactly("Perícia");
    }

    @Test
    void aRestartOrADiscardClearsPendingProposalsAndADeletedMaterialKeepsOnlyApprovedOnesWithoutIt()
            throws Exception {
        Gm gm = signUp();
        UUID system = UUID.fromString(json(send("POST", "/api/v1/systems", "{\"name\":\"Passageiro\"}"
                .getBytes(StandardCharsets.UTF_8), session(gm), "Content-Type", "application/json")).path("id")
                .asString());
        Uploaded uploaded = uploadTo(gm, "Livro.pdf", system);
        withProposals(gm, uploaded, TALENTS, passage -> String.join(",",
                proposal("record_type", "Talento", "", example(passage, "Talentos")),
                proposal("term", "Pontos de Vida", "Pontos de Vida (PV): medem a saúde", example(passage, "PV")),
                proposal("term", "PV", "Pontos de Vida (PV)", example(passage, "(PV)")),
                proposal("record_type", "Perícia", "", example(passage, "Perícia"))));
        String type = approve(gm, pending(gm, system, "Talento"), "{\"version\":0}").path("resultId").asString();
        String term = approve(gm, pending(gm, system, "Pontos de Vida"), "{\"version\":0}").path("resultId").asString();
        approve(gm, "merge", pending(gm, system, "PV"), "{\"version\":0,\"targetId\":\"" + term + "\"}");

        // A discard clears the version's pending proposal; the decided ones stay.
        HttpResponse<String> discarded = act(gm, uploaded, "discard");
        assertThat(discarded.statusCode()).as(discarded.body()).isEqualTo(200);
        assertThat(proposalsOf(uploaded.materialId())).extracting(ProposalRow::state)
                .containsExactlyInAnyOrder("approved", "approved", "merged");
        assertThat(proposalsOf(uploaded.materialId())).allMatch(row -> row.versionId() == null);

        // Matrix row "Material deleted": only the approved ones stay, without their material; the alias stays too.
        HttpResponse<String> deleted = send("DELETE", "/api/v1/materials/" + uploaded.materialId(), null, session(gm));
        assertThat(deleted.statusCode()).as(deleted.body()).isEqualTo(202);
        UUID deletion = deletionRows.rows.values().stream()
                .filter(row -> row.targetId().equals(UUID.fromString(uploaded.materialId()))).findFirst().orElseThrow()
                .id();
        assertThat(systemDeletion.run(gm.id(), deletion)).isTrue();
        assertThat(ontology.proposals.values()).filteredOn(row -> row.systemId().equals(system))
                .extracting(ProposalRow::state).containsExactlyInAnyOrder("approved", "approved");
        assertThat(ontology.proposals.values()).filteredOn(row -> row.systemId().equals(system))
                .allMatch(row -> row.materialId() == null);
        assertThat(json(get(gm, "/api/v1/record-types/" + type)).path("origin").toString()).isEqualTo("{\"kind\":"
                + "\"proposal\",\"proposalId\":\"" + knowledge.recordTypes.get(UUID.fromString(type)).proposalId()
                + "\",\"materialId\":null,\"materialName\":null}");
        JsonNode terms = json(get(gm, "/api/v1/systems/" + system + "/terms"));
        assertThat(terms.path("items").get(0).path("aliases").toString()).isEqualTo("[\"PV\"]");
        assertThat(terms.path("items").get(0).path("origin").path("materialId").isNull()).isTrue();

        // A system's deletion takes its aliases, terms, approved types and proposals.
        assertThat(OwnerContext.callAs(gm.id(), () -> systemDeletion.delete(system))).isTrue();
        UUID ofSystem = deletionRows.rows.values().stream().filter(row -> row.targetId().equals(system)).findFirst()
                .orElseThrow().id();
        assertThat(systemDeletion.run(gm.id(), ofSystem)).isTrue();
        assertThat(ontology.proposals.values()).noneMatch(row -> row.systemId().equals(system));
        assertThat(ontology.terms.values()).noneMatch(row -> row.systemId().equals(system));
        assertThat(ontology.aliases.values()).noneMatch(row -> row.systemId().equals(system));
        assertThat(knowledge.recordTypes.values()).noneMatch(row -> row.systemId().equals(system));

        // A restart (a report under another pipeline) clears the pending ones of the restarted version. The deletions'
        // index removals would hold the ingestion lane.
        endEveryUnendedJob();
        Uploaded restarted = uploadTo(gm, "Outro.pdf", starterSystem(gm));
        withProposals(gm, restarted, TALENTS, passage -> proposal("record_type", "Ofício", "",
                example(passage, "Ofício")));
        assertThat(proposalsOf(restarted.materialId())).hasSize(1);
        StepRow again = repeatRecordsStep(restarted);
        report(again, claimWithModel(again.jobId()), "{\"pipelineVersion\":\"3\",\"records\":[],\"next\":[]}");
        assertThat(proposalsOf(restarted.materialId())).isEmpty();
    }

    @Test
    void proposalsComeFromARecordsStepOnlyAndAReportWithMalformedProposalsIsRefusedAndKeepsNothing()
            throws Exception {
        Gm gm = signUp();
        UUID system = starterSystem(gm);
        Uploaded uploaded = uploadTo(gm, "Livro.pdf", system);
        StepRow passages = passagesStepAfterReading(uploaded, 2);
        // A passages report carrying proposals is refused.
        HttpResponse<String> refused = outcome(passages.jobId(), claim(passages.jobId()), "{\"outcome\":\"done\","
                + "\"result\":" + passagesReport(passage(1, TALENTS, "A")).replace("\"next\":[]",
                "\"proposals\":[],\"next\":[" + recordsStep(1, 2) + "]") + "}");
        assertThat(refused.statusCode()).as(refused.body()).isEqualTo(400);
        assertThat(refused.body()).contains("job.result_invalid");
        endEveryUnendedJob();

        Uploaded other = uploadTo(gm, "Outro.pdf", system);
        StepRow step = recordsStepOf(gm, other);
        UUID passage = passages(other.versionId()).getFirst().id();
        String fine = proposal("record_type", "Talento", "", example(passage, "Talentos"));
        JsonNode claim = claimWithModel(step.jobId());
        for (String bad : List.of(
                String.join(",", java.util.Collections.nCopies(21, fine)),
                proposal("verb", "Talento", "", example(passage, "Talentos")),
                proposal("record_type", " ", "", example(passage, "Talentos")),
                proposal("record_type", "x".repeat(121), "", example(passage, "Talentos")),
                proposal("term", "Talento", "x".repeat(501), example(passage, "Talentos")),
                proposal("record_type", "Talento", "", example(passage, "a"), example(passage, "b"),
                        example(passage, "c"), example(passage, "d")),
                proposal("record_type", "Talento", "", example(passage, "x".repeat(201))),
                "{\"kind\":\"record_type\",\"name\":\"Talento\",\"examples\":[{\"passageId\":\"nada\",\"quote\":\"T\"}]}",
                "{\"kind\":\"record_type\",\"name\":\"Talento\"}")) {
            HttpResponse<String> answered = outcome(step.jobId(), claim, "{\"outcome\":\"done\",\"result\":"
                    + proposalsReport(bad) + "}");
            assertThat(answered.statusCode()).as(bad + ": " + answered.body()).isEqualTo(400);
        }
        assertThat(proposalsOf(other.materialId())).isEmpty();
        // A well-formed report is then taken.
        report(step, claim, proposalsReport(fine));
        assertThat(proposalsOf(other.materialId())).hasSize(1);
    }

    @Autowired
    private io.github.gmshield.materials.service.OntologyProposals proposalPort;

    @Test
    void aMaterialInTwoSystemsProposesToEachAndEachSystemDecidesOnItsOwn() throws Exception {
        Gm gm = signUp();
        UUID first = starterSystem(gm);
        UUID second = UUID.fromString(json(send("POST", "/api/v1/systems", "{\"name\":\"Pathfinder\"}"
                .getBytes(StandardCharsets.UTF_8), session(gm), "Content-Type", "application/json")).path("id")
                .asString());
        Uploaded uploaded = upload(gm, pdf(MIB), "Livro.pdf", null, "filename " + Base64.getEncoder().encodeToString(
                "Livro.pdf".getBytes(StandardCharsets.UTF_8)) + ",systems " + Base64.getEncoder().encodeToString(
                (first + "," + second).getBytes(StandardCharsets.UTF_8)));
        withProposals(gm, uploaded, TALENTS, passage -> proposal("record_type", "Talento", "",
                example(passage, "Talentos são")));

        for (UUID system : List.of(first, second)) {
            JsonNode listed = json(get(gm, "/api/v1/systems/" + system + "/proposals"));
            assertThat(listed.path("items")).extracting(item -> item.path("name").asString()).containsExactly("Talento");
            assertThat(listed.path("items").get(0).path("systemId").asString()).isEqualTo(system.toString());
        }
        assertThat(json(get(gm, "/api/v1/materials/" + uploaded.materialId() + "/proposals")).path("total").asLong())
                .isEqualTo(2);
        // Deciding in one system leaves the other's pending.
        approve(gm, pending(gm, first, "Talento"), "{\"version\":0}");
        assertThat(json(get(gm, "/api/v1/systems/" + first + "/proposals")).path("total").asLong()).isZero();
        assertThat(json(get(gm, "/api/v1/systems/" + second + "/proposals")).path("total").asLong()).isEqualTo(1);
        assertThat(json(get(gm, "/api/v1/systems/" + second + "/record-types")).path("total").asLong()).isEqualTo(8);
    }

    @Test
    void aPendingProposalOfASupersededVersionMovesToTheNewVersionThatProposesItAgain() throws Exception {
        Gm gm = signUp();
        UUID system = starterSystem(gm);
        Uploaded old = uploadTo(gm, "Livro.pdf", system);
        withProposals(gm, old, TALENTS, passage -> proposal("record_type", "Talento", "", example(passage, "Talentos")));
        accept(gm, old);
        // The accept's index changes would hold the ingestion lane.
        endEveryUnendedJob();
        Uploaded replacement = replace(gm, old.materialId(), pdf(MIB), "Livro 2a impressao.pdf");
        withProposals(gm, replacement, TALENTS, passage -> proposal("record_type", "Talento", "",
                example(passage, "Talentos são")));
        ProposalRow moved = proposalsOf(old.materialId()).getFirst();
        assertThat(proposalsOf(old.materialId())).hasSize(1);
        assertThat(moved.versionId()).isEqualTo(replacement.versionId());

        // The old version's removal no longer takes it.
        OwnerContext.runAs(gm.id(), () -> new TransactionTemplate(transactions).executeWithoutResult(status ->
                proposalPort.clearPending(old.versionId())));
        assertThat(pendingNamed(gm, system, "Talento").path("examples")).extracting(item -> item.path("quote")
                .asString()).containsExactly("Talentos são");
        assertThat(ontology.proposals.get(moved.id()).versionId()).isEqualTo(replacement.versionId());
    }

    // --- Story 4.4 (part B): approved record types are extracted

    @Test
    void anApprovedTypeIsOfferedByNameAtTheNextIngestionAndItsRecordsAreStoredReportedAndCounted() throws Exception {
        Gm gm = signUp();
        UUID system = starterSystem(gm);
        Uploaded first = uploadTo(gm, "Livro.pdf", system);
        withProposals(gm, first, TALENTS, passage -> proposal("record_type", "Talento", "",
                example(passage, "Talentos são")) + "," + proposal("record_type", "Perícia", "",
                example(passage, "Perícia")));
        String talent = approve(gm, pending(gm, system, "Talento"), "{\"version\":0}").path("resultId").asString();
        assertThat(json(get(gm, "/api/v1/record-types/" + talent)).path("key").asString()).isEqualTo("talento");
        approve(gm, pending(gm, system, "Perícia"), "{\"version\":0,\"name\":\"Vantagem\"}");
        endEveryUnendedJob();

        // Matrix row "Approved, then ingested": the next material's records step offers the key with its name.
        Uploaded second = uploadTo(gm, "Bestiario.pdf", system);
        StepRow step = recordsStepOf(gm, second);
        JsonNode claim = claimWithModel(step.jobId());
        assertThat(claim.path("input").path("recordTypes").toString())
                .isEqualTo("[\"rule\",\"spell\",\"item\",\"talento\",\"vantagem\"]");
        assertThat(claim.path("input").path("recordTypeNames").toString()).isEqualTo("{\"rule\":\"rule\","
                + "\"spell\":\"spell\",\"item\":\"item\",\"talento\":\"Talento\",\"vantagem\":\"Vantagem\"}");
        UUID passage = passages(second.versionId()).getFirst().id();
        report(step, claim, recordsReport(record("vantagem", "Sortudo de Verdade", passage),
                record("talento", "Ataque Poderoso", passage, "Custo", "1 PM"), record("spell", "Luz", passage),
                record("talento", "Sortudo", passage)));
        assertThat(recordsOf(second.versionId())).extracting(RecordRow::type)
                .containsExactly("vantagem", "talento", "spell", "talento");
        // Matrix row "Report names": the core types first, then the other keys alphabetically, whatever their order.
        assertThat(json(get(gm, "/api/v1/materials/" + second.materialId() + "/report")).path("records").toString())
                .isEqualTo("[{\"type\":\"spell\",\"count\":1},{\"type\":\"talento\",\"count\":2},"
                        + "{\"type\":\"vantagem\",\"count\":1}]");
        accept(gm, second);
        assertThat(json(get(gm, "/api/v1/record-types/" + talent)).path("records").asLong()).isEqualTo(2);
        assertThat(json(get(gm, "/api/v1/record-types/" + talent + "/records")).path("items"))
                .extracting(item -> item.path("name").asString()).containsExactly("Ataque Poderoso", "Sortudo");
        assertThat(logged.list).anyMatch(event -> event.getFormattedMessage().equals("ingestion.records_recorded")
                && hasPair(event, "approved", 3) && hasPair(event, "spell", 1) && hasPair(event, "dropped", 0));
        // A log line names a core key, never an approved one.
        assertThat(logged.list).noneMatch(event -> event.getFormattedMessage().contains("talento")
                || String.valueOf(event.getKeyValuePairs()).contains("talento")
                || String.valueOf(event.getKeyValuePairs()).contains("Ataque"));
        // Matrix row "Delete in use".
        HttpResponse<String> inUse = send("DELETE", "/api/v1/record-types/" + talent, null, session(gm));
        assertThat(inUse.statusCode()).as(inUse.body()).isEqualTo(409);
        assertThat(code(inUse)).isEqualTo("ontology.record_type_in_use");
    }

    @Test
    void aKeyGoneBeforeTheReportOrNeverExtractedIsDroppedAndCountedNeverRefused() throws Exception {
        Gm gm = signUp();
        UUID system = starterSystem(gm);
        Uploaded first = uploadTo(gm, "Livro.pdf", system);
        withProposals(gm, first, TALENTS, passage -> proposal("record_type", "Talento", "",
                example(passage, "Talentos são")));
        String talent = approve(gm, pending(gm, system, "Talento"), "{\"version\":0}").path("resultId").asString();
        endEveryUnendedJob();
        Uploaded second = uploadTo(gm, "Bestiario.pdf", system);
        StepRow step = recordsStepOf(gm, second);
        JsonNode claim = claimWithModel(step.jobId());
        assertThat(claim.path("input").path("recordTypes").toString()).contains("talento");

        // Matrix row "Key gone at report": the type is deleted between the claim and the report.
        HttpResponse<String> deleted = send("DELETE", "/api/v1/record-types/" + talent, null, session(gm));
        assertThat(deleted.statusCode()).as(deleted.body()).isEqualTo(204);
        UUID passage = passages(second.versionId()).getFirst().id();
        // A core type a step never extracts (creature) and an unknown key are dropped the same way.
        report(step, claim, recordsReport(record("talento", "Ataque Poderoso", passage), record("spell", "Luz",
                passage), record("creature", "Goblin", passage), record("monster", "Goblin", passage)));
        assertThat(recordsOf(second.versionId())).extracting(RecordRow::type).containsExactly("spell");
        assertThat(state(gm, second)).isEqualTo("needs_review");
        assertThat(logged.list).anyMatch(event -> event.getFormattedMessage().equals("ingestion.records_recorded")
                && hasPair(event, "records", 1) && hasPair(event, "dropped", 3) && hasPair(event, "approved", 0));
    }

    @Test
    void aMaterialMovedToAnotherSystemBeforeTheReportDropsTheRecordsOfKeysItLeftBehind() throws Exception {
        Gm gm = signUp();
        UUID system = starterSystem(gm);
        UUID other = UUID.fromString(json(send("POST", "/api/v1/systems", "{\"name\":\"Pathfinder\"}"
                .getBytes(StandardCharsets.UTF_8), session(gm), "Content-Type", "application/json")).path("id")
                .asString());
        Uploaded first = uploadTo(gm, "Livro.pdf", system);
        withProposals(gm, first, TALENTS, passage -> proposal("record_type", "Talento", "",
                example(passage, "Talentos são")));
        approve(gm, pending(gm, system, "Talento"), "{\"version\":0}");
        endEveryUnendedJob();
        Uploaded second = uploadTo(gm, "Bestiario.pdf", system);
        StepRow step = recordsStepOf(gm, second);
        JsonNode claim = claimWithModel(step.jobId());
        assertThat(claim.path("input").path("recordTypes").toString()).contains("talento");

        // The material leaves the system that approved `talento` between the claim and the report.
        HttpResponse<String> moved = send("PATCH", "/api/v1/materials/" + second.materialId(), ("{\"version\":0,"
                + "\"belonging\":{\"systems\":[\"" + other + "\"]}}").getBytes(StandardCharsets.UTF_8), session(gm),
                "Content-Type", "application/json");
        assertThat(moved.statusCode()).as(moved.body()).isEqualTo(200);
        UUID passage = passages(second.versionId()).getFirst().id();
        report(step, claim, recordsReport(record("talento", "Ataque Poderoso", passage), record("spell", "Luz",
                passage)));
        assertThat(recordsOf(second.versionId())).extracting(RecordRow::type).containsExactly("spell");
        assertThat(logged.list).anyMatch(event -> event.getFormattedMessage().equals("ingestion.records_recorded")
                && hasPair(event, "records", 1) && hasPair(event, "dropped", 1) && hasPair(event, "approved", 0));
    }

    @Test
    void aMaterialInTwoSystemsExtractsTheKeysOfBothNamedByTheFirstThatHasEach() throws Exception {
        Gm gm = signUp();
        UUID first = starterSystem(gm);
        UUID second = UUID.fromString(json(send("POST", "/api/v1/systems", "{\"name\":\"Pathfinder\"}"
                .getBytes(StandardCharsets.UTF_8), session(gm), "Content-Type", "application/json")).path("id")
                .asString());
        Uploaded both = upload(gm, pdf(MIB), "Livro.pdf", null, "filename " + Base64.getEncoder().encodeToString(
                "Livro.pdf".getBytes(StandardCharsets.UTF_8)) + ",systems " + Base64.getEncoder().encodeToString(
                (first + "," + second).getBytes(StandardCharsets.UTF_8)));
        withProposals(gm, both, TALENTS, passage -> proposal("record_type", "Talento", "",
                example(passage, "Talentos são")) + "," + proposal("record_type", "Perícia", "",
                example(passage, "Perícia")));
        // Only the second system approves "Talento"; both approve "Perícia", under two names with one key.
        approve(gm, pending(gm, second, "Talento"), "{\"version\":0}");
        approve(gm, pending(gm, first, "Perícia"), "{\"version\":0}");
        approve(gm, pending(gm, second, "Perícia"), "{\"version\":0,\"name\":\"Pericia\"}");
        endEveryUnendedJob();

        Uploaded next = upload(gm, pdf(MIB), "Outro.pdf", null, "filename " + Base64.getEncoder().encodeToString(
                "Outro.pdf".getBytes(StandardCharsets.UTF_8)) + ",systems " + Base64.getEncoder().encodeToString(
                (first + "," + second).getBytes(StandardCharsets.UTF_8)));
        StepRow step = recordsStepOf(gm, next);
        JsonNode input = claimWithModel(step.jobId()).path("input");
        List<String> keys = new ArrayList<>();
        input.path("recordTypes").forEach(key -> keys.add(key.asString()));
        assertThat(keys).containsExactlyInAnyOrder("rule", "spell", "item", "pericia", "talento");
        assertThat(keys.subList(0, 3)).containsExactly("rule", "spell", "item");
        assertThat(input.path("recordTypeNames").path("talento").asString()).isEqualTo("Talento");
        // One key approved in both systems is offered once, named by the first system that has it.
        assertThat(input.path("recordTypeNames").path("pericia").asString()).isIn("Perícia", "Pericia");
        assertThat(input.path("recordTypeNames").size()).isEqualTo(5);
    }

    @Test
    void anApprovedNameWhoseSlugStartsWithADigitGetsAKeyThatStartsWithALetter() throws Exception {
        Gm gm = signUp();
        UUID system = starterSystem(gm);
        Uploaded uploaded = uploadTo(gm, "Livro.pdf", system);
        withProposals(gm, uploaded, TALENTS, passage -> proposal("record_type", "Talento", "",
                example(passage, "Talentos são")));
        // Matrix row "Digit slug".
        String type = approve(gm, pending(gm, system, "Talento"), "{\"version\":0,\"name\":\"3d6 Tabela\"}")
                .path("resultId").asString();
        assertThat(json(get(gm, "/api/v1/record-types/" + type)).path("key").asString()).isEqualTo("t_3d6_tabela");
    }

    // --- approve all, with a model's advice for each conflict (public contract 1.96.0, internal contract 1.35.0)

    private static final String MERGE_REASON = "O sistema já tem o tipo Talento, com o mesmo sentido.";

    /** The system's pending proposals raised by one material: three record types and two terms. */
    private void fiveProposals(Gm gm, Uploaded uploaded) throws Exception {
        withProposals(gm, uploaded, TALENTS, passage -> String.join(",",
                proposal("record_type", "Talento", "", example(passage, "Talentos")),
                proposal("record_type", "Habilidade", "", example(passage, "habilidades")),
                proposal("record_type", "Perícia", "", example(passage, "Perícia")),
                proposal("term", "Pontos de Vida", "Pontos de Vida (PV): medem a saúde", example(passage, "PV")),
                proposal("term", "Saúde", "medem a saúde", example(passage, "saúde"))));
    }

    private JsonNode approveAll(Gm gm, String path) throws Exception {
        HttpResponse<String> done = send("POST", path + "/proposals/approvals", null, session(gm));
        assertThat(done.statusCode()).as(done.body()).isEqualTo(200);
        assertThat(done.headers().firstValue("Cache-Control")).hasValue("no-store");
        List<String> fields = new ArrayList<>();
        json(done).propertyNames().forEach(fields::add);
        assertThat(fields).containsExactly("approved", "conflicts", "remaining");
        return json(done);
    }

    /** The account's advices: the context's stores are shared with the other tests. */
    private List<ProposalAdviceRow> advicesOf(Gm gm) {
        return ontology.advices.values().stream().filter(row -> row.ownerId().equals(gm.id())).toList();
    }

    private ProposalAdviceRow adviceOf(String proposalId) {
        return ontology.advices.values().stream().filter(row -> row.proposalId().equals(UUID.fromString(proposalId)))
                .findFirst().orElseThrow(() -> new AssertionError("no advice of " + proposalId));
    }

    /** The claim of the proposal's advice job, as the worker gets it. */
    private JsonNode adviceClaim(String proposalId) throws Exception {
        JsonNode claim = claimWithModel(adviceOf(proposalId).jobId());
        assertThat(claim.path("kind").asString()).isEqualTo("proposal.advice");
        assertThat(claim.path("model").path("provider").asString()).isEqualTo("azure-openai");
        return claim;
    }

    private HttpResponse<String> advise(String proposalId, JsonNode claim, String result) throws Exception {
        return outcome(adviceOf(proposalId).jobId(), claim, "{\"outcome\":\"done\",\"result\":" + result + "}");
    }

    private static List<String> names(JsonNode items) {
        List<String> names = new ArrayList<>();
        items.forEach(item -> names.add(item.path("name").asString()));
        return names;
    }

    @Test
    void approvingAllApprovesWhatItCanAndAsksTheModelForAnAdviceOnEachTakenName() throws Exception {
        Gm gm = signUp();
        UUID system = starterSystem(gm);
        Uploaded uploaded = uploadTo(gm, "Livro.pdf", system);
        fiveProposals(gm, uploaded);
        // Two names get taken before the others are decided: a record type's and a term's.
        String type = approve(gm, pending(gm, system, "Habilidade"), "{\"version\":0,\"name\":\"Talento\"}")
                .path("resultId").asString();
        String term = approve(gm, pending(gm, system, "Pontos de Vida"), "{\"version\":0,\"name\":\"Saúde\"}")
                .path("resultId").asString();
        String talent = pending(gm, system, "Talento");
        String health = pending(gm, system, "Saúde");
        assertThat(pendingNamed(gm, system, "Talento").path("advice").isNull()).isTrue();
        assertThat(pendingNamed(gm, system, "Talento").has("advice")).isTrue();

        JsonNode done = approveAll(gm, "/api/v1/systems/" + system);

        assertThat(done.toString()).isEqualTo("{\"approved\":1,\"conflicts\":2,\"remaining\":0}");
        assertThat(json(get(gm, "/api/v1/systems/" + system + "/record-types")).path("total").asLong()).isEqualTo(10);
        JsonNode listed = json(get(gm, "/api/v1/systems/" + system + "/proposals"));
        assertThat(names(listed.path("items"))).containsExactlyInAnyOrder("Talento", "Saúde");
        for (JsonNode item : listed.path("items")) {
            assertThat(item.path("state").asString()).isEqualTo("pending");
            assertThat(item.path("version").asLong()).isZero();
            assertThat(item.path("advice").toString()).isEqualTo("{\"state\":\"pending\",\"action\":null,\"name\":null,"
                    + "\"targetId\":null,\"targetName\":null,\"reason\":null}");
        }
        assertThat(json(get(gm, "/api/v1/materials/" + uploaded.materialId() + "/proposals"))).isEqualTo(listed);
        assertThat(advicesOf(gm)).hasSize(2);
        UUID firstAdvice = adviceOf(talent).id();
        assertThat(jobs.row(adviceOf(talent).jobId()).kind()).isEqualTo("proposal.advice");
        assertThat(jobs.row(adviceOf(talent).jobId()).state()).isEqualTo("offered");
        // Again: nothing to approve, the same two conflicts, and no second advice while one is pending.
        assertThat(approveAll(gm, "/api/v1/systems/" + system).toString())
                .isEqualTo("{\"approved\":0,\"conflicts\":2,\"remaining\":0}");
        assertThat(advicesOf(gm)).hasSize(2);
        assertThat(adviceOf(talent).id()).isEqualTo(firstAdvice);

        // The claim: the proposal, what holds its name and what it may be merged into, in the account's language.
        JsonNode claim = adviceClaim(talent);
        JsonNode input = claim.path("input");
        List<String> keys = new ArrayList<>();
        input.propertyNames().forEach(keys::add);
        assertThat(keys).containsExactly("language", "proposal", "taken", "candidates");
        assertThat(input.path("language").asString()).isEqualTo("pt-BR");
        assertThat(input.path("proposal").toString()).isEqualTo("{\"kind\":\"record_type\",\"name\":\"Talento\","
                + "\"definition\":null,\"examples\":[\"Talentos\"]}");
        assertThat(input.path("taken").toString()).isEqualTo("{\"kind\":\"record_type\",\"name\":\"Talento\","
                + "\"definition\":null}");
        assertThat(names(input.path("candidates"))).containsExactly("Regra", "Magia", "Item", "Criatura",
                "Ficha de personagem", "Encontro", "Masmorra", "Nota", "Talento", "Perícia");
        assertThat(input.path("candidates").get(8).toString()).isEqualTo("{\"id\":\"" + type + "\",\"name\":\"Talento\","
                + "\"definition\":null}");

        // Anything but a suggestion is refused, and the advice stays pending.
        for (String refused : List.of("{}", "{\"action\":\"keep\",\"reason\":\"Fica.\"}",
                "{\"action\":\"reject\"}", "{\"action\":\"reject\",\"reason\":\"  \"}",
                "{\"action\":\"reject\",\"reason\":\"" + "é".repeat(301) + "\"}",
                "{\"action\":\"reject\",\"reason\":\"Uma linha.\\nOutra.\"}",
                "{\"action\":\"rename\",\"reason\":\"Sem nome.\"}",
                "{\"action\":\"rename\",\"name\":\"" + "x".repeat(121) + "\",\"reason\":\"Longo.\"}",
                "{\"action\":\"merge\",\"reason\":\"Sem alvo.\"}",
                "{\"action\":\"merge\",\"targetId\":\"nada\",\"reason\":\"Alvo malformado.\"}")) {
            HttpResponse<String> answer = advise(talent, claim, refused);
            assertThat(answer.statusCode()).as(refused).isEqualTo(400);
            assertThat(code(answer)).as(refused).isEqualTo("job.result_invalid");
        }
        assertThat(adviceOf(talent).state()).isEqualTo("pending");

        // A merge into the type that holds the name: ready, shown with the target's name, stored encrypted.
        assertThat(advise(talent, claim, "{\"action\":\"merge\",\"targetId\":\"" + type + "\",\"name\":null,"
                + "\"reason\":\" " + MERGE_REASON + " \"}").statusCode()).isEqualTo(204);
        JsonNode ready = pendingNamed(gm, system, "Talento").path("advice");
        assertThat(ready.toString()).isEqualTo("{\"state\":\"ready\",\"action\":\"merge\",\"name\":null,\"targetId\":\""
                + type + "\",\"targetName\":\"Talento\",\"reason\":\"" + MERGE_REASON + "\"}");
        ProposalAdviceRow stored = adviceOf(talent);
        assertThat(stored.name()).isNull();
        assertThat(new String(stored.reason(), StandardCharsets.ISO_8859_1)).doesNotContain("sistema")
                .doesNotContain("Talento");
        assertThat(vault.decryptText(new Binding("proposal_advice", "reason", stored.id(), gm.id()), stored.reason()))
                .isEqualTo(MERGE_REASON);
        assertThat(jobs.row(stored.jobId()).state()).isEqualTo("done");
        // A ready advice is kept by the next approve-all, and applying it is the existing merge.
        assertThat(approveAll(gm, "/api/v1/systems/" + system).path("conflicts").asInt()).isEqualTo(2);
        assertThat(adviceOf(talent).id()).isEqualTo(firstAdvice);
        JsonNode merged = approve(gm, "merge", talent, "{\"version\":0,\"targetId\":\"" + type + "\"}");
        assertThat(merged.path("proposal").path("state").asString()).isEqualTo("merged");
        assertThat(merged.path("proposal").path("advice").isNull()).isTrue();
        assertThat(ontology.advices.values()).noneMatch(row -> row.proposalId().equals(UUID.fromString(talent)));

        // A term whose name a term holds: no merge is offered (it would add the taken name as an alias), and a
        // merge suggested anyway is stored as failed.
        JsonNode termClaim = adviceClaim(health);
        assertThat(termClaim.path("input").path("proposal").toString()).isEqualTo("{\"kind\":\"term\",\"name\":\"Saúde\","
                + "\"definition\":\"medem a saúde\",\"examples\":[\"saúde\"]}");
        assertThat(termClaim.path("input").path("taken").toString()).isEqualTo("{\"kind\":\"term\",\"name\":\"Saúde\","
                + "\"definition\":\"Pontos de Vida (PV): medem a saúde\"}");
        assertThat(termClaim.path("input").path("candidates").toString()).isEqualTo("[]");
        assertThat(advise(health, termClaim, "{\"action\":\"merge\",\"targetId\":\"" + term
                + "\",\"reason\":\"É o mesmo termo.\"}").statusCode()).isEqualTo(204);
        assertThat(pendingNamed(gm, system, "Saúde").path("advice").toString()).isEqualTo("{\"state\":\"failed\","
                + "\"action\":null,\"name\":null,\"targetId\":null,\"targetName\":null,\"reason\":null}");
        assertThat(adviceOf(health).code()).isEqualTo("proposal_advice.name_taken");
        UUID failedAdvice = adviceOf(health).id();

        // A failed advice is asked again by the next approve-all; a rename to a taken name fails too, a free one is
        // ready, and applying it is the existing approval under that name.
        assertThat(approveAll(gm, "/api/v1/systems/" + system).toString())
                .isEqualTo("{\"approved\":0,\"conflicts\":1,\"remaining\":0}");
        assertThat(adviceOf(health).id()).isNotEqualTo(failedAdvice);
        assertThat(adviceOf(health).state()).isEqualTo("pending");
        JsonNode second = adviceClaim(health);
        assertThat(advise(health, second, "{\"action\":\"rename\",\"name\":\"MAGIA\",\"reason\":\"Outro nome.\"}")
                .statusCode()).isEqualTo(204);
        assertThat(adviceOf(health).state()).isEqualTo("failed");
        approveAll(gm, "/api/v1/systems/" + system);
        JsonNode third = adviceClaim(health);
        assertThat(advise(health, third, "{\"action\":\"rename\",\"name\":\" Vitalidade \",\"targetId\":null,"
                + "\"reason\":\"Saúde já é um termo; Vitalidade não.\"}").statusCode()).isEqualTo(204);
        assertThat(pendingNamed(gm, system, "Saúde").path("advice").toString()).isEqualTo("{\"state\":\"ready\","
                + "\"action\":\"rename\",\"name\":\"Vitalidade\",\"targetId\":null,\"targetName\":null,"
                + "\"reason\":\"Saúde já é um termo; Vitalidade não.\"}");
        assertThat(new String(adviceOf(health).name(), StandardCharsets.ISO_8859_1)).doesNotContain("Vitalidade");
        approve(gm, health, "{\"version\":0,\"name\":\"Vitalidade\"}");
        assertThat(advicesOf(gm)).isEmpty();
        assertThat(json(get(gm, "/api/v1/systems/" + system + "/proposals")).path("total").asLong()).isZero();
        assertThat(approveAll(gm, "/api/v1/systems/" + system).toString())
                .isEqualTo("{\"approved\":0,\"conflicts\":0,\"remaining\":0}");

        assertThat(logged.list).anyMatch(event -> event.getFormattedMessage().equals("knowledge.proposals_approved_all")
                && hasPair(event, "approved", 1) && hasPair(event, "conflicts", 2) && hasPair(event, "advised", 2));
        assertThat(logged.list).anyMatch(event -> event.getFormattedMessage().equals("knowledge.proposal_advice_ended")
                && hasPair(event, "state", "ready") && hasPair(event, "action", "merge"));
        assertThat(logged.list).noneMatch(event -> event.getFormattedMessage().contains("Vitalidade")
                || String.valueOf(event.getKeyValuePairs()).contains("Vitalidade")
                || String.valueOf(event.getKeyValuePairs()).contains(MERGE_REASON));
    }

    @Test
    void approvingAllOfAMaterialIsItsOwnersOnlyAndAnAdviceGoesWithItsProposal() throws Exception {
        Gm gm = signUp();
        Gm other = signUp();
        // A system of no campaign: its deletion, at the end, has no conversation to look for.
        UUID system = UUID.fromString(json(send("POST", "/api/v1/systems", "{\"name\":\"Passageiro\"}"
                .getBytes(StandardCharsets.UTF_8), session(gm), "Content-Type", "application/json")).path("id")
                .asString());
        Uploaded uploaded = uploadTo(gm, "Livro.pdf", system);
        fiveProposals(gm, uploaded);
        Uploaded secondBook = uploadTo(gm, "Outro.pdf", system);
        withProposals(gm, secondBook, TALENTS, passage -> proposal("record_type", "Truque", "",
                example(passage, "Truque")) + "," + proposal("record_type", "Ofício", "", example(passage, "Ofício")));
        Uploaded third = uploadTo(gm, "Terceiro.pdf", system);
        withProposals(gm, third, TALENTS, passage -> proposal("record_type", "Feitiço", "",
                example(passage, "Feitiço")) + "," + proposal("record_type", "Livro", "", example(passage, "livro")));
        // In each material one name gets taken before the proposal of that name is decided.
        approve(gm, pending(gm, system, "Habilidade"), "{\"version\":0,\"name\":\"Talento\"}");
        approve(gm, pending(gm, system, "Pontos de Vida"), "{\"version\":0,\"name\":\"Saúde\"}");
        approve(gm, pending(gm, system, "Truque"), "{\"version\":0,\"name\":\"Ofício\"}");
        approve(gm, pending(gm, system, "Feitiço"), "{\"version\":0,\"name\":\"Livro\"}");
        String talent = pending(gm, system, "Talento");
        String health = pending(gm, system, "Saúde");
        String craft = pending(gm, system, "Ofício");
        String book = pending(gm, system, "Livro");

        // Another account's, an unknown and a malformed id are the same "not found", and nothing is approved.
        for (String path : List.of("/api/v1/systems/" + system, "/api/v1/materials/" + uploaded.materialId(),
                "/api/v1/systems/" + UUID.randomUUID(), "/api/v1/materials/" + UUID.randomUUID(),
                "/api/v1/systems/nada", "/api/v1/materials/nada")) {
            HttpResponse<String> refused = send("POST", path + "/proposals/approvals", null, session(other));
            assertThat(refused.statusCode()).as(path).isEqualTo(404);
            assertThat(code(refused)).as(path).isEqualTo("request.not_found");
        }
        assertThat(send("POST", "/api/v1/systems/" + system + "/proposals/approvals", null).statusCode())
                .isEqualTo(401);
        assertThat(json(get(gm, "/api/v1/systems/" + system + "/proposals")).path("total").asLong()).isEqualTo(5);
        assertThat(advicesOf(gm)).isEmpty();

        // The account reads in English: the reason is asked in it, and a core type is named in it.
        assertThat(accounts.updatePreferences(gm.id(), "en", null, null)).isTrue();
        assertThat(approveAll(gm, "/api/v1/materials/" + uploaded.materialId()).toString())
                .isEqualTo("{\"approved\":1,\"conflicts\":2,\"remaining\":0}");
        JsonNode claim = adviceClaim(talent);
        assertThat(claim.path("input").path("language").asString()).isEqualTo("en");
        assertThat(names(claim.path("input").path("candidates"))).startsWith("Rule", "Spell", "Item");
        String spell = claim.path("input").path("candidates").get(1).path("id").asString();
        assertThat(advise(talent, claim, "{\"action\":\"merge\",\"targetId\":\"" + spell
                + "\",\"reason\":\"A talent is a spell here.\"}").statusCode()).isEqualTo(204);
        JsonNode advice = pendingNamed(gm, system, "Talento").path("advice");
        assertThat(advice.path("targetName").asString()).isEqualTo("Spell");
        assertThat(advice.path("reason").asString()).isEqualTo("A talent is a spell here.");
        // A target of another account is no target: the advice fails, and names nothing of theirs.
        String theirs = json(get(other, "/api/v1/systems/" + starterSystem(other) + "/record-types")).path("items")
                .get(1).path("id").asString();
        approve(gm, "rejection", talent, "{\"version\":0}");
        assertThat(ontology.advices.values()).noneMatch(row -> row.proposalId().equals(UUID.fromString(talent)));

        // A job that fails ends its advice failed, with the job's code.
        UUID healthJob = adviceOf(health).jobId();
        JsonNode failing = adviceClaim(health);
        assertThat(outcome(healthJob, failing, "{\"outcome\":\"failed\",\"code\":\"model.unavailable\","
                + "\"retry\":false}").statusCode()).isEqualTo(204);
        assertThat(adviceOf(health).state()).isEqualTo("failed");
        assertThat(adviceOf(health).code()).isEqualTo("model.unavailable");
        assertThat(pendingNamed(gm, system, "Saúde").path("advice").path("state").asString()).isEqualTo("failed");

        // Asked again; another account's record type or term is no target; "reject" needs nothing else.
        assertThat(approveAll(gm, "/api/v1/materials/" + uploaded.materialId()).toString())
                .isEqualTo("{\"approved\":0,\"conflicts\":1,\"remaining\":0}");
        JsonNode again = adviceClaim(health);
        assertThat(advise(health, again, "{\"action\":\"merge\",\"targetId\":\"" + theirs
                + "\",\"reason\":\"Alvo de outra conta.\"}").statusCode()).isEqualTo(204);
        assertThat(adviceOf(health).code()).isEqualTo("proposal_advice.target_invalid");
        approveAll(gm, "/api/v1/materials/" + uploaded.materialId());
        JsonNode rejecting = adviceClaim(health);
        assertThat(advise(health, rejecting, "{\"action\":\"reject\",\"reason\":\"Already a term.\"}").statusCode())
                .isEqualTo(204);
        assertThat(pendingNamed(gm, system, "Saúde").path("advice").toString()).isEqualTo("{\"state\":\"ready\","
                + "\"action\":\"reject\",\"name\":null,\"targetId\":null,\"targetName\":null,"
                + "\"reason\":\"Already a term.\"}");

        // The second material's conflict: its advice is being written when its version is discarded.
        assertThat(approveAll(gm, "/api/v1/materials/" + secondBook.materialId()).toString())
                .isEqualTo("{\"approved\":0,\"conflicts\":1,\"remaining\":0}");
        UUID craftJob = adviceOf(craft).jobId();
        JsonNode running = adviceClaim(craft);
        HttpResponse<String> discarded = act(gm, secondBook, "discard");
        assertThat(discarded.statusCode()).as(discarded.body()).isEqualTo(200);
        assertThat(ontology.proposals).doesNotContainKey(UUID.fromString(craft));
        assertThat(ontology.advices.values()).noneMatch(row -> row.proposalId().equals(UUID.fromString(craft)));
        assertThat(jobs.row(craftJob).state()).isEqualTo("cancelled");
        // Its late result is the refusal of any ended claim, and nothing is stored.
        HttpResponse<String> late = outcome(craftJob, running, "{\"outcome\":\"done\",\"result\":{\"action\":\"reject\","
                + "\"reason\":\"Tarde.\"}}");
        assertThat(late.statusCode()).isEqualTo(403);
        assertThat(code(late)).isEqualTo("job.grant_refused");

        // The system's deletion takes the advices with its proposals, their unended jobs cancelled.
        assertThat(approveAll(gm, "/api/v1/materials/" + third.materialId()).toString())
                .isEqualTo("{\"approved\":0,\"conflicts\":1,\"remaining\":0}");
        assertThat(advicesOf(gm)).hasSize(2);
        UUID lastJob = adviceOf(book).jobId();
        assertThat(OwnerContext.callAs(gm.id(), () -> systemDeletion.delete(system))).isTrue();
        UUID ofSystem = deletionRows.rows.values().stream().filter(row -> row.targetId().equals(system)).findFirst()
                .orElseThrow().id();
        assertThat(systemDeletion.run(gm.id(), ofSystem)).isTrue();
        assertThat(advicesOf(gm)).isEmpty();
        assertThat(ontology.proposals.values()).noneMatch(row -> row.systemId().equals(system));
        assertThat(jobs.row(lastJob).state()).isEqualTo("cancelled");
    }

    /** A PDF upload attached to {@code system}. */
    private Uploaded uploadTo(Gm gm, String name, UUID system) throws Exception {
        return upload(gm, pdf(MIB), name, null, "filename " + Base64.getEncoder().encodeToString(
                name.getBytes(StandardCharsets.UTF_8)) + ",system " + Base64.getEncoder().encodeToString(
                system.toString().getBytes(StandardCharsets.UTF_8)));
    }

    private void withProposals(Gm gm, Uploaded uploaded, String text,
                               java.util.function.Function<UUID, String> proposals) throws Exception {
        withProposals(gm, uploaded, text, List.of(), proposals);
    }

    /**
     * A PDF of two pages read to review ({@code unreadable} pages unreadable), with one passage of {@code text} on page 1
     * and one records step over both pages, whose report carries no record and the proposals {@code proposals} gives
     * for that passage's id.
     */
    private void withProposals(Gm gm, Uploaded uploaded, String text, List<Integer> unreadable,
                               java.util.function.Function<UUID, String> proposals) throws Exception {
        StepRow step = recordsStepOf(gm, uploaded, text, unreadable);
        report(step, claimWithModel(step.jobId()), proposalsReport(proposals.apply(
                passages(uploaded.versionId()).getFirst().id())));
        assertThat(state(gm, uploaded)).isEqualTo("needs_review");
    }

    private StepRow recordsStepOf(Gm gm, Uploaded uploaded) throws Exception {
        return recordsStepOf(gm, uploaded, TALENTS, List.of());
    }

    /** As {@link #withProposals}, up to the records step, which is answered here. */
    private StepRow recordsStepOf(Gm gm, Uploaded uploaded, String text, List<Integer> unreadable) throws Exception {
        JsonNode cleanClaim = claim(uploaded.jobId());
        UUID original = output(uploaded.jobId(), cleanClaim, pdf(4000));
        UUID batch = output(uploaded.jobId(), cleanClaim, pdf(3000));
        report(steps(uploaded.versionId()).getFirst(), cleanClaim, "{\"pipelineVersion\":\"2\",\"pageTotal\":2,"
                + "\"original\":{\"fileId\":\"" + original + "\"},\"batches\":[{\"fileId\":\"" + batch
                + "\",\"firstPage\":1,\"lastPage\":2}],\"next\":[{\"stage\":\"triage\",\"firstPage\":1,\"lastPage\":2,"
                + "\"input\":\"" + batch + "\"}," + passagesStep(2) + "]}");
        StepRow triage = offeredStep(uploaded.versionId());
        report(triage, claim(triage.jobId()), triage(triage, 1, 2, List.of()));
        StepRow layout = offeredStep(uploaded.versionId());
        JsonNode layoutClaim = claim(layout.jobId());
        report(layout, layoutClaim, layout(layout, layoutClaim, 1, 2, unreadable));
        StepRow passages = offeredStep(uploaded.versionId());
        report(passages, claim(passages.jobId()), passagesReport(passage(1, text, "A"))
                .replace("\"outline\":[]", "\"outline\":[" + section(1, "A", 1) + "]")
                .replace("\"next\":[]", "\"next\":[" + recordsStep(1, 2) + "]"));
        return offeredStep(uploaded.versionId());
    }

    /**
     * A second records step of the version over its two pages, as a repeated report of the passages step would name
     * it: the version back to processing, its passages kept.
     */
    private StepRow repeatRecordsStep(Uploaded uploaded) {
        UUID owner = materials.versions.get(uploaded.versionId()).ownerId();
        OwnerContext.runAs(owner, () -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
            materials.changeVersionState(uploaded.versionId(), "processing", Instant.now());
            jobService.create("ingestion", created -> materials.insertStep(StepRow.records(Ids.newId(), owner,
                    uploaded.versionId(), created.id(), "records", 1, 2, Instant.now())));
        }));
        return offeredStep(uploaded.versionId());
    }

    private static String proposalsReport(String proposals) {
        return "{\"pipelineVersion\":\"2\",\"records\":[],\"proposals\":[" + proposals + "],\"next\":[]}";
    }

    private static String proposal(String kind, String name, String definition, String... examples) {
        return "{\"kind\":\"" + kind + "\",\"name\":\"" + name + "\",\"definition\":\"" + definition
                + "\",\"examples\":[" + String.join(",", examples) + "]}";
    }

    private static String example(UUID passageId, String quote) {
        return "{\"passageId\":\"" + passageId + "\",\"quote\":\"" + quote + "\"}";
    }

    private List<ProposalRow> proposalsOf(String materialId) {
        return ontology.proposals.values().stream()
                .filter(row -> UUID.fromString(materialId).equals(row.materialId())).toList();
    }

    /** The id of the system's pending proposal named {@code name}. */
    private String pending(Gm gm, UUID system, String name) throws Exception {
        return pendingNamed(gm, system, name).path("id").asString();
    }

    private JsonNode pendingNamed(Gm gm, UUID system, String name) throws Exception {
        for (JsonNode item : json(get(gm, "/api/v1/systems/" + system + "/proposals?limit=50")).path("items")) {
            if (item.path("name").asString().equals(name)) {
                return item;
            }
        }
        throw new AssertionError("no pending proposal " + name);
    }

    private HttpResponse<String> decide(Gm gm, String decision, String proposalId, String body) throws Exception {
        return send("POST", "/api/v1/proposals/" + proposalId + "/" + decision, body.getBytes(StandardCharsets.UTF_8),
                session(gm), "Content-Type", "application/json");
    }

    private JsonNode approve(Gm gm, String proposalId, String body) throws Exception {
        return approve(gm, "approval", proposalId, body);
    }

    private JsonNode approve(Gm gm, String decision, String proposalId, String body) throws Exception {
        HttpResponse<String> decided = decide(gm, decision, proposalId, body);
        assertThat(decided.statusCode()).as(decided.body()).isEqualTo(200);
        assertThat(decided.headers().firstValue("Cache-Control")).hasValue("no-store");
        return json(decided);
    }

    private static String code(HttpResponse<String> answer) {
        return json(answer).path("code").asString();
    }

    /** Whether a log event carries this key with this value (no pattern over the pairs' text, Sonar S8786). */
    private static boolean hasPair(ILoggingEvent event, String key, Object value) {
        List<org.slf4j.event.KeyValuePair> pairs = event.getKeyValuePairs();
        return pairs != null && pairs.stream().anyMatch(pair -> pair.key.equals(key)
                && String.valueOf(pair.value).equals(String.valueOf(value)));
    }

    // --- Story 2.1: the index

    @Autowired
    private InMemoryIndexStore index;
    @Autowired
    private IndexReconcile reconciles;
    @Autowired
    private io.github.gmshield.jobs.service.Jobs jobService;
    @Autowired
    private ScopeReads scopeReads;

    @Test
    void acceptingAVersionCreatesItsIndexChangesInRunsOf200InTheAcceptTransaction() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = reviewedWithPassages(gm, 450);
        // Matrix row "Accept" (its rollback is in IngestionIntegrationTest: these stores have no outer transaction).
        accept(gm, uploaded);

        List<IndexChangeRow> changes = indexChanges(uploaded.versionId());
        assertThat(changes).extracting(IndexChangeRow::firstOrdinal, IndexChangeRow::lastOrdinal,
                IndexChangeRow::recipe).containsExactly(tuple(0, 199, null), tuple(200, 399, null), tuple(400, 449, null));
        assertThat(changes).allSatisfy(change -> {
            JobRow job = jobs.row(change.jobId());
            assertThat(job.kind()).isEqualTo("index.change");
            assertThat(job.lane()).isEqualTo("ingestion");
            assertThat(job.ownerId()).isEqualTo(gm.id()).isEqualTo(change.ownerId());
        });
        assertThat(jobs.row(changes.getFirst().jobId()).state()).isEqualTo("offered");
        assertThat(materials.versions.get(uploaded.versionId()).indexRecipe()).isNull();
        assertThat(index.removals.values()).noneMatch(row -> row.versionId().equals(uploaded.versionId()));
    }

    @Test
    void anIndexChangeReadsItsRunWithTheOwnersTokenKeyAndTheVersionRecordsTheRecipeOnceAllAreDone() throws Exception {
        Gm gm = signUp();
        Gm other = signUp();
        Uploaded uploaded = reviewedWithPassages(gm, 450);
        UUID material = UUID.fromString(uploaded.materialId());
        MaterialRow row = materials.materials.get(material);
        materials.materials.put(material, new MaterialRow(row.id(), row.ownerId(), row.name(), row.createdAt(),
                "rulebook", "en", row.campaignId()));
        accept(gm, uploaded);
        List<PassageRow> stored = passages(uploaded.versionId());
        String key = Base64.getEncoder().encodeToString(vault.ownerTokenKey(gm.id()));
        assertThat(key).isNotEqualTo(Base64.getEncoder().encodeToString(vault.ownerTokenKey(other.id())));

        for (IndexChangeRow change : indexChanges(uploaded.versionId())) {
            // One ingestion job at a time: each change is offered once the one before it ended.
            assertThat(jobs.row(change.jobId()).state()).isEqualTo("offered");
            JsonNode claim = claim(change.jobId());
            JsonNode input = claim.path("input");
            assertThat(claim.path("kind").asString()).isEqualTo("index.change");
            assertThat(input.propertyNames()).containsExactlyInAnyOrder("source", "owner", "kind", "language",
                    "tokenKey", "passages");
            assertThat(input.path("source").asString()).isEqualTo(uploaded.versionId().toString());
            assertThat(input.path("owner").asString()).isEqualTo(gm.id().toString());
            assertThat(input.path("kind").asString()).isEqualTo("rulebook");
            assertThat(input.path("language").asString()).isEqualTo("en");
            assertThat(input.path("tokenKey").asString()).isEqualTo(key);
            assertThat(input.path("passages").asString()).isEqualTo("passages");

            // The input stream holds the job's run, and only it.
            assertThat(input(change.jobId(), claim, "source").statusCode()).isEqualTo(404);
            HttpResponse<byte[]> opened = input(change.jobId(), claim, "passages");
            assertThat(opened.statusCode()).isEqualTo(200);
            List<JsonNode> lines = new String(opened.body(), StandardCharsets.UTF_8).lines().map(JSON::readTree)
                    .toList();
            assertThat(lines).extracting(line -> line.path("ordinal").asInt())
                    .containsExactlyElementsOf(IntStream.rangeClosed(change.firstOrdinal(), change.lastOrdinal())
                            .boxed().toList());
            assertThat(lines).allSatisfy(line -> {
                int ordinal = line.path("ordinal").asInt();
                assertThat(line.propertyNames()).containsExactly("id", "ordinal", "page", "title", "sectionPath",
                        "text");
                assertThat(line.path("id").asString()).isEqualTo(stored.get(ordinal).id().toString());
                assertThat(line.path("page").asInt()).isEqualTo(1);
                assertThat(line.path("title").asString()).isEqualTo("Seção " + ordinal);
                assertThat(line.path("sectionPath").toString()).endsWith("\"Seção " + ordinal + "\"]");
                assertThat(line.path("text").asString()).isEqualTo("Texto " + ordinal);
            });
            assertThat(materials.versions.get(uploaded.versionId()).indexRecipe()).isNull();

            report(change, claim, "{\"indexRecipe\":\"1\",\"points\":" + lines.size() + "}");
        }

        // Matrix row "Accept": after the three changes, the version records the recipe they all reported.
        assertThat(materials.versions.get(uploaded.versionId()).indexRecipe()).isEqualTo("1");
        assertThat(indexChanges(uploaded.versionId())).extracting(IndexChangeRow::recipe).containsOnly("1");
        assertThat(logged.list).noneMatch(event -> event.getFormattedMessage().contains("Texto")
                || String.valueOf(event.getKeyValuePairs()).contains("Texto")
                || String.valueOf(event.getKeyValuePairs()).contains(key));
    }

    @Test
    void aSetReportedUnderTwoRecipesOrWithAFailedChangeRecordsNoRecipeAndAResultWithoutOneIsRefused()
            throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = reviewedWithPassages(gm, 401);
        accept(gm, uploaded);
        List<IndexChangeRow> changes = indexChanges(uploaded.versionId());
        assertThat(changes).hasSize(3);

        JsonNode first = claim(changes.get(0).jobId());
        for (String result : List.of("{}", "{\"indexRecipe\":\"two words\"}", "{\"indexRecipe\":7}")) {
            HttpResponse<String> refused = outcome(changes.get(0).jobId(), first,
                    "{\"outcome\":\"done\",\"result\":" + result + "}");
            assertThat(refused.statusCode()).as(result).isEqualTo(400);
            assertThat(json(refused).path("code").asString()).isEqualTo("job.result_invalid");
        }
        report(changes.get(0), first, "{\"indexRecipe\":\"1\"}");
        report(changes.get(1), claim(changes.get(1).jobId()), "{\"indexRecipe\":\"2\"}");
        assertThat(outcome(changes.get(2).jobId(), claim(changes.get(2).jobId()),
                "{\"outcome\":\"failed\",\"code\":\"index.passage_too_long\",\"retry\":false}").statusCode())
                .isEqualTo(204);

        assertThat(jobs.row(changes.get(2).jobId()).state()).isEqualTo("failed");
        assertThat(indexChanges(uploaded.versionId())).extracting(IndexChangeRow::recipe).containsExactly("1", "2", null);
        assertThat(materials.versions.get(uploaded.versionId()).indexRecipe()).isNull();
    }

    @Test
    void aNewRecipeStatedAtAClaimReindexesEachReadyVersionUnderAnotherOnceAndNeverOneStillPending()
            throws Exception {
        Gm gm = signUp();
        Uploaded indexed = reviewedWithPassages(gm, 2);
        Uploaded pending = reviewedWithPassages(gm, 2);
        Uploaded reviewed = reviewedWithPassages(gm, 2);
        accept(gm, indexed);
        IndexChangeRow done = indexChanges(indexed.versionId()).getFirst();
        report(done, claim(done.jobId()), "{\"indexRecipe\":\"old\"}");
        assertThat(materials.versions.get(indexed.versionId()).indexRecipe()).isEqualTo("old");
        accept(gm, pending);
        IndexChangeRow running = indexChanges(pending.versionId()).getFirst();
        // Matrix row "Old worker": a claim without a body works and reconciles nothing.
        Set<UUID> before = Set.copyOf(jobs.rows.keySet());
        claim(running.jobId());
        reconciles.settled().get(10, TimeUnit.SECONDS);
        assertThat(jobs.rows.keySet()).isEqualTo(before);

        // Matrix row "Recipe change": a claim states a recipe this backend has not seen last.
        String recipe = "r" + UUID.randomUUID().toString().substring(0, 8);
        stateRecipe(recipe);

        List<IndexChangeRow> again = indexChanges(indexed.versionId());
        assertThat(again).singleElement().satisfies(change -> {
            assertThat(change.jobId()).isNotEqualTo(done.jobId());
            assertThat(change.recipe()).isNull();
            assertThat(jobs.row(change.jobId()).kind()).isEqualTo("index.change");
            assertThat(jobs.row(change.jobId()).state()).isIn("waiting", "offered");
        });
        assertThat(materials.versions.get(indexed.versionId()).indexRecipe()).isNull();
        assertThat(indexChanges(pending.versionId())).containsExactly(running);
        assertThat(indexChanges(reviewed.versionId())).isEmpty();

        // Once: the same recipe again, or another one while the new set is pending, gives no second set.
        stateRecipe(recipe);
        stateRecipe(recipe + "b");
        assertThat(indexChanges(indexed.versionId())).isEqualTo(again);
        assertThat(indexChanges(pending.versionId())).containsExactly(running);
        assertThat(indexChanges(reviewed.versionId())).isEmpty();
    }

    @Test
    void aRecipeStatedWithNoClaimReindexesAtOnceAsAtAClaim() throws Exception {
        Gm gm = signUp();
        Uploaded indexed = reviewedWithPassages(gm, 450);
        accept(gm, indexed);
        for (IndexChangeRow change : indexChanges(indexed.versionId())) {
            report(change, claim(change.jobId()), "{\"indexRecipe\":\"old\"}");
        }
        assertThat(materials.versions.get(indexed.versionId()).indexRecipe()).isEqualTo("old");
        Set<UUID> before = Set.copyOf(jobs.rows.keySet());

        // Matrix row "Deploy": a backend that has not seen this recipe yet hears it from the worker's check, with no
        // job offered or claimed; the version gets its new set at once.
        String recipe = "d" + UUID.randomUUID().toString().substring(0, 8);
        stateRecipeWithoutClaim(recipe);

        List<IndexChangeRow> again = indexChanges(indexed.versionId());
        assertThat(again).hasSize(3).allSatisfy(change -> {
            assertThat(before).doesNotContain(change.jobId());
            assertThat(change.recipe()).isNull();
            assertThat(change.retries()).isZero();
            assertThat(jobs.row(change.jobId()).kind()).isEqualTo("index.change");
        });
        assertThat(materials.versions.get(indexed.versionId()).indexRecipe()).isNull();
        // Matrix row "Same recipe again": the next checks state it again and change nothing.
        stateRecipeWithoutClaim(recipe);
        stateRecipeWithoutClaim(recipe);
        assertThat(indexChanges(indexed.versionId())).isEqualTo(again);
    }

    // --- the retry of failed index changes (indexing at worker start)

    @Autowired
    private IndexRetrySweep retries;

    @Test
    void theSweepRetriesOnlyAFailedRunWithANewJobAndTheVersionRecordsTheRecipeOnceTheRetrySucceeds()
            throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = reviewedWithPassages(gm, 401);
        accept(gm, uploaded);
        List<IndexChangeRow> changes = indexChanges(uploaded.versionId());
        report(changes.get(0), claim(changes.get(0).jobId()), "{\"indexRecipe\":\"1\"}");
        // Matrix row "Run fails": the second run's job ends failed (retries 0).
        assertThat(outcome(changes.get(1).jobId(), claim(changes.get(1).jobId()),
                "{\"outcome\":\"failed\",\"code\":\"index.embedding_unavailable\",\"retry\":false}").statusCode())
                .isEqualTo(204);
        report(changes.get(2), claim(changes.get(2).jobId()), "{\"indexRecipe\":\"1\"}");
        assertThat(jobs.row(changes.get(1).jobId()).state()).isEqualTo("failed");
        assertThat(materials.versions.get(uploaded.versionId()).indexRecipe()).isNull();
        onlyTheseFailedRunsToRetry(gm);
        changes = indexChanges(uploaded.versionId());
        Set<UUID> before = Set.copyOf(jobs.rows.keySet());

        assertThat(retries.sweep()).isEqualTo(1);

        // Only the failed run moved, to a new job of its own: same range, no recipe, one retry. Its failed job stays.
        List<IndexChangeRow> after = indexChanges(uploaded.versionId());
        assertThat(after).hasSize(3);
        assertThat(after.get(0)).isEqualTo(changes.get(0));
        assertThat(after.get(2)).isEqualTo(changes.get(2));
        IndexChangeRow retried = after.get(1);
        assertThat(retried.jobId()).isNotIn(before);
        assertThat(retried).extracting(IndexChangeRow::firstOrdinal, IndexChangeRow::lastOrdinal,
                IndexChangeRow::recipe, IndexChangeRow::retries).containsExactly(200, 399, null, 1);
        assertThat(jobs.row(retried.jobId()).kind()).isEqualTo("index.change");
        assertThat(jobs.row(retried.jobId()).ownerId()).isEqualTo(gm.id());
        assertThat(jobs.row(retried.jobId()).state()).isEqualTo("offered");
        assertThat(jobs.row(changes.get(1).jobId()).state()).isEqualTo("failed");
        assertThat(jobs.rows.keySet()).hasSize(before.size() + 1);
        assertThat(logged.list).filteredOn(event -> "index.change_retried".equals(event.getFormattedMessage()))
                .singleElement().satisfies(event -> assertThat(event.getKeyValuePairs().toString())
                        .contains(retried.jobId().toString()).contains("retries=\"1\""));
        // Nothing else is failed: the next sweep does nothing.
        assertThat(retries.sweep()).isZero();
        assertThat(indexChanges(uploaded.versionId())).isEqualTo(after);

        // The retry reads the same run, and once it is done the version records the recipe.
        JsonNode claim = claim(retried.jobId());
        assertThat(new String(input(retried.jobId(), claim, "passages").body(), StandardCharsets.UTF_8).lines()
                .map(JSON::readTree).map(line -> line.path("ordinal").asInt()))
                .containsExactlyElementsOf(IntStream.rangeClosed(200, 399).boxed().toList());
        report(retried, claim, "{\"indexRecipe\":\"1\"}");
        assertThat(materials.versions.get(uploaded.versionId()).indexRecipe()).isEqualTo("1");
        assertThat(retries.sweep()).isZero();
    }

    @Test
    void aRunIsRetriedAtMostThreeTimesAndNeverForARemovedVersionAndANewSetStartsAtZero() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = reviewedWithPassages(gm, 3);
        accept(gm, uploaded);
        IndexChangeRow run = indexChanges(uploaded.versionId()).getFirst();
        for (int retry = 1; retry <= 3; retry++) {
            fail(run);
            onlyTheseFailedRunsToRetry(gm);
            assertThat(retries.sweep()).isEqualTo(1);
            run = indexChanges(uploaded.versionId()).getFirst();
            assertThat(run.retries()).isEqualTo(retry);
            assertThat(jobs.row(run.jobId()).state()).isEqualTo("offered");
        }
        // Matrix row "Retries used": the third retry fails too; the run is not retried again.
        fail(run);
        assertThat(retries.sweep()).isZero();
        assertThat(indexChanges(uploaded.versionId())).containsExactly(run);
        assertThat(jobs.row(run.jobId()).state()).isEqualTo("failed");

        // The next reconcile (a backend start, or a new recipe) gives the version a new set, back at 0.
        stateRecipeWithoutClaim("z" + UUID.randomUUID().toString().substring(0, 8));
        IndexChangeRow fresh = indexChanges(uploaded.versionId()).getFirst();
        assertThat(fresh.jobId()).isNotEqualTo(run.jobId());
        assertThat(fresh.retries()).isZero();
        // The reconcile may have given other tests' versions new sets too: none of them takes the lane.
        endEveryUnendedJob();

        // Matrix row "Removed version": a failed run of a discarded version is never retried. (No route discards an
        // accepted version until Story 3.4: the store does it, as that removal will.)
        Uploaded removed = reviewedWithPassages(gm, 3);
        accept(gm, removed);
        IndexChangeRow removedRun = indexChanges(removed.versionId()).getFirst();
        fail(removedRun);
        // Its removal is left finished, so the removal sweep's own tests never meet it.
        OwnerContext.runAs(gm.id(), () -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
            assertThat(materials.discardVersion(removed.versionId(), Instant.now())).isTrue();
            assertThat(materials.clearRemovalPending(removed.versionId(), Instant.now())).isTrue();
        }));
        assertThat(retries.sweep()).isZero();
        assertThat(indexChanges(removed.versionId())).containsExactly(removedRun);
    }

    @Test
    void oneOwnersFailingRetryNeverStopsAnotherOwnersRetry() throws Exception {
        Gm first = signUp();
        Gm second = signUp();
        // The sweep visits the owners by id: the one visited first fails.
        Gm failing = first.id().compareTo(second.id()) < 0 ? first : second;
        Gm other = failing == first ? second : first;
        IndexChangeRow failingRun = failedRun(failing);
        IndexChangeRow otherRun = failedRun(other);
        jobs.rows.replaceAll((id, row) -> "index.change".equals(row.kind()) && "failed".equals(row.state())
                && !row.ownerId().equals(first.id()) && !row.ownerId().equals(second.id())
                ? row.released("cancelled", null, row.updatedAt()) : row);
        index.refusedMoves.add(failingRun.jobId());
        try {
            assertThat(retries.sweep()).isEqualTo(1);
        } finally {
            index.refusedMoves.clear();
        }

        // The other owner's run got its new job; the failing owner's is untouched, logged, and tried next time.
        IndexChangeRow moved = indexChanges(otherRun.versionId()).getFirst();
        assertThat(moved.jobId()).isNotEqualTo(otherRun.jobId());
        assertThat(moved.retries()).isEqualTo(1);
        assertThat(jobs.row(moved.jobId()).state()).isEqualTo("offered");
        assertThat(indexChanges(failingRun.versionId())).containsExactly(failingRun);
        assertThat(logged.list).filteredOn(event -> "index.retry_owner_failed".equals(event.getFormattedMessage()))
                .singleElement().satisfies(event -> assertThat(event.getKeyValuePairs().toString())
                        .contains(failing.id().toString()).doesNotContain(other.id().toString()));
        endEveryUnendedJob();
        assertThat(retries.sweep()).isEqualTo(1);
        assertThat(indexChanges(failingRun.versionId()).getFirst().retries()).isEqualTo(1);
        endEveryUnendedJob();
    }

    /** An accepted version of the GM with one run, whose job ended failed. */
    private IndexChangeRow failedRun(Gm gm) throws Exception {
        Uploaded uploaded = reviewedWithPassages(gm, 3);
        accept(gm, uploaded);
        IndexChangeRow run = indexChanges(uploaded.versionId()).getFirst();
        fail(run);
        return run;
    }

    /** Ends every job left waiting, offered or running, as each test starts. */
    private void endEveryUnendedJob() {
        jobs.rows.replaceAll((id, row) -> row.state().equals("offered") || row.state().equals("running")
                || row.state().equals("waiting") ? row.released("cancelled", null, row.updatedAt()) : row);
    }

    /** Ends the run's job failed at once, through its claim. */
    private void fail(IndexChangeRow run) throws Exception {
        assertThat(outcome(run.jobId(), claim(run.jobId()),
                "{\"outcome\":\"failed\",\"code\":\"index.embedding_unavailable\",\"retry\":false}").statusCode())
                .isEqualTo(204);
        assertThat(jobs.row(run.jobId()).state()).isEqualTo("failed");
    }

    /**
     * Leaves only this GM's failed index changes for the sweep: those earlier tests left behind are marked cancelled,
     * so their retries never take the ingestion lane from this test's.
     */
    private void onlyTheseFailedRunsToRetry(Gm gm) {
        jobs.rows.replaceAll((id, row) -> "index.change".equals(row.kind()) && "failed".equals(row.state())
                && !row.ownerId().equals(gm.id()) ? row.released("cancelled", null, row.updatedAt()) : row);
    }

    /** The worker's statement of {@code recipe} at a check (no claim), then the reconcile it asks. */
    private void stateRecipeWithoutClaim(String recipe) throws Exception {
        HttpResponse<String> stated = worker("PUT", "/internal/v1/index-recipe",
                ("{\"indexRecipe\":\"" + recipe + "\"}").getBytes(StandardCharsets.UTF_8),
                "Content-Type", "application/json");
        assertThat(stated.statusCode()).as(stated.body()).isEqualTo(204);
        reconciles.settled().get(10, TimeUnit.SECONDS);
    }

    @Test
    void aClaimWithARecipeThatIsNotOneIsRefusedAndTheJobStaysOffered() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = upload(gm, pdf(MIB), "Livro.pdf", null);
        for (String body : List.of("{\"indexRecipe\":\"two words\"}", "{\"indexRecipe\":\"" + "x".repeat(33) + "\"}")) {
            HttpResponse<String> refused = worker("POST", "/internal/v1/jobs/" + uploaded.jobId() + "/claims",
                    body.getBytes(StandardCharsets.UTF_8), "Content-Type", "application/json");
            assertThat(refused.statusCode()).as(body).isEqualTo(400);
        }
        assertThat(jobs.row(uploaded.jobId()).state()).isEqualTo("offered");
        HttpResponse<String> claimed = worker("POST", "/internal/v1/jobs/" + uploaded.jobId() + "/claims",
                "{}".getBytes(StandardCharsets.UTF_8), "Content-Type", "application/json");
        assertThat(claimed.statusCode()).as(claimed.body()).isEqualTo(201);
    }

    @Test
    void discardCancelsTheVersionsUnendedIndexChangesAndCreatesTheRemovalOfItsPoints() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = reviewedWithPassages(gm, 3);
        // A version under review has no index change: one is recorded here, as a removed ready version (Story 3.4)
        // may still have one.
        UUID change = OwnerContext.callAs(gm.id(), () -> new TransactionTemplate(transactions).execute(status ->
                jobService.create("index.change", job -> index.insertChange(new IndexChangeRow(job.id(), gm.id(),
                        uploaded.versionId(), 0, 2, null))).id()));
        assertThat(jobs.row(change).state()).isEqualTo("offered");

        // Matrix row "Discard".
        assertThat(act(gm, uploaded, "discard").statusCode()).isEqualTo(200);

        assertThat(jobs.row(change).state()).isEqualTo("cancelled");
        IndexRemovalRow removal = index.removals.values().stream()
                .filter(row -> row.versionId().equals(uploaded.versionId())).collect(java.util.stream.Collectors
                        .collectingAndThen(java.util.stream.Collectors.toList(), List::getFirst));
        assertThat(removal.ownerId()).isEqualTo(gm.id());
        JobRow job = jobs.row(removal.jobId());
        assertThat(job.kind()).isEqualTo("index.removal");
        assertThat(job.lane()).isEqualTo("ingestion");
        assertThat(job.state()).isEqualTo("offered");
        JsonNode claim = claim(removal.jobId());
        assertThat(claim.path("input").propertyNames()).containsExactlyInAnyOrder("source", "owner");
        assertThat(claim.path("input").path("source").asString()).isEqualTo(uploaded.versionId().toString());
        assertThat(claim.path("input").path("owner").asString()).isEqualTo(gm.id().toString());
        assertThat(input(removal.jobId(), claim, "passages").statusCode()).isEqualTo(404);
        assertThat(outcome(removal.jobId(), claim, "{\"outcome\":\"done\",\"result\":{}}").statusCode()).isEqualTo(204);
        assertThat(jobs.row(removal.jobId()).state()).isEqualTo("done");
    }

    @Test
    void anIndexChangeOfAVersionSupersededWhileItsSetIsPendingStillRunsAndCompletes() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = reviewedWithPassages(gm, 3);
        accept(gm, uploaded);
        IndexChangeRow change = indexChanges(uploaded.versionId()).getFirst();
        assertThat(jobs.row(change.jobId()).state()).isEqualTo("offered");
        // A newer version of the material, under review (no route makes one yet), is accepted: the first is superseded.
        VersionRow first = materials.versions.get(uploaded.versionId());
        UUID newer = UUID.randomUUID();
        Instant later = first.createdAt().plusSeconds(60);
        OwnerContext.runAs(gm.id(), () -> new TransactionTemplate(transactions).executeWithoutResult(status ->
                materials.insertVersion(new VersionRow(newer, gm.id(), first.materialId(), "needs_review", "pdf",
                        first.sizeBytes(), later, later, 1, "2", null))));
        accept(gm, uploaded);
        assertThat(materials.versions.get(uploaded.versionId()).state()).isEqualTo("superseded");
        assertThat(materials.versions.get(newer).state()).isEqualTo("ready");
        // A superseded version keeps its points: no removal, and its pending change still runs.
        assertThat(index.removals.values()).noneMatch(row -> row.versionId().equals(uploaded.versionId()));

        JsonNode claim = claim(change.jobId());
        assertThat(claim.path("input").path("source").asString()).isEqualTo(uploaded.versionId().toString());
        assertThat(claim.path("input").path("passages").asString()).isEqualTo("passages");
        HttpResponse<byte[]> opened = input(change.jobId(), claim, "passages");
        assertThat(opened.statusCode()).isEqualTo(200);
        assertThat(new String(opened.body(), StandardCharsets.UTF_8).lines().map(JSON::readTree)
                .map(line -> line.path("text").asString())).containsExactly("Texto 0", "Texto 1", "Texto 2");
        report(change, claim, "{\"indexRecipe\":\"1\"}");

        assertThat(jobs.row(change.jobId()).state()).isEqualTo("done");
        assertThat(materials.versions.get(uploaded.versionId()).indexRecipe()).isEqualTo("1");
    }

    @Test
    void aFailedRunOfASupersededVersionIsRetriedWithANewJob() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = reviewedWithPassages(gm, 3);
        accept(gm, uploaded);
        IndexChangeRow change = indexChanges(uploaded.versionId()).getFirst();
        // A newer version of the material, under review (no route makes one yet), is accepted: the first is superseded.
        VersionRow first = materials.versions.get(uploaded.versionId());
        UUID newer = UUID.randomUUID();
        Instant later = first.createdAt().plusSeconds(60);
        OwnerContext.runAs(gm.id(), () -> new TransactionTemplate(transactions).executeWithoutResult(status ->
                materials.insertVersion(new VersionRow(newer, gm.id(), first.materialId(), "needs_review", "pdf",
                        first.sizeBytes(), later, later, 1, "2", null))));
        accept(gm, uploaded);
        assertThat(materials.versions.get(uploaded.versionId()).state()).isEqualTo("superseded");
        fail(change);
        onlyTheseFailedRunsToRetry(gm);

        assertThat(retries.sweep()).isEqualTo(1);

        IndexChangeRow moved = indexChanges(uploaded.versionId()).getFirst();
        assertThat(moved.jobId()).isNotEqualTo(change.jobId());
        assertThat(moved).extracting(IndexChangeRow::firstOrdinal, IndexChangeRow::lastOrdinal,
                IndexChangeRow::retries).containsExactly(change.firstOrdinal(), change.lastOrdinal(), 1);
        assertThat(jobs.row(moved.jobId()).state()).isEqualTo("offered");
        assertThat(jobs.row(change.jobId()).state()).isEqualTo("failed");
        endEveryUnendedJob();
    }

    /** A PDF of one page read until review, with {@code count} passages: passage i in section "Seção i". */
    private Uploaded reviewedWithPassages(Gm gm, int count) throws Exception {
        Uploaded uploaded = upload(gm, pdf(MIB), "Livro.pdf", null);
        StepRow step = passagesStepAfterReading(uploaded, 1);
        String[] items = IntStream.range(0, count).mapToObj(i -> passage(1, "Texto " + i, "Capítulo", "Seção " + i))
                .toArray(String[]::new);
        report(step, claim(step.jobId()), passagesReport(items));
        assertThat(state(gm, uploaded)).isEqualTo("needs_review");
        return uploaded;
    }

    private List<IndexChangeRow> indexChanges(UUID versionId) {
        return index.changes.values().stream().filter(row -> row.versionId().equals(versionId))
                .sorted(Comparator.comparing(IndexChangeRow::records).thenComparingInt(IndexChangeRow::firstOrdinal))
                .toList();
    }

    private void report(IndexChangeRow change, JsonNode claim, String result) throws Exception {
        HttpResponse<String> reported = outcome(change.jobId(), claim, "{\"outcome\":\"done\",\"result\":" + result
                + "}");
        assertThat(reported.statusCode()).as(reported.body()).isEqualTo(204);
    }

    /** A claim of an unknown job that states {@code recipe} (refused, 404), then waits for the reconcile it asks. */
    private void stateRecipe(String recipe) throws Exception {
        HttpResponse<String> stated = worker("POST", "/internal/v1/jobs/" + UUID.randomUUID() + "/claims",
                ("{\"indexRecipe\":\"" + recipe + "\"}").getBytes(StandardCharsets.UTF_8),
                "Content-Type", "application/json");
        assertThat(stated.statusCode()).as(stated.body()).isEqualTo(404);
        reconciles.settled().get(10, TimeUnit.SECONDS);
    }

    // --- Story 4.2 part B: the records runs

    @Test
    void acceptingAVersionWithRecordsIndexesThemInRunsByPageAndTheRecipeWaitsForThem() throws Exception {
        Gm gm = signUp();
        endEveryUnendedJob();
        Uploaded uploaded = reviewedWithPassages(gm, 250);
        // 230 records, 15 a page from page 1: the 200th is on page 14, whose last record is the 210th.
        List<ExtractedRecords.Extracted> found = storeRecords(gm, uploaded, 230, 15);
        accept(gm, uploaded);

        // Matrix row "Accept with records": 2 passages runs, then 2 records runs, cut by first page.
        List<IndexChangeRow> changes = indexChanges(uploaded.versionId());
        assertThat(changes).extracting(IndexChangeRow::records, IndexChangeRow::firstOrdinal,
                IndexChangeRow::lastOrdinal, IndexChangeRow::recipe).containsExactly(tuple(false, 0, 199, null),
                tuple(false, 200, 249, null), tuple(true, 1, 14, null), tuple(true, 15, 16, null));
        assertThat(changes).allSatisfy(change -> assertThat(jobs.row(change.jobId()).kind()).isEqualTo("index.change"));
        List<RecordRow> stored = recordsOf(uploaded.versionId());
        Map<UUID, Integer> served = new LinkedHashMap<>();

        for (IndexChangeRow change : changes) {
            JsonNode claim = claim(change.jobId());
            JsonNode input = claim.path("input");
            String name = change.records() ? "records" : "passages";
            String other = change.records() ? "passages" : "records";
            assertThat(input.propertyNames()).containsExactlyInAnyOrder("source", "owner", "kind", "language",
                    "tokenKey", name);
            assertThat(input.path(name).asString()).isEqualTo(name);
            // Exactly one input per run: a passages run serves no records, a records run no passages.
            assertThat(input(change.jobId(), claim, other).statusCode()).isEqualTo(404);
            HttpResponse<byte[]> opened = input(change.jobId(), claim, name);
            assertThat(opened.statusCode()).isEqualTo(200);
            List<JsonNode> lines = new String(opened.body(), StandardCharsets.UTF_8).lines().map(JSON::readTree)
                    .toList();
            if (change.records()) {
                assertThat(lines).allSatisfy(line -> {
                    assertThat(line.propertyNames()).containsExactly("id", "page", "type", "name", "fields");
                    assertThat(line.path("page").asInt()).isBetween(change.firstOrdinal(), change.lastOrdinal());
                    served.put(UUID.fromString(line.path("id").asString()), line.path("page").asInt());
                });
                assertThat(lines).hasSize(change.firstOrdinal() == 1 ? 210 : 20);
            } else {
                assertThat(lines).hasSize(change.firstOrdinal() == 0 ? 200 : 50);
            }
            // The version records the recipe only once every run is done, its records runs included.
            assertThat(materials.versions.get(uploaded.versionId()).indexRecipe()).isNull();
            report(change, claim, "{\"indexRecipe\":\"1\",\"points\":" + lines.size() + "}");
        }

        assertThat(materials.versions.get(uploaded.versionId()).indexRecipe()).isEqualTo("1");
        // One line per record, in page order, its id the record's id, its page the record's first page.
        assertThat(served.keySet()).containsExactlyElementsOf(stored.stream().map(RecordRow::id).toList());
        assertThat(served.values()).containsExactlyElementsOf(stored.stream().map(RecordRow::firstPage).toList());
        RecordRow first = stored.getFirst();
        assertThat(found.getFirst().name()).isEqualTo("Magia 0");
        assertThat(served).containsEntry(first.id(), 1);
        // Names and fields leave only through the input: no log line holds them.
        assertThat(logged.list).noneMatch(event -> event.getFormattedMessage().contains("Magia")
                || String.valueOf(event.getKeyValuePairs()).contains("Magia")
                || String.valueOf(event.getKeyValuePairs()).contains("Componente"));
        assertThat(logged.list).anyMatch(event -> event.getFormattedMessage().equals("index.records_opened")
                && String.valueOf(event.getKeyValuePairs()).contains("records=\"210\""));
    }

    @Test
    void aRecordsRunServesEachRecordDecryptedWithItsTypeAndFieldsInOrder() throws Exception {
        Gm gm = signUp();
        endEveryUnendedJob();
        Uploaded uploaded = reviewedWithPassages(gm, 2);
        UUID passageId = passages(uploaded.versionId()).getFirst().id();
        OwnerContext.callAs(gm.id(), () -> new TransactionTemplate(transactions).execute(status ->
                extracted.replaceRange(uploaded.versionId(), 1, 10, List.of(
                        new ExtractedRecords.Extracted("spell", "Bola de Fogo", List.of(
                                new ExtractedRecords.Field("Nível", "3"),
                                new ExtractedRecords.Field("Alcance", "45 m\n\"longo\"")), List.of(passageId), 2),
                        new ExtractedRecords.Extracted("item", "Corda", List.of(), List.of(passageId), 7)))));
        accept(gm, uploaded);
        List<IndexChangeRow> changes = indexChanges(uploaded.versionId());
        assertThat(changes).extracting(IndexChangeRow::records).containsExactly(false, true);
        IndexChangeRow passagesRun = changes.get(0);
        IndexChangeRow run = changes.get(1);
        assertThat(run).extracting(IndexChangeRow::firstOrdinal, IndexChangeRow::lastOrdinal).containsExactly(2, 7);
        report(passagesRun, claim(passagesRun.jobId()), "{\"indexRecipe\":\"1\"}");
        List<RecordRow> stored = recordsOf(uploaded.versionId());

        JsonNode claim = claim(run.jobId());
        List<JsonNode> lines = new String(input(run.jobId(), claim, "records").body(), StandardCharsets.UTF_8).lines()
                .map(JSON::readTree).toList();

        assertThat(lines).extracting(JsonNode::toString).containsExactly(
                "{\"id\":\"" + stored.get(0).id() + "\",\"page\":2,\"type\":\"spell\",\"name\":\"Bola de Fogo\","
                        + "\"fields\":[{\"name\":\"Nível\",\"value\":\"3\"},{\"name\":\"Alcance\","
                        + "\"value\":\"45 m\\n\\\"longo\\\"\"}]}",
                "{\"id\":\"" + stored.get(1).id() + "\",\"page\":7,\"type\":\"item\",\"name\":\"Corda\","
                        + "\"fields\":[]}");
        report(run, claim, "{\"indexRecipe\":\"1\"}");
        assertThat(materials.versions.get(uploaded.versionId()).indexRecipe()).isEqualTo("1");
    }

    @Test
    void aVersionWithoutRecordsGetsPassagesRunsOnlyAndAVersionNeverAcceptedNone() throws Exception {
        Gm gm = signUp();
        endEveryUnendedJob();
        Uploaded prose = reviewedWithPassages(gm, 3);
        accept(gm, prose);
        // Matrix row "No records": passages runs only, as before.
        assertThat(indexChanges(prose.versionId())).extracting(IndexChangeRow::records, IndexChangeRow::firstOrdinal,
                IndexChangeRow::lastOrdinal).containsExactly(tuple(false, 0, 2));
        // Its index change would hold the ingestion lane.
        endEveryUnendedJob();

        // Records of a version under review get no run, so no point.
        Uploaded reviewed = reviewedWithPassages(gm, 3);
        storeRecords(gm, reviewed, 5, 5);
        assertThat(indexChanges(reviewed.versionId())).isEmpty();
        endEveryUnendedJob();
    }

    @Test
    void aFailedRecordsRunIsRetriedAsARecordsRunAndNeverShowsInSearchOrTheNotices() throws Exception {
        Gm gm = signUp();
        endEveryUnendedJob();
        Uploaded uploaded = reviewedWithPassages(gm, 3);
        storeRecords(gm, uploaded, 4, 2);
        accept(gm, uploaded);
        List<IndexChangeRow> changes = indexChanges(uploaded.versionId());
        assertThat(changes).extracting(IndexChangeRow::records).containsExactly(false, true);
        IndexChangeRow passagesRun = changes.get(0);
        IndexChangeRow recordsRun = changes.get(1);
        List<UUID> version = List.of(uploaded.versionId());

        // While both runs are pending, the notice counts the 3 passages; the records add nothing.
        assertThat(OwnerContext.callAs(gm.id(), () -> scopeReads.indexing(version)))
                .contains(new ScopeReads.Indexing(3));
        assertThat(OwnerContext.callAs(gm.id(), () -> scopeReads.pendingPassages(version))).hasSize(3);
        report(passagesRun, claim(passagesRun.jobId()), "{\"indexRecipe\":\"1\"}");
        // Matrix row "Search": the passages are indexed; the pending records run changes neither the notice nor search.
        assertThat(OwnerContext.callAs(gm.id(), () -> scopeReads.indexing(version))).isEmpty();
        assertThat(OwnerContext.callAs(gm.id(), () -> scopeReads.pendingPassages(version))).isEmpty();
        assertThat(materials.versions.get(uploaded.versionId()).indexRecipe()).isNull();

        // Matrix row "Records run fails": Ollama or Qdrant down; the notices stay as if there were no records.
        fail(recordsRun);
        assertThat(OwnerContext.callAs(gm.id(), () -> scopeReads.failed(version))).isEmpty();
        assertThat(OwnerContext.callAs(gm.id(), () -> scopeReads.indexing(version))).isEmpty();
        assertThat(OwnerContext.callAs(gm.id(), () -> scopeReads.pendingPassages(version))).isEmpty();

        // The sweep retries it like a passages run: a new job, the same pages, still a records run.
        onlyTheseFailedRunsToRetry(gm);
        assertThat(retries.sweep()).isEqualTo(1);
        IndexChangeRow moved = indexChanges(uploaded.versionId()).get(1);
        assertThat(moved.jobId()).isNotEqualTo(recordsRun.jobId());
        assertThat(moved).extracting(IndexChangeRow::records, IndexChangeRow::firstOrdinal, IndexChangeRow::lastOrdinal,
                IndexChangeRow::retries).containsExactly(true, 1, 2, 1);
        JsonNode claim = claim(moved.jobId());
        assertThat(claim.path("input").path("records").asString()).isEqualTo("records");
        assertThat(new String(input(moved.jobId(), claim, "records").body(), StandardCharsets.UTF_8).lines())
                .hasSize(4);
        report(moved, claim, "{\"indexRecipe\":\"1\"}");
        assertThat(materials.versions.get(uploaded.versionId()).indexRecipe()).isEqualTo("1");
    }

    @Test
    void aRecordsRunFailedForGoodIsCutAgainAloneAtTheNextReconcileAndANewRecipeIndexesTheWholeSetAgain()
            throws Exception {
        Gm gm = signUp();
        endEveryUnendedJob();
        String recipe = "r" + UUID.randomUUID().toString().substring(0, 8);
        Uploaded uploaded = reviewedWithPassages(gm, 3);
        storeRecords(gm, uploaded, 4, 2);
        accept(gm, uploaded);
        List<UUID> version = List.of(uploaded.versionId());
        IndexChangeRow passagesRun = indexChanges(uploaded.versionId()).get(0);
        report(passagesRun, claim(passagesRun.jobId()), "{\"indexRecipe\":\"" + recipe + "\"}");
        IndexChangeRow passagesDone = indexChanges(uploaded.versionId()).get(0);
        assertThat(passagesDone.recipe()).isEqualTo(recipe);
        // The records run fails, and so does each of its 3 retries: the sweep has none left.
        IndexChangeRow recordsRun = indexChanges(uploaded.versionId()).get(1);
        fail(recordsRun);
        for (int retry = 1; retry <= IndexChangeRow.MAX_RETRIES; retry++) {
            onlyTheseFailedRunsToRetry(gm);
            assertThat(retries.sweep()).isEqualTo(1);
            recordsRun = indexChanges(uploaded.versionId()).get(1);
            fail(recordsRun);
        }
        assertThat(retries.sweep()).isZero();
        assertThat(materials.versions.get(uploaded.versionId()).indexRecipe()).isNull();

        // Matrix row "Records run failed for good, then a backend start": the reconcile under the same recipe cuts
        // only the records runs again; the passages row, its points and the notices stay as they are.
        stateRecipeWithoutClaim(recipe);
        List<IndexChangeRow> restarted = indexChanges(uploaded.versionId());
        assertThat(restarted).hasSize(2);
        assertThat(restarted.get(0)).isEqualTo(passagesDone);
        IndexChangeRow fresh = restarted.get(1);
        assertThat(fresh.jobId()).isNotEqualTo(recordsRun.jobId());
        assertThat(fresh).extracting(IndexChangeRow::records, IndexChangeRow::firstOrdinal, IndexChangeRow::lastOrdinal,
                IndexChangeRow::recipe, IndexChangeRow::retries).containsExactly(true, 1, 2, null, 0);
        assertThat(jobs.row(fresh.jobId()).state()).isIn("waiting", "offered");
        assertThat(materials.versions.get(uploaded.versionId()).indexRecipe()).isNull();
        assertThat(OwnerContext.callAs(gm.id(), () -> scopeReads.indexing(version))).isEmpty();
        assertThat(OwnerContext.callAs(gm.id(), () -> scopeReads.failed(version))).isEmpty();
        assertThat(OwnerContext.callAs(gm.id(), () -> scopeReads.pendingPassages(version))).isEmpty();
        assertThat(logged.list).filteredOn(event -> "index.records_restarted".equals(event.getFormattedMessage())
                        && event.getKeyValuePairs().toString().contains(uploaded.versionId().toString()))
                .singleElement().satisfies(event -> assertThat(event.getKeyValuePairs().toString())
                        .contains("recordJobs=\"1\"").contains("replaced=\"1\"").doesNotContain("Magia"));
        // The recipe is recorded once the new records run is done. The reconcile may have given other tests' versions
        // new sets too: none of them takes the lane from this run.
        jobs.rows.replaceAll((id, row) -> !id.equals(fresh.jobId()) && Set.of("waiting", "offered", "running")
                .contains(row.state()) ? row.released("cancelled", null, row.updatedAt()) : row);
        sweep.sweep();
        assertThat(jobs.row(fresh.jobId()).state()).isEqualTo("offered");
        JsonNode claim = claim(fresh.jobId());
        assertThat(new String(input(fresh.jobId(), claim, "records").body(), StandardCharsets.UTF_8).lines())
                .hasSize(4);
        report(fresh, claim, "{\"indexRecipe\":\"" + recipe + "\"}");
        assertThat(materials.versions.get(uploaded.versionId()).indexRecipe()).isEqualTo(recipe);

        // Matrix row "New recipe stated": the passages are at the old recipe, so the whole set is created again.
        stateRecipeWithoutClaim("r" + UUID.randomUUID().toString().substring(0, 8));
        List<IndexChangeRow> renewed = indexChanges(uploaded.versionId());
        assertThat(renewed).extracting(IndexChangeRow::records, IndexChangeRow::firstOrdinal,
                IndexChangeRow::lastOrdinal, IndexChangeRow::recipe).containsExactly(tuple(false, 0, 2, null),
                tuple(true, 1, 2, null));
        assertThat(renewed.get(0).jobId()).isNotEqualTo(passagesDone.jobId());
        assertThat(renewed.get(1).jobId()).isNotEqualTo(fresh.jobId());
        assertThat(materials.versions.get(uploaded.versionId()).indexRecipe()).isNull();
        endEveryUnendedJob();
    }

    @Test
    void aReconcileIndexesTheWholeSetAgainWhenOnePassagesRunAmongSeveralDoesNotReportTheRecipe() throws Exception {
        Gm gm = signUp();
        endEveryUnendedJob();
        String recipe = "r" + UUID.randomUUID().toString().substring(0, 8);
        Uploaded uploaded = reviewedWithPassages(gm, 401);
        storeRecords(gm, uploaded, 4, 2);
        accept(gm, uploaded);
        List<IndexChangeRow> changes = indexChanges(uploaded.versionId());
        assertThat(changes).extracting(IndexChangeRow::records, IndexChangeRow::firstOrdinal)
                .containsExactly(tuple(false, 0), tuple(false, 200), tuple(false, 400), tuple(true, 1));
        // Passages runs 0 and 2 report the recipe; run 1 fails, and so does each of its 3 retries. (The ingestion lane
        // offers one job at a time, in order; the records run is ended so that the retries are offered.)
        report(changes.get(0), claim(changes.get(0).jobId()), "{\"indexRecipe\":\"" + recipe + "\"}");
        IndexChangeRow failing = changes.get(1);
        fail(failing);
        report(changes.get(2), claim(changes.get(2).jobId()), "{\"indexRecipe\":\"" + recipe + "\"}");
        endEveryUnendedJob();
        for (int retry = 1; retry <= IndexChangeRow.MAX_RETRIES; retry++) {
            onlyTheseFailedRunsToRetry(gm);
            assertThat(retries.sweep()).isEqualTo(1);
            failing = indexChanges(uploaded.versionId()).get(1);
            fail(failing);
        }
        assertThat(retries.sweep()).isZero();
        List<IndexChangeRow> before = indexChanges(uploaded.versionId());

        stateRecipeWithoutClaim(recipe);

        // Not every passages run reports the recipe: the whole set is created again, passages and records runs alike.
        List<IndexChangeRow> after = indexChanges(uploaded.versionId());
        assertThat(after).extracting(IndexChangeRow::records, IndexChangeRow::firstOrdinal, IndexChangeRow::recipe,
                IndexChangeRow::retries).containsExactly(tuple(false, 0, null, 0), tuple(false, 200, null, 0),
                tuple(false, 400, null, 0), tuple(true, 1, null, 0));
        assertThat(after).extracting(IndexChangeRow::jobId).doesNotContainAnyElementsOf(
                before.stream().map(IndexChangeRow::jobId).toList());
        assertThat(logged.list).noneMatch(event -> "index.records_restarted".equals(event.getFormattedMessage())
                && event.getKeyValuePairs().toString().contains(uploaded.versionId().toString()));
        endEveryUnendedJob();
    }

    @Test
    void aReconcileWhosePassagesRunsReportTheRecipeAndThatHasNoRecordToCutRecordsTheRecipe() throws Exception {
        Gm gm = signUp();
        endEveryUnendedJob();
        String recipe = "r" + UUID.randomUUID().toString().substring(0, 8);
        Uploaded uploaded = reviewedWithPassages(gm, 3);
        accept(gm, uploaded);
        IndexChangeRow passagesRun = indexChanges(uploaded.versionId()).getFirst();
        report(passagesRun, claim(passagesRun.jobId()), "{\"indexRecipe\":\"" + recipe + "\"}");
        IndexChangeRow passagesDone = indexChanges(uploaded.versionId()).getFirst();
        // Every run of the set reports the recipe, yet the version holds none (as no route leaves it today).
        OwnerContext.runAs(gm.id(), () -> new TransactionTemplate(transactions).executeWithoutResult(status ->
                materials.recordIndexRecipe(uploaded.versionId(), null)));

        stateRecipeWithoutClaim(recipe);

        // Nothing is indexed again: the set is complete under the recipe, which the version records.
        assertThat(indexChanges(uploaded.versionId())).containsExactly(passagesDone);
        assertThat(materials.versions.get(uploaded.versionId()).indexRecipe()).isEqualTo(recipe);
        endEveryUnendedJob();
    }

    @Test
    void discardingAVersionCancelsItsRecordsRunsWithItsPassagesRuns() throws Exception {
        Gm gm = signUp();
        endEveryUnendedJob();
        Uploaded uploaded = reviewedWithPassages(gm, 3);
        storeRecords(gm, uploaded, 2, 1);
        // A version under review has no index change: a records run is recorded here, as a removed ready version may
        // still have one.
        UUID change = OwnerContext.callAs(gm.id(), () -> new TransactionTemplate(transactions).execute(status ->
                jobService.create("index.change", job -> index.insertChange(new IndexChangeRow(job.id(), gm.id(),
                        uploaded.versionId(), 1, 2, null, 0, true))).id()));

        // Matrix row "Remove / discard": the run is cancelled, and the removal (by owner and source) takes its points.
        assertThat(act(gm, uploaded, "discard").statusCode()).isEqualTo(200);

        assertThat(jobs.row(change).state()).isEqualTo("cancelled");
        assertThat(index.removals.values()).anyMatch(row -> row.versionId().equals(uploaded.versionId()));
        endEveryUnendedJob();
    }

    /**
     * Stores {@code count} spell records of the version, {@code perPage} a page from page 1, through the port as a
     * records step would: record i is "Magia i" with one field, read from the version's first passage.
     */
    private List<ExtractedRecords.Extracted> storeRecords(Gm gm, Uploaded uploaded, int count, int perPage) {
        UUID passageId = passages(uploaded.versionId()).getFirst().id();
        List<ExtractedRecords.Extracted> found = IntStream.range(0, count).mapToObj(i ->
                new ExtractedRecords.Extracted("spell", "Magia " + i, List.of(new ExtractedRecords.Field("Componente",
                        "V" + i)), List.of(passageId), 1 + i / perPage)).toList();
        int lastPage = 1 + (count - 1) / perPage;
        OwnerContext.callAs(gm.id(), () -> new TransactionTemplate(transactions).execute(status ->
                extracted.replaceRange(uploaded.versionId(), 1, lastPage, found)));
        assertThat(recordsOf(uploaded.versionId())).hasSize(count);
        return found;
    }

    // --- owners

    @Test
    void anotherOwnersStepsAndFilesAreNeverSeen() throws Exception {
        Gm a = signUp();
        Gm b = signUp();
        Uploaded uploaded = upload(a, pdf(MIB), "Segredo.pdf", null);
        JsonNode claim = claim(uploaded.jobId());
        UUID original = output(uploaded.jobId(), claim, pdf(4000));
        outcome(uploaded.jobId(), claim, "{\"outcome\":\"done\",\"result\":{\"pipelineVersion\":\"1\",\"pageTotal\":1,"
                + "\"original\":{\"fileId\":\"" + original + "\"}}}");

        OwnerContext.runAs(b.id(), () -> {
            assertThat(materials.findStepByJob(uploaded.jobId())).isEmpty();
            assertThat(materials.countSteps(uploaded.versionId())).isZero();
            assertThat(materials.versionFiles(uploaded.versionId())).isEmpty();
        });
        OwnerContext.runAs(a.id(), () -> {
            assertThat(materials.findStepByJob(uploaded.jobId())).isPresent();
            assertThat(materials.versionFiles(uploaded.versionId())).hasSize(1);
        });
        HttpResponse<String> theirs = get(b, "/api/v1/materials/" + uploaded.materialId());
        assertThat(theirs.statusCode()).isEqualTo(404);
        assertThat(theirs.body()).doesNotContain("pages").doesNotContain(uploaded.materialId());
    }

    // --- Story 1.16 helpers

    /** A clean step's report: the original and its batches of 20 pages, and one triage step per batch. */
    record Cleaned(UUID original, int originalSize, List<UUID> batches) {
    }

    private Cleaned clean(Uploaded uploaded, int total, String pipeline) throws Exception {
        return cleanReport(uploaded.jobId(), claim(uploaded.jobId()), total, pipeline);
    }

    private Cleaned cleanReport(UUID jobId, JsonNode claim, int total, String pipeline) throws Exception {
        return cleanReport(jobId, claim, total, pipeline, false);
    }

    /** {@link #cleanReport(UUID, JsonNode, int, String)}, with the held passages step last when {@code passages}. */
    private Cleaned cleanReport(UUID jobId, JsonNode claim, int total, String pipeline, boolean passages)
            throws Exception {
        byte[] cleaned = pdf(4000 + total);
        UUID original = output(jobId, claim, cleaned);
        List<UUID> batches = new ArrayList<>();
        StringBuilder batchJson = new StringBuilder();
        StringBuilder next = new StringBuilder();
        for (int first = 1; first <= total; first += 20) {
            int last = Math.min(total, first + 19);
            UUID batch = output(jobId, claim, pdf(3000));
            batches.add(batch);
            String comma = first == 1 ? "" : ",";
            batchJson.append(comma).append("{\"fileId\":\"").append(batch).append("\",\"firstPage\":").append(first)
                    .append(",\"lastPage\":").append(last).append('}');
            next.append(comma).append("{\"stage\":\"triage\",\"firstPage\":").append(first).append(",\"lastPage\":")
                    .append(last).append(",\"input\":\"").append(batch).append("\"}");
        }
        if (passages) {
            next.append(',').append(passagesStep(total));
        }
        HttpResponse<String> reported = outcome(jobId, claim, "{\"outcome\":\"done\",\"result\":{\"pipelineVersion\":\""
                + pipeline + "\",\"pageTotal\":" + total + ",\"original\":{\"fileId\":\"" + original + "\"},"
                + "\"batches\":[" + batchJson + "],\"next\":[" + next + "]}}");
        assertThat(reported.statusCode()).as(reported.body()).isEqualTo(204);
        return new Cleaned(original, cleaned.length, batches);
    }

    /**
     * A triage report: every page of the run a text page but {@code images}, a layout step per run of text pages, then
     * an OCR step per run of at most 10 image pages.
     */
    private static String triage(StepRow step, int first, int last, List<Integer> images) {
        StringBuilder layers = new StringBuilder();
        StringBuilder next = new StringBuilder();
        StringBuilder ocrSteps = new StringBuilder();
        int start = first;
        for (int page = first; page <= last + 1; page++) {
            boolean boundary = page > last || images.contains(page) != images.contains(start);
            if (!boundary) {
                continue;
            }
            boolean image = images.contains(start);
            layers.append(layers.isEmpty() ? "" : ",").append(range(start, page - 1, "layer", image ? "image" : "text"));
            if (!image) {
                next.append(next.isEmpty() ? "" : ",").append(nextStep(step, "layout", start, page - 1));
            }
            for (int ocr = start; image && ocr < page; ocr += 10) {
                ocrSteps.append(ocrSteps.isEmpty() ? "" : ",").append(nextStep(step, "ocr", ocr,
                        Math.min(ocr + 9, page - 1)));
            }
            start = page;
        }
        next.append(next.isEmpty() || ocrSteps.isEmpty() ? "" : ",").append(ocrSteps);
        return "{\"pipelineVersion\":\"2\",\"layers\":[" + layers + "],\"next\":[" + next + "]}";
    }

    private static String nextStep(StepRow step, String stage, int first, int last) {
        return "{\"stage\":\"" + stage + "\",\"firstPage\":" + first + ",\"lastPage\":" + last + ",\"input\":\""
                + step.inputFileId() + "\"}";
    }

    /** A layout report: every page read directly but {@code unreadable}, one text file per run of read pages. */
    private String layout(StepRow step, JsonNode claim, int first, int last, List<Integer> unreadable) throws Exception {
        return read(step, claim, first, last, unreadable, "read_directly");
    }

    /** An OCR report: every page read by OCR but {@code unreadable}, one text file per run of read pages. */
    private String ocr(StepRow step, JsonNode claim, int first, int last, List<Integer> unreadable) throws Exception {
        return read(step, claim, first, last, unreadable, "read_by_ocr");
    }

    private String read(StepRow step, JsonNode claim, int first, int last, List<Integer> unreadable, String outcome)
            throws Exception {
        StringBuilder pages = new StringBuilder();
        StringBuilder texts = new StringBuilder();
        int start = first;
        for (int page = first; page <= last + 1; page++) {
            boolean boundary = page > last || unreadable.contains(page) != unreadable.contains(start);
            if (!boundary) {
                continue;
            }
            boolean lost = unreadable.contains(start);
            pages.append(pages.isEmpty() ? "" : ",").append(range(start, page - 1, "outcome",
                    lost ? "unreadable" : outcome));
            if (!lost) {
                UUID text = output(step.jobId(), claim, "{\"pages\":[]}".getBytes(StandardCharsets.UTF_8));
                texts.append(texts.isEmpty() ? "" : ",").append("{\"fileId\":\"").append(text)
                        .append("\",\"firstPage\":").append(start).append(",\"lastPage\":").append(page - 1).append('}');
            }
            start = page;
        }
        return "{\"pipelineVersion\":\"2\",\"pages\":[" + pages + "],\"texts\":[" + texts + "],\"next\":[]}";
    }

    private static String range(int first, int last, String field, String value) {
        return "{\"firstPage\":" + first + ",\"lastPage\":" + last + ",\"" + field + "\":\"" + value + "\"}";
    }

    private void report(StepRow step, JsonNode claim, String result) throws Exception {
        HttpResponse<String> reported = outcome(step.jobId(), claim, "{\"outcome\":\"done\",\"result\":" + result + "}");
        assertThat(reported.statusCode()).as(reported.body()).isEqualTo(204);
    }

    /** The version's one step whose job is offered: one ingestion job at a time. */
    private StepRow offeredStep(UUID versionId) {
        return offeredStep(List.of(versionId));
    }

    /** The one step of these versions whose job is offered. */
    private StepRow offeredStep(List<UUID> versionIds) {
        return versionIds.stream().flatMap(versionId -> steps(versionId).stream())
                .filter(step -> step.jobId() != null && jobs.row(step.jobId()).state().equals("offered"))
                .reduce((first, second) -> {
                    throw new AssertionError("two offered steps");
                }).orElseThrow(() -> new AssertionError("no offered step"));
    }

    private VersionFileRow batchOf(Gm gm, Uploaded uploaded, UUID fileId) {
        return OwnerContext.callAs(gm.id(), () -> materials.versionFiles(uploaded.versionId())).stream()
                .filter(file -> file.fileId().equals(fileId)).findFirst().orElseThrow();
    }

    private List<PageRangeRow> layers(UUID versionId) {
        return materials.layers.values().stream().filter(row -> row.versionId().equals(versionId))
                .sorted(Comparator.comparing(PageRangeRow::firstPage)).toList();
    }

    private List<PageRangeRow> outcomes(UUID versionId) {
        return materials.outcomes.values().stream().filter(row -> row.versionId().equals(versionId))
                .sorted(Comparator.comparing(PageRangeRow::firstPage)).toList();
    }

    // --- image sets (Story 1.21)

    @Test
    void anOrderedSetStartsOnlyOnceEveryImageIsCompleteAndItsStepReadsTheImagesInTheirOrder() throws Exception {
        Gm gm = signUp();
        List<byte[]> images = List.of(heic(70_000), jpeg(5 * MIB + 9), png(40_000));
        SetMade set = createSet(gm, "Ficha", images, List.of("foto-3.heic", "foto-1.jpg", "foto-2.png"));
        assertThat(materials.versions.get(set.versionId()).state()).isEqualTo("uploading");
        assertThat(set.uploadIds()).hasSize(3);

        // Two of three complete, in another order than theirs: no step yet, the version still uploading.
        assertThat(sendImage(gm, set.uploadIds().get(2), images.get(2)).statusCode()).isEqualTo(201);
        HttpResponse<String> second = sendImage(gm, set.uploadIds().get(0), images.get(0));
        assertThat(second.statusCode()).as(second.body()).isEqualTo(201);
        assertThat(json(second).path("state").asString()).isEqualTo("uploading");
        assertThat(steps(set.versionId())).isEmpty();
        assertThat(materials.versions.get(set.versionId()).state()).isEqualTo("uploading");
        JsonNode listed = json(get(gm, "/api/v1/materials/" + set.materialId()));
        assertThat(listed.path("state").asString()).isEqualTo("uploading");
        assertThat(listed.path("name").asString()).isEqualTo("Ficha");
        assertThat(listed.has("upload")).isFalse();
        assertThat(listed.path("imageSet").path("id").asString()).isEqualTo(set.versionId().toString());
        JsonNode members = listed.path("imageSet").path("images");
        assertThat(members).hasSize(3);
        assertThat(members.get(0).path("state").asString()).isEqualTo("complete");
        assertThat(members.get(0).has("name")).isFalse();
        assertThat(members.get(1).path("state").asString()).isEqualTo("open");
        assertThat(members.get(1).path("name").asString()).isEqualTo("foto-1.jpg");
        assertThat(members.get(1).path("uploadId").asString()).isEqualTo(set.uploadIds().get(1).toString());
        assertThat(members.get(1).path("length").asLong()).isEqualTo(images.get(1).length);
        assertThat(members.get(2).path("position").asInt()).isEqualTo(3);
        // The names are stored only encrypted, bound to their upload rows.
        UploadRow stored = uploads.row(set.uploadIds().get(1));
        assertThat(new String(stored.name(), StandardCharsets.ISO_8859_1)).doesNotContain("foto");
        assertThat(vault.decryptText(new Binding("upload", "name", stored.id(), gm.id()), stored.name()))
                .isEqualTo("foto-1.jpg");

        // The last one starts the set: one images step that reads every image in the confirmed order.
        HttpResponse<String> last = sendImage(gm, set.uploadIds().get(1), images.get(1));
        assertThat(last.statusCode()).as(last.body()).isEqualTo(201);
        assertThat(json(last).path("state").asString()).isEqualTo("waiting");
        VersionRow version = materials.versions.get(set.versionId());
        assertThat(version.format()).isEqualTo("images");
        assertThat(version.sizeBytes()).isEqualTo(images.stream().mapToLong(image -> image.length).sum());
        StepRow step = steps(set.versionId()).getFirst();
        assertThat(steps(set.versionId())).hasSize(1);
        assertThat(step.stage()).isEqualTo("images");
        assertThat(step.inputFileId()).isEqualTo(set.uploadIds().getFirst());
        assertThat(json(get(gm, "/api/v1/materials/" + set.materialId())).has("imageSet")).isFalse();
        JsonNode claim = claim(step.jobId());
        assertThat(claim.path("input").path("input").asString()).isEqualTo("images");
        assertThat(claim.path("input").path("inputs")).extracting(item -> item.path("name").asString(),
                        item -> item.path("format").asString())
                .containsExactly(tuple("image-" + set.uploadIds().get(0), "heic"),
                        tuple("image-" + set.uploadIds().get(1), "jpeg"),
                        tuple("image-" + set.uploadIds().get(2), "png"));
        for (int index = 0; index < 3; index++) {
            HttpResponse<byte[]> read = input(step.jobId(), claim, "image-" + set.uploadIds().get(index));
            assertThat(read.statusCode()).isEqualTo(200);
            assertThat(read.body()).isEqualTo(images.get(index));
        }
        assertThat(input(step.jobId(), claim, "source").statusCode()).isEqualTo(404);
        assertThat(input(step.jobId(), claim, "image-" + UUID.randomUUID()).statusCode()).isEqualTo(404);

        // Its report, as the worker sends it: the assembled PDF is the original, triage over the batch, the held
        // passages step; every image's raw upload goes.
        Images assembled = imagesReport(step.jobId(), claim, 3);
        assertThat(OwnerContext.callAs(gm.id(), () -> materials.versionFiles(set.versionId())))
                .extracting(VersionFileRow::role).containsExactly("original", "batch");
        assertThat(outcomes(set.versionId())).isEmpty();
        assertThat(set.uploadIds()).allSatisfy(id -> {
            assertThat(uploads.rows).doesNotContainKey(id);
            assertThat(files.fileExists(gm.id(), id)).isFalse();
        });
        assertThat(steps(set.versionId())).filteredOn(found -> found.stage().equals("triage"))
                .extracting(StepRow::firstPage, StepRow::lastPage, StepRow::inputFileId)
                .containsExactly(tuple(1, 3, assembled.batch()));
        assertThat(steps(set.versionId())).filteredOn(StepRow::held).singleElement()
                .satisfies(held -> assertThat(held.stage()).isEqualTo("passages"));
        assertThat(materials.versions.get(set.versionId()).pageTotal()).isEqualTo(3);
    }

    @Test
    void twoImagesSentApartAreTwoSetsOfOneEachAMaterialOfOnePage() throws Exception {
        Gm gm = signUp();
        SetMade first = createSet(gm, "frente.jpg", List.of(jpeg(9000)), List.of("frente.jpg"));
        SetMade second = createSet(gm, "verso.png", List.of(png(9000)), List.of("verso.png"));
        assertThat(first.materialId()).isNotEqualTo(second.materialId());
        assertThat(json(sendImage(gm, first.uploadIds().getFirst(), jpeg(9000))).path("state").asString())
                .isEqualTo("waiting");
        StepRow step = steps(first.versionId()).getFirst();
        jobs.rows.computeIfPresent(step.jobId(), (id, row) -> row.released("cancelled", null, row.updatedAt()));
        assertThat(json(sendImage(gm, second.uploadIds().getFirst(), png(9000))).path("state").asString())
                .isEqualTo("waiting");
        assertThat(steps(second.versionId())).singleElement().extracting(StepRow::stage).isEqualTo("images");
        assertThat(materials.materials.values()).filteredOn(row -> row.ownerId().equals(gm.id())).hasSize(2);
    }

    @Test
    void anImageThatFailsItsWholeFileCheckFailsAloneAndIsReplacedAtItsPlace() throws Exception {
        Gm gm = signUp();
        List<byte[]> images = List.of(jpeg(9000), png(9000), jpeg(12_000));
        SetMade set = createSet(gm, "Ficha", images, List.of("a.jpg", "b.png", "c.jpg"));
        assertThat(sendImage(gm, set.uploadIds().get(0), images.get(0)).statusCode()).isEqualTo(201);
        // The second image's whole-file hash does not match.
        UUID failed = set.uploadIds().get(1);
        sendParts(gm, failed, images.get(1));
        HttpResponse<String> mismatch = completeImage(gm, failed, png(9001));
        assertThat(mismatch.statusCode()).isEqualTo(422);
        assertThat(json(mismatch).path("code").asString()).isEqualTo("upload.file_checksum_mismatch");
        assertThat(uploads.row(failed).state()).isEqualTo("failed");
        assertThat(uploads.row(failed).failureCode()).isEqualTo("upload.file_checksum_mismatch");
        assertThat(files.fileExists(gm.id(), failed)).isFalse();
        assertThat(files.fileExists(gm.id(), set.uploadIds().get(0))).isTrue();
        assertThat(sendImage(gm, set.uploadIds().get(2), images.get(2)).statusCode()).isEqualTo(201);
        // The other images are kept, the version waits, and no step exists.
        assertThat(materials.versions.get(set.versionId()).state()).isEqualTo("uploading");
        assertThat(steps(set.versionId())).isEmpty();
        JsonNode member = json(get(gm, "/api/v1/materials/" + set.materialId())).path("imageSet").path("images").get(1);
        assertThat(member.path("state").asString()).isEqualTo("failed");
        assertThat(member.path("failure").asString()).isEqualTo("upload.file_checksum_mismatch");
        assertThat(member.path("name").asString()).isEqualTo("b.png");
        // A failed image is gone for the tus routes.
        assertThat(send("HEAD", "/api/v1/uploads/" + failed, null, session(gm), "Tus-Resumable", TUS).statusCode())
                .isEqualTo(404);

        // Replaced: a new upload at place 2, checked again; once complete, the set starts.
        byte[] replacement = png(10_000);
        HttpResponse<String> replaced = setRequest(gm, "POST", "/api/v1/image-sets/" + set.versionId() + "/images/2",
                "{\"name\":\"b2.png\",\"length\":" + replacement.length + "}");
        assertThat(replaced.statusCode()).as(replaced.body()).isEqualTo(201);
        assertThat(json(replaced).path("position").asInt()).isEqualTo(2);
        UUID again = UUID.fromString(json(replaced).path("uploadId").asString());
        assertThat(uploads.rows).doesNotContainKey(failed);
        assertThat(uploads.row(again).position()).isEqualTo(2);
        // The new file is checked again: a mismatch fails it alone once more.
        sendParts(gm, again, replacement);
        assertThat(completeImage(gm, again, new byte[] {1}).statusCode()).isEqualTo(422);
        assertThat(steps(set.versionId())).isEmpty();
        HttpResponse<String> third = setRequest(gm, "POST", "/api/v1/image-sets/" + set.versionId() + "/images/2",
                "{\"name\":\"b3.png\",\"length\":" + replacement.length + "}");
        UUID last = UUID.fromString(json(third).path("uploadId").asString());
        assertThat(json(sendImage(gm, last, replacement)).path("state").asString()).isEqualTo("waiting");
        JsonNode claim = claim(steps(set.versionId()).getFirst().jobId());
        assertThat(claim.path("input").path("inputs")).extracting(item -> item.path("name").asString())
                .containsExactly("image-" + set.uploadIds().get(0), "image-" + last, "image-" + set.uploadIds().get(2));
        // A place whose image has not failed is neither replaced nor left out.
        SetMade other = createSet(gm, "Outra", List.of(jpeg(9000)), List.of("x.jpg"));
        Gm allowlisted = allowlist(signUp());
        assertReplaceOverTwoGibibytesIsRefused(allowlisted);
        refused(setRequest(gm, "POST", "/api/v1/image-sets/" + other.versionId() + "/images/1",
                "{\"name\":\"y.jpg\",\"length\":9000}"), "upload.image_not_failed");
        refused(setRequest(gm, "DELETE", "/api/v1/image-sets/" + other.versionId() + "/images/1", null),
                "upload.image_not_failed");
        assertThat(setRequest(gm, "DELETE", "/api/v1/image-sets/" + other.versionId() + "/images/2", null)
                .statusCode()).isEqualTo(404);
    }

    @Test
    void anImageWhoseFirstBytesAreNotAnImageFailsAloneWithItsReasonAndLeavesNoPiece() throws Exception {
        Gm gm = signUp();
        SetMade set = createSet(gm, "Ficha", List.of(jpeg(9000), pdf(9000), pdf(9000)),
                List.of("a.jpg", "b.jpg", "c.jpg"));
        UUID refused = set.uploadIds().get(1);
        HttpResponse<String> part = patch(gm, refused, 0, pdf(9000));
        assertThat(part.statusCode()).isEqualTo(415);
        assertThat(json(part).path("code").asString()).isEqualTo("upload.format_refused");
        assertThat(json(part).path("params").path("accepted")).extracting(JsonNode::asString)
                .containsExactly("jpeg", "png", "webp", "tiff", "bmp", "heic");
        assertThat(uploads.row(refused).state()).isEqualTo("failed");
        assertThat(uploads.row(refused).failureCode()).isEqualTo("upload.format_refused");
        // Story 9.8: two photos of the set rejected are one event.
        assertThat(patch(gm, set.uploadIds().get(2), 0, pdf(9000)).statusCode()).isEqualTo(415);
        assertThat(rejected(gm)).isEqualTo(1);
        assertThat(uploads.row(refused).offset()).isZero();
        assertThat(files.fileExists(gm.id(), refused)).isFalse();
        assertThat(materials.versions.get(set.versionId()).state()).isEqualTo("uploading");
        assertThat(sendImage(gm, set.uploadIds().getFirst(), jpeg(9000)).statusCode()).isEqualTo(201);
        assertThat(steps(set.versionId())).isEmpty();
        JsonNode member = json(get(gm, "/api/v1/materials/" + set.materialId())).path("imageSet").path("images").get(1);
        assertThat(member.path("failure").asString()).isEqualTo("upload.format_refused");
    }

    @Test
    void continuingWithoutAFailedImageRenumbersThePagesAndStartsAndTheLastOneLeftOutDiscardsTheVersion()
            throws Exception {
        Gm gm = signUp();
        List<byte[]> images = List.of(jpeg(9000), png(9000), jpeg(12_000));
        SetMade set = createSet(gm, "Ficha", images, List.of("a.jpg", "b.png", "c.jpg"));
        sendImage(gm, set.uploadIds().get(0), images.get(0));
        sendImage(gm, set.uploadIds().get(2), images.get(2));
        sendParts(gm, set.uploadIds().get(1), images.get(1));
        assertThat(completeImage(gm, set.uploadIds().get(1), new byte[] {1}).statusCode()).isEqualTo(422);

        HttpResponse<String> dropped = setRequest(gm, "DELETE", "/api/v1/image-sets/" + set.versionId() + "/images/2",
                null);
        assertThat(dropped.statusCode()).as(dropped.body()).isEqualTo(200);
        assertThat(json(dropped).path("state").asString()).isEqualTo("waiting");
        assertThat(json(dropped).path("materialId").asString()).isEqualTo(set.materialId());
        assertThat(uploads.rows).doesNotContainKey(set.uploadIds().get(1));
        assertThat(uploads.row(set.uploadIds().get(2)).position()).isEqualTo(2);
        JsonNode claim = claim(steps(set.versionId()).getFirst().jobId());
        assertThat(claim.path("input").path("inputs")).extracting(item -> item.path("name").asString())
                .containsExactly("image-" + set.uploadIds().get(0), "image-" + set.uploadIds().get(2));
        assertThat(materials.versions.get(set.versionId()).sizeBytes()).isEqualTo(images.get(0).length
                + images.get(2).length);

        // A set of one whose image failed: leaving it out discards the version.
        SetMade alone = createSet(gm, "Só", List.of(jpeg(9000)), List.of("s.jpg"));
        assertThat(patch(gm, alone.uploadIds().getFirst(), 0, pdf(9000)).statusCode()).isEqualTo(415);
        HttpResponse<String> discarded = setRequest(gm, "DELETE",
                "/api/v1/image-sets/" + alone.versionId() + "/images/1", null);
        assertThat(json(discarded).path("state").asString()).isEqualTo("discarded");
        assertThat(uploads.rows.values()).noneMatch(row -> row.versionId().equals(alone.versionId()));
        assertThat(steps(alone.versionId())).isEmpty();
        assertThat(setRequest(gm, "DELETE", "/api/v1/image-sets/" + alone.versionId() + "/images/1", null)
                .statusCode()).isEqualTo(404);
    }

    @Test
    void anImageLeftOpenPastItsSixHoursFailsAloneAndASetNobodyCanFinishIsDiscardedWithItsCompleteImages()
            throws Exception {
        Gm gm = signUp();
        SetMade set = createSet(gm, "Ficha", List.of(jpeg(9000), png(9000), jpeg(9000)),
                List.of("a.jpg", "b.png", "c.jpg"));
        UUID complete = set.uploadIds().getFirst();
        sendImage(gm, complete, jpeg(9000));
        UUID open = set.uploadIds().get(1);
        patch(gm, open, 0, png(9000));
        assertThat(files.fileExists(gm.id(), open)).isTrue();
        Instant past = Instant.now().minusSeconds(60);
        uploads.change(open, row -> expiring(row, past));
        uploadSweep.sweep();
        assertThat(uploads.row(open).state()).isEqualTo("failed");
        assertThat(uploads.row(open).failureCode()).isEqualTo("upload.expired");
        assertThat(files.fileExists(gm.id(), open)).isFalse();
        // The third image is still open within its own six hours: the set waits.
        assertThat(materials.versions.get(set.versionId()).state()).isEqualTo("uploading");
        assertThat(uploads.row(complete).state()).isEqualTo("complete");

        // The tab was closed: the third image expires too. No image is open and every failed one has expired, so
        // the set goes, its complete image included, rows and pieces.
        uploads.change(set.uploadIds().get(2), row -> expiring(row, past));
        uploadSweep.sweep();
        assertThat(materials.versions.get(set.versionId()).state()).isEqualTo("discarded");
        assertThat(uploads.rows.values()).noneMatch(row -> row.versionId().equals(set.versionId()));
        assertThat(set.uploadIds()).allSatisfy(id -> assertThat(files.fileExists(gm.id(), id)).isFalse());
        assertThat(steps(set.versionId())).isEmpty();

        // Every image failed and expired: nobody can finish the set any more.
        SetMade lost = createSet(gm, "Perdida", List.of(jpeg(9000), png(9000)), List.of("a.jpg", "b.png"));
        assertThat(patch(gm, lost.uploadIds().get(0), 0, pdf(9000)).statusCode()).isEqualTo(415);
        uploads.change(lost.uploadIds().get(1), row -> expiring(row, past));
        uploadSweep.sweep();
        // The refused image's own six hours have not passed: the GM can still replace it.
        assertThat(materials.versions.get(lost.versionId()).state()).isEqualTo("uploading");
        uploads.change(lost.uploadIds().get(0), row -> expiring(row, past));
        uploadSweep.sweep();
        assertThat(materials.versions.get(lost.versionId()).state()).isEqualTo("discarded");
        assertThat(uploads.rows.values()).noneMatch(row -> row.versionId().equals(lost.versionId()));
    }

    @Test
    void aSetOfMoreThan500ImagesOrMoreThanTwoGibibytesIsRefusedAndNothingIsStored() throws Exception {
        Gm gm = signUp();
        String many = IntStream.rangeClosed(1, 501).mapToObj(index -> "{\"name\":\"f" + index
                + ".jpg\",\"length\":10}").reduce((first, second) -> first + "," + second).orElseThrow();
        HttpResponse<String> tooMany = setRequest(gm, "POST", "/api/v1/image-sets",
                "{\"name\":\"Muitas\",\"images\":[" + many + "]}");
        assertThat(tooMany.statusCode()).isEqualTo(413);
        assertThat(json(tooMany).path("code").asString()).isEqualTo("upload.set_too_large");
        assertThat(json(tooMany).path("params").path("maxImages").asInt()).isEqualTo(500);
        assertThat(json(tooMany).path("params").path("maxBytes").asLong()).isEqualTo(2147483648L);
        HttpResponse<String> tooBig = setRequest(gm, "POST", "/api/v1/image-sets",
                "{\"name\":\"Grandes\",\"images\":[{\"name\":\"a.jpg\",\"length\":2147483000},"
                        + "{\"name\":\"b.jpg\",\"length\":1000}]}");
        assertThat(tooBig.statusCode()).isEqualTo(413);
        assertThat(json(tooBig).path("code").asString()).isEqualTo("upload.set_too_large");
        String exactly = IntStream.rangeClosed(1, 500).mapToObj(index -> "{\"name\":\"f" + index
                + ".jpg\",\"length\":10}").reduce((first, second) -> first + "," + second).orElseThrow();
        assertThat(materials.materials.values()).noneMatch(row -> row.ownerId().equals(gm.id()));
        assertThat(uploads.rows.values()).noneMatch(row -> row.ownerId().equals(gm.id()));
        HttpResponse<String> fits = setRequest(gm, "POST", "/api/v1/image-sets",
                "{\"name\":\"Quinhentas\",\"images\":[" + exactly + "]}");
        assertThat(fits.statusCode()).isEqualTo(201);
        assertThat(json(fits).path("images")).hasSize(500);
        // A malformed request stores nothing either.
        for (String body : List.of("{\"name\":\"Nada\",\"images\":[]}", "{\"name\":\"Nada\"}",
                "{\"name\":\"Zero\",\"images\":[{\"name\":\"a.jpg\",\"length\":0}]}")) {
            assertThat(setRequest(gm, "POST", "/api/v1/image-sets", body).statusCode()).as(body).isEqualTo(400);
        }
        for (String body : List.of("{\"name\":\" \",\"images\":[{\"name\":\"a.jpg\",\"length\":1}]}",
                "{\"name\":\"Ok\",\"images\":[{\"name\":\"\",\"length\":1}]}",
                "{\"name\":\"Ok\",\"kind\":\"poem\",\"images\":[{\"name\":\"a.jpg\",\"length\":1}]}")) {
            HttpResponse<String> invalid = setRequest(gm, "POST", "/api/v1/image-sets", body);
            assertThat(invalid.statusCode()).as(body).isEqualTo(400);
            assertThat(json(invalid).path("code").asString()).isEqualTo("upload.metadata_invalid");
        }
        assertThat(materials.materials.values()).filteredOn(row -> row.ownerId().equals(gm.id())).hasSize(1);
    }

    @Test
    void anotherOwnersSetAnswersNotFoundOnEveryRouteAndIsNeverListed() throws Exception {
        Gm gm = signUp();
        Gm other = signUp();
        SetMade set = createSet(gm, "Ficha", List.of(jpeg(9000), png(9000)), List.of("a.jpg", "b.png"));
        sendParts(gm, set.uploadIds().get(1), png(9000));
        assertThat(completeImage(gm, set.uploadIds().get(1), new byte[] {1}).statusCode()).isEqualTo(422);
        UUID image = set.uploadIds().getFirst();

        HttpResponse<String> replace = setRequest(other, "POST", "/api/v1/image-sets/" + set.versionId() + "/images/2",
                "{\"name\":\"b.png\",\"length\":9000}");
        HttpResponse<String> drop = setRequest(other, "DELETE", "/api/v1/image-sets/" + set.versionId() + "/images/2",
                null);
        HttpResponse<String> unknown = setRequest(gm, "DELETE", "/api/v1/image-sets/" + UUID.randomUUID() + "/images/2",
                null);
        HttpResponse<String> malformed = setRequest(gm, "DELETE", "/api/v1/image-sets/nope/images/2", null);
        for (HttpResponse<String> answer : List.of(replace, drop, unknown, malformed)) {
            assertThat(answer.statusCode()).isEqualTo(404);
            assertThat(json(answer).path("code").asString()).isEqualTo("request.not_found");
        }
        assertThat(patch(other, image, 0, jpeg(9000)).statusCode()).isEqualTo(404);
        assertThat(send("HEAD", "/api/v1/uploads/" + image, null, session(other), "Tus-Resumable", TUS).statusCode())
                .isEqualTo(404);
        assertThat(json(get(other, "/api/v1/materials?state=uploading")).path("items")).isEmpty();
        assertThat(get(other, "/api/v1/materials/" + set.materialId()).statusCode()).isEqualTo(404);
        // Nothing changed for its owner.
        assertThat(uploads.row(set.uploadIds().get(1)).state()).isEqualTo("failed");
        assertThat(uploads.row(image).offset()).isZero();
        assertThat(setRequest(gm, "POST", "/api/v1/image-sets", "{\"name\":\"x\",\"images\":[]}").statusCode())
                .isEqualTo(400);
        assertThat(send("POST", "/api/v1/image-sets", "{}".getBytes(StandardCharsets.UTF_8), "Content-Type",
                "application/json").statusCode()).isEqualTo(401);
    }

    @Test
    void aSetsChainRestartsFromItsAssembledOriginalAndIsRetriedFromItsImagesWithoutOne() throws Exception {
        Gm gm = signUp();
        List<byte[]> images = List.of(jpeg(9000), png(9000));
        SetMade set = createSet(gm, "Ficha", images, List.of("a.jpg", "b.png"));
        sendImage(gm, set.uploadIds().get(0), images.get(0));
        sendImage(gm, set.uploadIds().get(1), images.get(1));
        StepRow first = steps(set.versionId()).getFirst();
        // The images step fails for good before any original: the version fails, and a retry reads the images again.
        assertThat(outcome(first.jobId(), claim(first.jobId()),
                "{\"outcome\":\"failed\",\"code\":\"ingestion.step_failed\",\"retry\":false}").statusCode())
                .isEqualTo(204);
        Uploaded uploaded = new Uploaded(set.materialId(), set.versionId(), set.uploadIds().getFirst(), first.jobId());
        assertThat(actions(gm, uploaded)).containsExactly("retry", "discard");
        assertThat(act(gm, uploaded, "retry").statusCode()).isEqualTo(200);
        StepRow retried = offeredStep(set.versionId());
        assertThat(retried.stage()).isEqualTo("images");
        JsonNode claim = claim(retried.jobId());
        assertThat(claim.path("input").path("input").asString()).isEqualTo("images");
        assertThat(claim.path("input").path("inputs")).hasSize(2);
        assertThat(input(retried.jobId(), claim, "image-" + set.uploadIds().get(1)).body()).isEqualTo(images.get(1));
        Images assembled = imagesReport(retried.jobId(), claim, 2);

        // A pipeline change restarts the chain from the assembled original, through the same first stage.
        StepRow triage = offeredStep(set.versionId());
        assertThat(outcome(triage.jobId(), claim(triage.jobId()),
                "{\"outcome\":\"failed\",\"code\":\"ingestion.pipeline_changed\",\"retry\":false}")
                .statusCode()).isEqualTo(204);
        StepRow restart = offeredStep(set.versionId());
        assertThat(restart.stage()).isEqualTo("images");
        assertThat(restart.inputFileId()).isEqualTo(assembled.original());
        JsonNode restarted = claim(restart.jobId());
        assertThat(restarted.path("input").path("input").asString()).isEqualTo("source");
        assertThat(restarted.path("input").path("inputFileId").asString()).isEqualTo(assembled.original().toString());
        assertThat(restarted.path("input").has("inputs")).isFalse();
        assertThat(input(restart.jobId(), restarted, "source").statusCode()).isEqualTo(200);
        assertThat(input(restart.jobId(), restarted, "image-" + set.uploadIds().get(1)).statusCode()).isEqualTo(404);
    }

    /** A replacement whose length with the set's other images passes 2 GiB is refused, and no upload is created. */
    private void assertReplaceOverTwoGibibytesIsRefused(Gm gm) throws Exception {
        HttpResponse<String> created = setRequest(gm, "POST", "/api/v1/image-sets", "{\"name\":\"Grandes\",\"images\":["
                + "{\"name\":\"a.jpg\",\"length\":2000000000},{\"name\":\"b.jpg\",\"length\":9000}]}");
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        UUID setId = UUID.fromString(json(created).path("id").asString());
        UUID second = UUID.fromString(json(created).path("images").get(1).path("uploadId").asString());
        assertThat(patch(gm, second, 0, pdf(9000)).statusCode()).isEqualTo(415);
        long before = uploads.rows.values().stream().filter(row -> row.versionId().equals(setId)).count();
        HttpResponse<String> tooBig = setRequest(gm, "POST", "/api/v1/image-sets/" + setId + "/images/2",
                "{\"name\":\"b.jpg\",\"length\":200000000}");
        assertThat(tooBig.statusCode()).isEqualTo(413);
        assertThat(json(tooBig).path("code").asString()).isEqualTo("upload.set_too_large");
        assertThat(uploads.rows.values().stream().filter(row -> row.versionId().equals(setId)).count())
                .isEqualTo(before);
        assertThat(uploads.row(second).state()).isEqualTo("failed");
    }

    /** An image set as created: its material, version (its id) and images' uploads in order. */
    record SetMade(String materialId, UUID versionId, List<UUID> uploadIds) {
    }

    /** An images step's report: its assembled original and its one batch. */
    record Images(UUID original, UUID batch) {
    }

    private SetMade createSet(Gm gm, String name, List<byte[]> images, List<String> names) throws Exception {
        StringBuilder body = new StringBuilder("{\"name\":").append(JSON.writeValueAsString(name))
                .append(",\"kind\":\"other\",\"language\":\"detect\",\"images\":[");
        for (int index = 0; index < images.size(); index++) {
            body.append(index == 0 ? "" : ",").append("{\"name\":").append(JSON.writeValueAsString(names.get(index)))
                    .append(",\"length\":").append(images.get(index).length).append('}');
        }
        HttpResponse<String> created = setRequest(gm, "POST", "/api/v1/image-sets", body.append("]}").toString());
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        assertThat(created.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        JsonNode answer = json(created);
        List<UUID> ids = new ArrayList<>();
        for (JsonNode member : answer.path("images")) {
            assertThat(member.path("position").asInt()).isEqualTo(ids.size() + 1);
            ids.add(UUID.fromString(member.path("uploadId").asString()));
        }
        return new SetMade(answer.path("materialId").asString(), UUID.fromString(answer.path("id").asString()),
                List.copyOf(ids));
    }

    private HttpResponse<String> setRequest(Gm gm, String method, String path, String body) throws Exception {
        return send(method, path, body == null ? null : body.getBytes(StandardCharsets.UTF_8), session(gm),
                "Content-Type", "application/json");
    }

    /** Sends every part of an image, then its completion: the completion's answer. */
    private HttpResponse<String> sendImage(Gm gm, UUID uploadId, byte[] content) throws Exception {
        sendParts(gm, uploadId, content);
        return completeImage(gm, uploadId, content);
    }

    private void sendParts(Gm gm, UUID uploadId, byte[] content) throws Exception {
        for (int offset = 0; offset < content.length; offset += 4 * MIB) {
            byte[] part = java.util.Arrays.copyOfRange(content, offset, Math.min(content.length, offset + 4 * MIB));
            HttpResponse<String> patched = patch(gm, uploadId, offset, part);
            assertThat(patched.statusCode()).as(patched.body()).isEqualTo(204);
        }
    }

    private HttpResponse<String> patch(Gm gm, UUID uploadId, int offset, byte[] part) throws Exception {
        return send("PATCH", "/api/v1/uploads/" + uploadId, part, session(gm), "Tus-Resumable", TUS,
                "Content-Type", "application/offset+octet-stream", "Upload-Offset", Integer.toString(offset),
                "Upload-Checksum", "sha256 " + Base64.getEncoder().encodeToString(sha256(part)));
    }

    /** The completion of an upload whose whole file is said to be {@code content}. */
    private HttpResponse<String> completeImage(Gm gm, UUID uploadId, byte[] content) throws Exception {
        return send("POST", "/api/v1/uploads/" + uploadId + "/completion",
                ("{\"sha256\":\"" + HexFormat.of().formatHex(sha256(content)) + "\"}").getBytes(StandardCharsets.UTF_8),
                session(gm), "Tus-Resumable", TUS, "Content-Type", "application/json");
    }

    /**
     * An images step's done report over {@code total} pages in one batch, as the worker sends it: the assembled
     * original, the batch, a triage step over the batch and the held passages step.
     */
    private Images imagesReport(UUID jobId, JsonNode claim, int total) throws Exception {
        UUID original = output(jobId, claim, pdf(5000));
        UUID batch = output(jobId, claim, pdf(4000));
        HttpResponse<String> reported = outcome(jobId, claim, "{\"outcome\":\"done\",\"result\":{\"pipelineVersion\":"
                + "\"6\",\"pageTotal\":" + total + ",\"original\":{\"fileId\":\"" + original + "\"},\"batches\":[{"
                + "\"fileId\":\"" + batch + "\",\"firstPage\":1,\"lastPage\":" + total + "}],\"next\":[{\"stage\":"
                + "\"triage\",\"firstPage\":1,\"lastPage\":" + total + ",\"input\":\"" + batch + "\"},"
                + passagesStep(total) + "]}}");
        assertThat(reported.statusCode()).as(reported.body()).isEqualTo(204);
        return new Images(original, batch);
    }

    private static UploadRow expiring(UploadRow row, Instant at) {
        return new UploadRow(row.id(), row.ownerId(), row.versionId(), row.length(), row.offset(), row.pieceCount(),
                row.format(), at, row.busyToken(), row.busyUntil(), row.state(), row.createdAt(), row.updatedAt(),
                row.position(), row.name(), row.failureCode());
    }

    private static byte[] jpeg(int size) {
        byte[] content = new byte[size];
        content[0] = (byte) 0xff;
        content[1] = (byte) 0xd8;
        content[2] = (byte) 0xff;
        content[size - 1] = 7;
        return content;
    }

    private static byte[] heic(int size) {
        byte[] content = new byte[size];
        byte[] head = {0, 0, 0, 24, 'f', 't', 'y', 'p', 'h', 'e', 'i', 'c'};
        System.arraycopy(head, 0, content, 0, head.length);
        content[size - 1] = 3;
        return content;
    }

    // --- helpers

    private Uploaded upload(Gm gm, byte[] content, String name, String trace) throws Exception {
        return upload(gm, content, name, trace, "filename "
                + Base64.getEncoder().encodeToString(name.getBytes(StandardCharsets.UTF_8)));
    }

    private Uploaded upload(Gm gm, byte[] content, String name, String trace, String metadata) throws Exception {
        HttpResponse<String> created = send("POST", "/api/v1/uploads", null, session(gm), "Tus-Resumable", TUS,
                "Upload-Length", Integer.toString(content.length), "Upload-Metadata", metadata);
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        String location = created.headers().firstValue("Location").orElseThrow();
        UUID uploadId = UUID.fromString(location.substring(location.lastIndexOf('/') + 1));
        for (int offset = 0; offset < content.length; offset += 4 * MIB) {
            byte[] part = java.util.Arrays.copyOfRange(content, offset, Math.min(content.length, offset + 4 * MIB));
            HttpResponse<String> patched = send("PATCH", location, part, session(gm), "Tus-Resumable", TUS,
                    "Content-Type", "application/offset+octet-stream", "Upload-Offset", Integer.toString(offset),
                    "Upload-Checksum", "sha256 " + Base64.getEncoder().encodeToString(sha256(part)));
            assertThat(patched.statusCode()).as(patched.body()).isEqualTo(204);
        }
        List<String> headers = new ArrayList<>(List.of(session(gm)));
        headers.addAll(List.of("Tus-Resumable", TUS, "Content-Type", "application/json"));
        if (trace != null) {
            headers.addAll(List.of("traceparent", "00-" + trace + "-00f067aa0ba902b7-01"));
        }
        HttpResponse<String> completed = send("POST", location + "/completion",
                ("{\"sha256\":\"" + HexFormat.of().formatHex(sha256(content)) + "\"}").getBytes(StandardCharsets.UTF_8),
                headers.toArray(String[]::new));
        assertThat(completed.statusCode()).as(completed.body()).isEqualTo(201);
        UUID versionId = UUID.fromString(json(completed).path("versionId").asString());
        UUID jobId = steps(versionId).stream().map(StepRow::jobId).findFirst().orElse(null);
        return new Uploaded(json(completed).path("materialId").asString(), versionId, uploadId, jobId);
    }

    private List<StepRow> steps(UUID versionId) {
        return materials.steps.values().stream().filter(step -> step.versionId().equals(versionId)).toList();
    }

    private String state(Gm gm, Uploaded uploaded) throws Exception {
        return json(get(gm, "/api/v1/materials/" + uploaded.materialId())).path("state").asString();
    }

    private JsonNode claim(UUID jobId) throws Exception {
        HttpResponse<String> claimed = worker("POST", "/internal/v1/jobs/" + jobId + "/claims", null);
        assertThat(claimed.statusCode()).as(claimed.body()).isEqualTo(201);
        return json(claimed);
    }

    private HttpResponse<byte[]> input(UUID jobId, JsonNode claim, String name) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(uri("/internal/v1/jobs/" + jobId + "/claims/"
                        + claim.path("claimId").asString() + "/inputs/" + name))
                .header("Authorization", "Bearer " + WORKER_CREDENTIAL)
                .header("X-Job-Grant", claim.path("grant").asString()).GET().build();
        return client.send(request, HttpResponse.BodyHandlers.ofByteArray());
    }

    private UUID output(UUID jobId, JsonNode claim, byte[] content) throws Exception {
        HttpResponse<String> stored = worker("POST", "/internal/v1/jobs/" + jobId + "/claims/"
                + claim.path("claimId").asString() + "/outputs", content, "Content-Type", "application/octet-stream",
                "X-Job-Grant", claim.path("grant").asString());
        assertThat(stored.statusCode()).as(stored.body()).isEqualTo(201);
        return UUID.fromString(json(stored).path("fileId").asString());
    }

    private HttpResponse<String> outcome(UUID jobId, JsonNode claim, String body) throws Exception {
        return worker("POST", "/internal/v1/jobs/" + jobId + "/claims/" + claim.path("claimId").asString() + "/outcome",
                body.getBytes(StandardCharsets.UTF_8), "Content-Type", "application/json",
                "X-Job-Grant", claim.path("grant").asString());
    }

    private HttpResponse<String> worker(String method, String path, byte[] body, String... headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri(path))
                .header("Authorization", "Bearer " + WORKER_CREDENTIAL)
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));
        if (headers.length > 0) {
            request.headers(headers);
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private byte[] readBack(UUID owner, UUID fileId, int pieces) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i < pieces; i++) {
            out.writeBytes(files.readPiece(owner, fileId, i));
        }
        return out.toByteArray();
    }

    private HttpResponse<String> get(Gm gm, String path) throws Exception {
        return send("GET", path, null, session(gm));
    }

    private static String[] session(Gm gm) {
        return new String[] {"X-Session-Token", gm.session()};
    }

    private HttpResponse<String> send(String method, String path, byte[] body, String[] first, String... more)
            throws Exception {
        String[] all = java.util.Arrays.copyOf(first, first.length + more.length);
        System.arraycopy(more, 0, all, first.length, more.length);
        return send(method, path, body, all);
    }

    private HttpResponse<String> send(String method, String path, byte[] body, String... headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri(path))
                .header("Authorization", "Bearer " + CREDENTIAL)
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));
        if (headers.length > 0) {
            request.headers(headers);
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    // --- limits (Story 9.3)

    @Autowired
    private io.github.gmshield.accounts.service.Accounts accountService;
    @Autowired
    private io.github.gmshield.limits.data.InMemoryLimitStore limitStore;
    @Autowired
    private io.github.gmshield.limits.data.InMemoryAbuseEventStore events;

    /** How many rejected files the account has (Story 9.8). */
    private int rejected(Gm gm) {
        return events.size(AbuseEventStore.Kind.UPLOAD, gm.id());
    }

    /** The account allowlisted (the limits apply to ordinary accounts only), with the session that this renews. */
    private Gm allowlist(Gm gm) throws Exception {
        io.github.gmshield.accounts.service.TestAccounts.allowlist(accountService, gm.id());
        HttpResponse<String> renewed = send("POST", "/api/v1/session/renewal", null, session(gm));
        assertThat(renewed.statusCode()).as(renewed.body()).isEqualTo(200);
        return new Gm(gm.id(), json(renewed).path("sessionToken").asString());
    }

    /** The account's pages of this month become {@code pages}, counted for a version that is not here. */
    private void usedPages(Gm gm, int pages) {
        java.time.LocalDate month = java.time.LocalDate.now(io.github.gmshield.limits.service.UsageLimits.ZONE)
                .withDayOfMonth(1);
        limitStore.pages.values().removeIf(row -> row.ownerId().equals(gm.id()));
        limitStore.addPages(Ids.newId(), gm.id(), month, pages);
    }

    private long pagesOf(Gm gm) throws Exception {
        return json(get(gm, "/api/v1/account/usage")).path("pages").path("used").asLong();
    }

    private JsonNode refusedForPages(HttpResponse<String> answer) {
        assertThat(answer.statusCode()).as(answer.body()).isEqualTo(403);
        assertThat(json(answer).path("code").asString()).isEqualTo("limit.pages");
        return json(answer).path("params");
    }

    /** A clean step's report of {@code total} pages in one batch; answers the version's steps before it. */
    private void reportClean(Gm gm, Uploaded uploaded, UUID jobId, int total) throws Exception {
        JsonNode claim = claim(jobId);
        UUID original = output(jobId, claim, pdf(4000));
        UUID batch = output(jobId, claim, pdf(4000));
        HttpResponse<String> reported = outcome(jobId, claim, "{\"outcome\":\"done\",\"result\":{\"pipelineVersion\":\"1\","
                + "\"pageTotal\":" + total + ",\"original\":{\"fileId\":\"" + original + "\"},\"batches\":[{\"fileId\":\""
                + batch + "\",\"firstPage\":1,\"lastPage\":" + total + "}],\"next\":[{\"stage\":\"read\",\"firstPage\":1,"
                + "\"lastPage\":" + total + ",\"input\":\"" + batch + "\"}]}}");
        assertThat(reported.statusCode()).as(reported.body()).isEqualTo(204);
    }

    @Test
    void aMaterialPastThePageLimitFailsWithItsTotalAndOffersNoStepAndChargesNothing() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = upload(gm, pdf(MIB), "Livro.pdf", null);
        usedPages(gm, 480);

        reportClean(gm, uploaded, uploaded.jobId(), 30);

        JsonNode read = json(get(gm, "/api/v1/materials/" + uploaded.materialId()));
        assertThat(read.path("state").asString()).isEqualTo("failed");
        assertThat(read.path("failure").asString()).isEqualTo("ingestion.page_limit");
        assertThat(read.path("pages").path("total").asInt()).isEqualTo(30);
        assertThat(actions(gm, uploaded)).containsExactly("discard");
        assertThat(steps(uploaded.versionId())).singleElement().satisfies(step -> assertThat(step.endedAt()).isNotNull());
        assertThat(OwnerContext.callAs(gm.id(), () -> materials.versionFiles(uploaded.versionId()))).isEmpty();
        assertThat(pagesOf(gm)).isEqualTo(480);
        // The files of the refused report go with its job.
        sweep.sweep();
        assertThat(jobs.outputs.values()).noneMatch(output -> output.ownerId().equals(gm.id()));

        JsonNode params = refusedForPages(act(gm, uploaded, "retry"));
        assertThat(params.path("limit").asString()).isEqualTo("pages");
        assertThat(params.path("value").asInt()).isEqualTo(500);
        assertThat(params.path("used").asInt()).isEqualTo(480);
        assertThat(params.path("resetsAt").asString()).endsWith("T03:00:00Z");
        assertThat(steps(uploaded.versionId())).hasSize(1);
        // Story 9.8: refused in processing, then at the retry: the same file, one event.
        assertThat(events.size(AbuseEventStore.Kind.LIMIT, gm.id())).isEqualTo(1);

        // Once its pages fit (a new month, or a change of tier), a retry reads the raw file again and counts them.
        usedPages(gm, 470);
        assertThat(actions(gm, uploaded)).containsExactly("retry", "discard");
        assertThat(act(gm, uploaded, "retry").statusCode()).isEqualTo(200);
        assertThat(pagesOf(gm)).isEqualTo(470);
        reportClean(gm, uploaded, offeredStep(uploaded.versionId()).jobId(), 30);
        assertThat(state(gm, uploaded)).isEqualTo("processing");
        assertThat(pagesOf(gm)).isEqualTo(500);
    }

    @Test
    void aVersionCountedBeforeIsRetriedWhateverIsUsedAndNotCountedAgain() throws Exception {
        Gm gm = signUp();
        Uploaded uploaded = upload(gm, pdf(MIB), "Livro.pdf", null);
        reportClean(gm, uploaded, uploaded.jobId(), 30);
        assertThat(pagesOf(gm)).isEqualTo(30);
        StepRow next = offeredStep(uploaded.versionId());
        assertThat(outcome(next.jobId(), claim(next.jobId()),
                "{\"outcome\":\"failed\",\"code\":\"ingestion.step_failed\",\"retry\":false}").statusCode()).isEqualTo(204);
        limitStore.addPages(Ids.newId(), gm.id(), java.time.LocalDate
                .now(io.github.gmshield.limits.service.UsageLimits.ZONE).withDayOfMonth(1), 470);

        assertThat(act(gm, uploaded, "retry").statusCode()).isEqualTo(200);
        reportClean(gm, uploaded, offeredStep(uploaded.versionId()).jobId(), 31);

        assertThat(state(gm, uploaded)).isEqualTo("processing");
        assertThat(pagesOf(gm)).isEqualTo(500);
    }

    @Test
    void readingAnAcceptedMaterialAgainCountsItsPagesAgainAndIsRefusedUpFrontWhenTheyDoNotFit() throws Exception {
        Gm gm = signUp();
        byte[] text = "# Regras\n\nTexto da casa.\n".repeat(300).getBytes(StandardCharsets.UTF_8);
        Uploaded uploaded = upload(gm, text, "regras.md", null);
        reportText(uploaded.jobId(), text);
        accept(gm, uploaded);
        assertThat(pagesOf(gm)).isEqualTo(10);
        usedPages(gm, 491);
        int versions = materials.versions.size();

        refusedForPages(act(gm, uploaded, "reprocess"));
        refusedForPages(act(gm, uploaded, "reprocess"));

        // Story 9.8: the same version, one event.
        assertThat(events.size(AbuseEventStore.Kind.LIMIT, gm.id())).isEqualTo(1);
        assertThat(materials.versions).hasSize(versions);
        usedPages(gm, 490);
        assertThat(act(gm, uploaded, "reprocess").statusCode()).isEqualTo(200);
        assertThat(pagesOf(gm)).isEqualTo(490);
        UUID again = materials.versions.values().stream().filter(version -> version.ownerId().equals(gm.id())
                && !version.id().equals(uploaded.versionId())).findFirst().orElseThrow().id();
        reportText(offeredStep(again).jobId(), text);
        assertThat(pagesOf(gm)).isEqualTo(500);
    }

    @Test
    void readingAnAcceptedMaterialAgainIsRefusedWhenTheCopyOfItsFileDoesNotFitTheStorage() throws Exception {
        Gm gm = signUp();
        byte[] text = "# Regras\n\nTexto da casa.\n".repeat(300).getBytes(StandardCharsets.UTF_8);
        Uploaded uploaded = upload(gm, text, "regras.md", null);
        reportText(uploaded.jobId(), text);
        accept(gm, uploaded);
        // Uploads in progress leave room for one byte less than the file.
        long file = 104857600;
        long last = file - 2L * text.length + 1;
        HttpResponse<String> filling = setRequest(gm, "POST", "/api/v1/image-sets", "{\"name\":\"Cheio\",\"images\":["
                + ("{\"name\":\"a.jpg\",\"length\":" + file + "},").repeat(4)
                + "{\"name\":\"b.jpg\",\"length\":" + last + "}]}");
        assertThat(filling.statusCode()).as(filling.body()).isEqualTo(201);
        int versions = materials.versions.size();
        int steps = materials.steps.size();
        long stored = storedFiles();

        HttpResponse<String> refused = act(gm, uploaded, "reprocess");

        assertThat(refused.statusCode()).as(refused.body()).isEqualTo(403);
        assertThat(json(refused).path("code").asString()).isEqualTo("limit.storage");
        assertThat(materials.versions).hasSize(versions);
        assertThat(materials.steps).hasSize(steps);
        assertThat(storedFiles()).isEqualTo(stored);

        // Once there is room (the uploads in progress are gone), it is read again.
        uploads.rows.values().removeIf(row -> row.ownerId().equals(gm.id()) && row.state().equals("open"));
        assertThat(act(gm, uploaded, "reprocess").statusCode()).isEqualTo(200);
        assertThat(storedFiles()).isGreaterThan(stored);
    }

    private long storedFiles() throws java.io.IOException {
        try (java.util.stream.Stream<java.nio.file.Path> all = java.nio.file.Files.walk(filesDir)) {
            return all.filter(java.nio.file.Files::isRegularFile).count();
        }
    }

    @Test
    void aReportWhoseOwnersAccountIsGoneOrUnreadableFailsTheVersionAndCountsNothing() throws Exception {
        for (boolean gone : List.of(true, false)) {
            Gm gm = signUp();
            Uploaded uploaded = upload(gm, pdf(MIB), "Livro.pdf", null);
            AccountRow row = accounts.rows.get(gm.id());
            if (gone) {
                accounts.rows.remove(gm.id());
            } else {
                // A tier edited by hand keeps its old seal.
                accounts.put(row.withTier("allowlisted", row.sealVersion(), row.seal()));
            }

            reportClean(gm, uploaded, uploaded.jobId(), 30);

            assertThat(materials.versions.get(uploaded.versionId()).state()).isEqualTo("failed");
            assertThat(materials.versions.get(uploaded.versionId()).failureCode()).isEqualTo("ingestion.step_failed");
            assertThat(steps(uploaded.versionId())).singleElement()
                    .satisfies(step -> assertThat(step.endedAt()).isNotNull());
            assertThat(limitStore.pages.values()).noneMatch(counted -> counted.ownerId().equals(gm.id()));
        }
    }

    /** A text step's report of 10 pages, all read. */
    private void reportText(UUID jobId, byte[] text) throws Exception {
        JsonNode claim = claim(jobId);
        UUID original = output(jobId, claim, text);
        UUID pages = output(jobId, claim, "{\"pages\":[]}".getBytes(StandardCharsets.UTF_8));
        HttpResponse<String> reported = outcome(jobId, claim, "{\"outcome\":\"done\",\"result\":{\"pipelineVersion\":\"2\","
                + "\"pageTotal\":10,\"original\":{\"fileId\":\"" + original + "\"},\"pages\":["
                + range(1, 10, "outcome", "read_directly") + "],\"texts\":[{\"fileId\":\"" + pages
                + "\",\"firstPage\":1,\"lastPage\":10}],\"next\":[]}}");
        assertThat(reported.statusCode()).as(reported.body()).isEqualTo(204);
    }

    @Test
    void eachPhotoOfASetIsAFileAndAReplacementImageAndVersionAreCheckedToo() throws Exception {
        Gm gm = signUp();
        int before = materials.versions.size();
        HttpResponse<String> large = setRequest(gm, "POST", "/api/v1/image-sets", "{\"name\":\"Grandes\",\"images\":["
                + "{\"name\":\"a.jpg\",\"length\":9000},{\"name\":\"b.jpg\",\"length\":104857601}]}");
        assertThat(large.statusCode()).isEqualTo(413);
        assertThat(json(large).path("code").asString()).isEqualTo("limit.file_size");
        assertThat(materials.versions).hasSize(before);

        // 4 x 100 MB in progress, with their full size, and a failed photo, which holds nothing.
        HttpResponse<String> created = setRequest(gm, "POST", "/api/v1/image-sets", "{\"name\":\"Cheio\",\"images\":["
                + "{\"name\":\"1.jpg\",\"length\":104857600},{\"name\":\"2.jpg\",\"length\":104857600},"
                + "{\"name\":\"3.jpg\",\"length\":104857600},{\"name\":\"4.jpg\",\"length\":104857600},"
                + "{\"name\":\"5.jpg\",\"length\":9000}]}");
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        UUID setId = UUID.fromString(json(created).path("id").asString());
        assertThat(patch(gm, UUID.fromString(json(created).path("images").get(4).path("uploadId").asString()), 0,
                pdf(9000)).statusCode()).isEqualTo(415);
        assertThat(json(get(gm, "/api/v1/account/usage")).path("storage").path("used").asLong()).isEqualTo(419430400);
        String path = "/api/v1/image-sets/" + setId + "/images/5";
        int limits = events.size(AbuseEventStore.Kind.LIMIT, gm.id());
        for (int attempt = 0; attempt < 2; attempt++) {
            HttpResponse<String> tooLarge = setRequest(gm, "POST", path, "{\"name\":\"5.jpg\",\"length\":104857601}");
            assertThat(json(tooLarge).path("code").asString()).isEqualTo("limit.file_size");
        }
        // Story 9.8: the same set, one event.
        assertThat(events.size(AbuseEventStore.Kind.LIMIT, gm.id())).isEqualTo(limits + 1);
        HttpResponse<String> replaced = setRequest(gm, "POST", path, "{\"name\":\"5.jpg\",\"length\":104857600}");
        assertThat(replaced.statusCode()).as(replaced.body()).isEqualTo(201);
        HttpResponse<String> full = setRequest(gm, "POST", "/api/v1/image-sets",
                "{\"name\":\"Mais\",\"images\":[{\"name\":\"6.jpg\",\"length\":1}]}");
        assertThat(full.statusCode()).isEqualTo(403);
        assertThat(json(full).path("code").asString()).isEqualTo("limit.storage");

        Gm other = signUp();
        byte[] text = "# Regras\n\nTexto da casa.\n".repeat(300).getBytes(StandardCharsets.UTF_8);
        Uploaded ready = upload(other, text, "regras.md", null);
        reportText(ready.jobId(), text);
        accept(other, ready);
        int versions = materials.versions.size();
        HttpResponse<String> newVersion = send("POST", "/api/v1/uploads", null, session(other), "Tus-Resumable", TUS,
                "Upload-Length", "104857601", "Upload-Metadata", "filename "
                        + Base64.getEncoder().encodeToString("a.md".getBytes(StandardCharsets.UTF_8)) + ",material "
                        + Base64.getEncoder().encodeToString(ready.materialId().getBytes(StandardCharsets.UTF_8)));
        assertThat(newVersion.statusCode()).as(newVersion.body()).isEqualTo(413);
        assertThat(json(newVersion).path("code").asString()).isEqualTo("limit.file_size");
        assertThat(materials.versions).hasSize(versions);
        assertThat(uploads.rows.values()).noneMatch(row -> row.ownerId().equals(other.id()) && row.state().equals("open"));
    }

    private Gm signUp() throws Exception {
        String sub = "ing-" + UUID.randomUUID();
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
        // Story 10.5: a first sign-in creates no library; this is what the first-run guidance creates.
        StarterLibrary.create(uri(""), CREDENTIAL, session);
        return new Gm(row.id(), session);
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

    private static byte[] pdf(int size) {
        return UploadFlowTest.pdf(size);
    }

    private static byte[] png(int size) {
        byte[] content = new byte[size];
        byte[] head = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n', 0, 0, 0, 13, 'I', 'H', 'D', 'R'};
        System.arraycopy(head, 0, content, 0, head.length);
        return content;
    }

    private static byte[] sha256(byte[] content) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(content);
    }
}
