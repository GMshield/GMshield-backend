package io.github.gmshield.conversations.web;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.gmshield.accounts.data.AccountRow;
import io.github.gmshield.accounts.data.InMemoryAccountStore;
import io.github.gmshield.accounts.service.ReservedAccount;
import io.github.gmshield.conversations.data.InMemoryConversationStore;
import io.github.gmshield.jobs.data.MutableClock;
import io.github.gmshield.knowledge.data.InMemoryOntologyStore;
import io.github.gmshield.knowledge.data.ProposalRow;
import io.github.gmshield.library.service.Library;
import io.github.gmshield.library.web.StarterLibrary;
import io.github.gmshield.materials.data.InMemoryMaterialStore;
import io.github.gmshield.materials.data.MaterialRow;
import io.github.gmshield.materials.data.MaterialSystemRow;
import io.github.gmshield.materials.data.PassageRow;
import io.github.gmshield.materials.data.VersionRow;
import io.github.gmshield.materials.service.ExtractedRecords;
import io.github.gmshield.materials.service.TestMaterials;
import io.github.gmshield.shared.service.Ids;
import io.github.gmshield.shared.service.OwnerContext;
import io.github.gmshield.vault.service.Binding;
import io.github.gmshield.vault.service.FileStore;
import io.github.gmshield.vault.service.Vault;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Story 10.4 over HTTP in test mode, without a database: the I/O matrix rows "Ask" and "Open a reference", and the
 * change attempts on the sample library's records and proposals. A user who opened the sample library asks a question
 * in their sample campaign: the answer job's input names the reserved owner and its token key on the system tier, the
 * job reads the SRD's passages, records and terms through its grant, the answer cites an SRD passage, and the asker's
 * daily question count goes up by one. The cited SRD page and its picture open on the turn's reference and on the
 * campaign's scope, the passage's place marked. Correcting or deleting a sample record, or deciding on a sample
 * proposal, is "not found".
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {"GMSHIELD_MODE=test",
    "gmshield.conversations.keep-alive=400ms", "gmshield.conversations.poll=100ms",
    "gmshield.limits.questions-per-day=50"})
@ActiveProfiles({"test-mode", "unit"})
@Import(ConversationFlowTest.Stores.class)
class SampleLibraryAskFlowTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String CREDENTIAL = "gmshield-test-mode-frontend-credential-not-a-secret";
    private static final String WORKER_CREDENTIAL = "gmshield-test-mode-worker-credential-not-a-secret";
    private static final String QUESTION = "Quanto dano causa Fire Bolt?";
    private static final String PASSAGE_TEXT = "Fire Bolt deals 1d10 Fire damage";
    private static final String MATERIAL_NAME = "SRD_CC_v5.2.1.pdf";
    private static final List<String> SECTION = List.of("Spells", "Fire Bolt");
    private static final List<Double> BOX = List.of(0.1, 0.2, 0.9, 0.3);
    private static final int CITED_PAGE = 2;

    /** The sample library as set up once in this context: its owner, system, version, passage, picture and record. */
    private record Reserved(UUID owner, UUID system, UUID materialId, UUID versionId, UUID passage, byte[] picture,
                            UUID record) {
    }

    private static Reserved reserved;

    @Value("${local.server.port}")
    private int port;
    @Autowired
    private InMemoryAccountStore accounts;
    @Autowired
    private InMemoryConversationStore conversations;
    @Autowired
    private InMemoryMaterialStore materials;
    @Autowired
    private InMemoryOntologyStore ontology;
    @Autowired
    private ExtractedRecords extracted;
    @Autowired
    private ReservedAccount reservedAccount;
    @Autowired
    private Library library;
    @Autowired
    private MutableClock clock;
    @Autowired
    private Vault vault;
    @Autowired
    private FileStore files;
    @Autowired
    private PlatformTransactionManager transactions;

    private final HttpClient client = HttpClient.newHttpClient();

    record Gm(UUID id, String session, UUID campaign) {
    }

    /** A user's opened sample library: their sample campaign and system. */
    record Sample(UUID campaign, UUID system) {
    }

    /** A live claim: its job, claim id and grant. */
    record Claim(UUID jobId, String claimId, String grant, JsonNode input) {

        String path(String action) {
            return "/internal/v1/jobs/" + jobId + "/claims/" + claimId + "/" + action;
        }
    }

    @BeforeEach
    void setUpOnce() {
        if (reserved == null) {
            reserved = setUpReserved();
        }
    }

    @Test
    void aQuestionInTheSampleCampaignIsAnsweredFromTheSrdUnderTheReservedOwnerAndItsCitedPageOpens() throws Exception {
        Gm gm = signUp();
        Sample sample = open(gm);
        long questionsBefore = questionsOf(gm);

        UUID turnId = turnId(ask(gm, sample.campaign()));

        // The job's input: the system tier names the reserved owner and its own token key; the asker's stay on top.
        Claim claim = claim(conversations.turns.get(turnId).jobId());
        JsonNode input = claim.input();
        assertThat(input.path("owner").asString()).isEqualTo(gm.id().toString());
        JsonNode system = tier(input, "system");
        assertThat(system.path("owner").asString()).isEqualTo(reserved.owner().toString());
        assertThat(Base64.getDecoder().decode(system.path("tokenKey").asString())).hasSize(32);
        assertThat(system.path("tokenKey").asString()).isNotEqualTo(input.path("tokenKey").asString());
        assertThat(strings(system.path("sources"))).containsExactly(reserved.versionId().toString());
        JsonNode campaignTier = tier(input, "campaign");
        assertThat(campaignTier.has("owner")).isFalse();
        assertThat(campaignTier.has("tokenKey")).isFalse();

        // The SRD's passage, record and terms are served to the job through its grant.
        HttpResponse<String> passages = sendAsWorker("POST", claim.path("passages"),
                "{\"ids\":[\"" + reserved.passage() + "\"]}", claim.grant());
        assertThat(passages.statusCode()).as(passages.body()).isEqualTo(200);
        JsonNode passage = json(passages).path("passages").get(0);
        assertThat(passage.path("id").asString()).isEqualTo(reserved.passage().toString());
        assertThat(passage.path("text").asString()).isEqualTo(PASSAGE_TEXT);
        assertThat(passage.path("tier").asString()).isEqualTo("system");
        // Internal contract 1.39.0: its section too, under the same grant and scope.
        HttpResponse<String> sections = sendAsWorker("POST", claim.path("passages/sections"),
                "{\"ids\":[\"" + reserved.passage() + "\"]}", claim.grant());
        assertThat(sections.statusCode()).as(sections.body()).isEqualTo(200);
        assertThat(json(sections).path("sections").get(0).path("id").asString())
                .isEqualTo(reserved.passage().toString());
        assertThat(json(sections).path("sections").get(0).path("passages").get(0)).isEqualTo(passage);
        // Internal contract 1.42.0: and its chapter.
        HttpResponse<String> chapters = sendAsWorker("POST", claim.path("passages/chapters"),
                "{\"ids\":[\"" + reserved.passage() + "\"]}", claim.grant());
        assertThat(chapters.statusCode()).as(chapters.body()).isEqualTo(200);
        assertThat(json(chapters).path("chapters").get(0).path("id").asString())
                .isEqualTo(reserved.passage().toString());
        assertThat(json(chapters).path("chapters").get(0).path("passages").get(0)).isEqualTo(passage);
        HttpResponse<String> records = sendAsWorker("POST", claim.path("records"),
                "{\"ids\":[\"" + reserved.record() + "\"]}", claim.grant());
        assertThat(records.statusCode()).as(records.body()).isEqualTo(200);
        JsonNode record = json(records).path("records").get(0);
        assertThat(record.path("id").asString()).isEqualTo(reserved.record().toString());
        assertThat(record.path("name").asString()).isEqualTo("Fire Bolt");
        assertThat(record.path("tier").asString()).isEqualTo("system");
        HttpResponse<String> terms = sendAsWorker("POST", claim.path("terms"), null, claim.grant());
        assertThat(terms.statusCode()).as(terms.body()).isEqualTo(200);
        assertThat(strings(json(terms).path("records"))).contains(reserved.record().toString());

        // The answer cites the SRD passage.
        UUID call = Ids.newId();
        HttpResponse<String> events = sendAsWorker("POST", claim.path("events"), eventsBody(List.of(
                delta("Fire Bolt causa 1d10 de dano de fogo."), citation(reserved.passage(), 10)), call),
                claim.grant());
        assertThat(events.statusCode()).as(events.body()).isEqualTo(200);
        assertThat(sendAsWorker("POST", claim.path("outcome"), "{\"outcome\":\"done\"}", claim.grant()).statusCode())
                .isEqualTo(204);
        JsonNode done = done(gm, turnId);
        assertThat(done.path("silent").asBoolean()).isFalse();
        assertThat(done.path("references")).hasSize(1);
        JsonNode reference = done.path("references").get(0);
        assertThat(reference.path("number").asInt()).isEqualTo(1);
        assertThat(reference.path("tier").asString()).isEqualTo("system");
        assertThat(reference.path("materialName").asString()).isEqualTo(MATERIAL_NAME);
        assertThat(strings(reference.path("sectionPath"))).isEqualTo(SECTION);
        assertThat(reference.path("page").asInt()).isEqualTo(CITED_PAGE);
        assertThat(strings(reference.path("passageIds"))).containsExactly(reserved.passage().toString());
        assertThat(reference.path("removed").asBoolean()).isFalse();
        // The asker's daily count went up by one; the reserved owner's did not move.
        assertThat(questionsOf(gm)).isEqualTo(questionsBefore + 1);

        // Open a reference: the cited SRD page and its picture, on the turn's reference, the passage's place marked.
        String referencePage = "/api/v1/turns/" + turnId + "/references/1/pages/" + CITED_PAGE;
        JsonNode page = ok(get(gm, referencePage));
        assertThat(page.path("page").asInt()).isEqualTo(CITED_PAGE);
        assertThat(page.path("pageTotal").asInt()).isEqualTo(3);
        assertThat(page.path("picture").toString()).isEqualTo("{\"width\":1545,\"height\":2000}");
        assertThat(page.path("passages").toString())
                .isEqualTo("[{\"id\":\"" + reserved.passage() + "\",\"boxes\":[[0.1,0.2,0.9,0.3]]}]");
        HttpResponse<byte[]> picture = picture(gm, referencePage + "/picture");
        assertThat(picture.statusCode()).isEqualTo(200);
        assertThat(picture.body()).isEqualTo(reserved.picture());
        assertThat(picture.headers().firstValue("Content-Type").orElseThrow()).isEqualTo("image/webp");
        // The same page on the campaign's scope ground: the version is an allowed source of the sample campaign.
        String scopePage = "/api/v1/campaigns/" + sample.campaign() + "/sources/" + reserved.versionId() + "/pages/"
                + CITED_PAGE;
        JsonNode onScope = ok(get(gm, scopePage));
        assertThat(onScope.path("page").asInt()).isEqualTo(CITED_PAGE);
        assertThat(onScope.path("picture").toString()).isEqualTo("{\"width\":1545,\"height\":2000}");
        assertThat(onScope.path("passages").toString())
                .isEqualTo("[{\"id\":\"" + reserved.passage() + "\",\"boxes\":[[0.1,0.2,0.9,0.3]]}]");
        assertThat(picture(gm, scopePage + "/picture").body()).isEqualTo(reserved.picture());
        // Another user's campaign that is not a sample one does not reach the SRD's page.
        Gm other = signUp();
        assertNotFound(get(other, "/api/v1/campaigns/" + other.campaign() + "/sources/" + reserved.versionId()
                + "/pages/" + CITED_PAGE));
        assertNotFound(get(other, referencePage));
    }

    @Test
    void theOpenedSampleCampaignHasSourcesReadsItsSrdRecordAndCountsNothingAgainstTheUsersStorage()
            throws Exception {
        Gm gm = signUp();
        JsonNode usageBefore = ok(get(gm, "/api/v1/account/usage"));

        Sample sample = open(gm);

        JsonNode current = ok(get(gm, "/api/v1/conversations/current"));
        assertThat(current.path("campaignId").asString()).isEqualTo(sample.campaign().toString());
        assertThat(current.path("hasSources").asBoolean()).isTrue();
        assertThat(current.path("indexing").isNull()).as(current.toString()).isTrue();
        JsonNode record = ok(get(gm, "/api/v1/campaigns/" + sample.campaign() + "/records/" + reserved.record()));
        assertThat(record.path("name").asString()).isEqualTo("Fire Bolt");
        assertThat(record.path("recordType").path("key").asString()).isEqualTo("spell");
        assertThat(record.path("fields").toString()).contains("Dano").contains("1d10");
        assertThat(record.path("references")).isNotEmpty();
        JsonNode usageAfter = ok(get(gm, "/api/v1/account/usage"));
        assertThat(usageAfter.path("storage")).isEqualTo(usageBefore.path("storage"));
        assertThat(usageAfter.path("pages")).isEqualTo(usageBefore.path("pages"));
    }

    @Test
    void correctingOrDeletingASampleRecordOrDecidingOnASampleProposalIsNotFound() throws Exception {
        Gm gm = signUp();
        Sample sample = open(gm);
        UUID proposal = sampleProposal();
        // The record reads on the sample system's own route.
        assertThat(ok(get(gm, "/api/v1/systems/" + sample.system() + "/sample/records/" + reserved.record()))
                .path("name").asString()).isEqualTo("Fire Bolt");

        String recordPath = "/api/v1/systems/" + sample.system() + "/records/" + reserved.record();
        assertNotFound(send(gm, "PATCH", recordPath,
                "{\"version\":0,\"name\":\"Raio de Fogo\",\"recordType\":\"spell\",\"fields\":[]}"));
        assertNotFound(send(gm, "DELETE", recordPath, null));
        assertNotFound(get(gm, recordPath));
        // On the sample campaign's record route too.
        String campaignRecord = "/api/v1/campaigns/" + sample.campaign() + "/records/" + reserved.record();
        assertNotFound(send(gm, "PATCH", campaignRecord,
                "{\"version\":0,\"name\":\"Raio de Fogo\",\"recordType\":\"spell\",\"fields\":[]}"));
        assertNotFound(send(gm, "DELETE", campaignRecord, null));
        for (String decision : List.of("approval", "rejection")) {
            assertNotFound(send(gm, "POST", "/api/v1/proposals/" + proposal + "/" + decision, "{\"version\":0}"));
        }
        assertNotFound(send(gm, "POST", "/api/v1/proposals/" + proposal + "/merge",
                "{\"version\":0,\"targetId\":\"" + Ids.newId() + "\"}"));
        // Nothing changed under the reserved owner.
        assertThat(ontology.proposals.get(proposal).state()).isEqualTo(ProposalRow.PENDING);
        assertThat(ok(get(gm, "/api/v1/systems/" + sample.system() + "/sample/records/" + reserved.record()))
                .path("name").asString()).isEqualTo("Fire Bolt");
    }

    // --- the sample library, as its setup and review would leave it

    private Reserved setUpReserved() {
        UUID owner = reservedAccount.ensure();
        UUID system = as(owner, () -> library.setUpSampleSystem("D&D SRD 5.2.1", "5.2.1").systemId());
        UUID materialId = Ids.newId();
        UUID versionId = Ids.newId();
        UUID passage = Ids.newId();
        byte[] picture = webp(1200);
        as(owner, () -> {
            Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
            materials.insertMaterial(new MaterialRow(materialId, owner,
                    TestMaterials.materialName(vault, materialId, owner, MATERIAL_NAME), now, "rulebook", "en", null));
            materials.insertMaterialSystem(new MaterialSystemRow(Ids.newId(), owner, materialId, system, now));
            materials.insertVersion(new VersionRow(versionId, owner, materialId, "ready", "pdf", 1000L, now, now, 3,
                    "2", null));
            TestMaterials.picturePage(materials, vault, files, owner, versionId, CITED_PAGE, picture, 1545, 2000,
                    List.of(), now);
            TestMaterials.outcome(materials, owner, versionId, 1, 3, "read_directly", now);
            PassageRow row = TestMaterials.passage(vault, passage, owner, versionId, 0, CITED_PAGE, PASSAGE_TEXT,
                    SECTION, List.of(BOX), null, now);
            materials.insertPassages(List.of(row));
            extracted.replaceRange(versionId, 1, 3, List.of(new ExtractedRecords.Extracted("spell", "Fire Bolt",
                    List.of(new ExtractedRecords.Field("Dano", "1d10")), List.of(passage), CITED_PAGE)));
            return null;
        });
        UUID record = OwnerContext.callAs(owner, () -> new TransactionTemplate(transactions).execute(status ->
                extracted.ofType(List.of(versionId), "spell"))).getFirst().id();
        return new Reserved(owner, system, materialId, versionId, passage, picture, record);
    }

    /** A pending proposal of the reserved system, as its ingestion would leave one before the review approves it. */
    private UUID sampleProposal() {
        UUID id = Ids.newId();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        ontology.proposals.put(id, new ProposalRow(id, reserved.owner(), reserved.system(), reserved.materialId(),
                reserved.versionId(), ProposalRow.TERM, vault.encryptText(new Binding("proposal", "name", id,
                reserved.owner()), "Truque"), vault.fingerprint("proposal", "name", "truque"), null, new byte[0],
                ProposalRow.PENDING, null, 0, now));
        return id;
    }

    // --- helpers

    private Sample open(Gm gm) throws Exception {
        JsonNode opened = ok(send(gm, "POST", "/api/v1/sample-library", "{\"language\":\"pt-BR\"}"));
        return new Sample(UUID.fromString(opened.path("campaignId").asString()),
                UUID.fromString(opened.path("systemId").asString()));
    }

    private static JsonNode tier(JsonNode input, String word) {
        for (JsonNode tier : input.path("tiers")) {
            if (word.equals(tier.path("tier").asString())) {
                return tier;
            }
        }
        throw new AssertionError("no " + word + " tier in " + input.path("tiers"));
    }

    private long questionsOf(Gm gm) throws Exception {
        return ok(get(gm, "/api/v1/account/usage")).path("questions").path("used").asLong();
    }

    private HttpResponse<String> ask(Gm gm, UUID campaign) throws Exception {
        return send(gm, "POST", "/api/v1/campaigns/" + campaign + "/turns",
                JSON.writeValueAsString(Map.of("question", QUESTION)));
    }

    private static UUID turnId(HttpResponse<String> asked) {
        assertThat(asked.statusCode()).as(asked.body()).isEqualTo(201);
        return UUID.fromString(json(asked).path("id").asString());
    }

    private Claim claim(UUID jobId) throws Exception {
        HttpResponse<String> claimed = sendAsWorker("POST", "/internal/v1/jobs/" + jobId + "/claims",
                "{\"providers\":[\"azure-openai\"]}", null);
        assertThat(claimed.statusCode()).as(claimed.body()).isEqualTo(201);
        JsonNode reply = json(claimed);
        return new Claim(jobId, reply.path("claimId").asString(), reply.path("grant").asString(), reply.path("input"));
    }

    private static String eventsBody(List<Map<String, Object>> events, UUID call) {
        Map<String, Object> usage = new LinkedHashMap<>();
        usage.put("callId", call.toString());
        usage.put("responseId", "chatcmpl-sample");
        usage.put("input", 120);
        usage.put("cacheRead", 0);
        usage.put("cacheWrite", 0);
        usage.put("output", 9);
        usage.put("reasoning", 0);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("batch", 1);
        body.put("events", events);
        body.put("usage", List.of(usage));
        return JSON.writeValueAsString(body);
    }

    private static Map<String, Object> delta(String text) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("type", "delta");
        event.put("text", text);
        return event;
    }

    private static Map<String, Object> citation(UUID passageId, int offset) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("type", "citation");
        event.put("passageId", passageId.toString());
        event.put("offset", offset);
        return event;
    }

    /** The data of the turn's done event, read from its stream once the answer has ended. */
    private JsonNode done(Gm gm, UUID turnId) throws Exception {
        try (ConversationFlowTest.Stream stream = new ConversationFlowTest.Stream(client.send(HttpRequest.newBuilder(
                        uri("/api/v1/turns/" + turnId + "/events")).header("Authorization", "Bearer " + CREDENTIAL)
                        .header("X-Session-Token", gm.session()).header("Accept", "text/event-stream").GET().build(),
                HttpResponse.BodyHandlers.ofInputStream()))) {
            assertThat(stream.status()).isEqualTo(200);
            List<ConversationFlowTest.Event> events = stream.events(Duration.ofSeconds(5));
            assertThat(events).extracting(ConversationFlowTest.Event::name)
                    .containsExactly("delta", "citation", "done");
            return JSON.readTree(events.getLast().data());
        }
    }

    private static List<String> strings(JsonNode array) {
        List<String> found = new ArrayList<>();
        array.forEach(item -> found.add(item.asString()));
        return found;
    }

    /** Some bytes that start like a WebP file. */
    private static byte[] webp(int size) {
        byte[] bytes = new byte[size];
        new java.util.Random(size).nextBytes(bytes);
        System.arraycopy("RIFF".getBytes(StandardCharsets.US_ASCII), 0, bytes, 0, 4);
        return bytes;
    }

    private <T> T as(UUID owner, Supplier<T> work) {
        return OwnerContext.callAs(owner, () -> new TransactionTemplate(transactions).execute(status -> work.get()));
    }

    private static void assertNotFound(HttpResponse<String> answer) {
        assertThat(answer.statusCode()).as(answer.body()).isEqualTo(404);
        assertThat(json(answer).path("code").asString()).as(answer.body()).isEqualTo("request.not_found");
    }

    private static JsonNode ok(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return json(response);
    }

    private HttpResponse<byte[]> picture(Gm gm, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path)).header("Authorization", "Bearer " + CREDENTIAL)
                .header("X-Session-Token", gm.session()).header("Accept", "image/webp").GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<String> get(Gm gm, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path)).header("Authorization", "Bearer " + CREDENTIAL)
                .header("X-Session-Token", gm.session()).GET().build(), HttpResponse.BodyHandlers.ofString());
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

    private HttpResponse<String> sendAsWorker(String method, String path, String json, String grant) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri(path))
                .header("Authorization", "Bearer " + WORKER_CREDENTIAL)
                .method(method, json == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(json));
        if (json != null) {
            request.header("Content-Type", "application/json");
        }
        if (grant != null) {
            request.header("X-Job-Grant", grant);
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private Gm signUp() throws Exception {
        String sub = "sample-" + UUID.randomUUID();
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
        // The clock stands still: a campaign chosen later (the sample one) must be chosen at a later instant.
        clock.advance(java.time.Duration.ofSeconds(1));
        HttpResponse<String> campaign = client.send(HttpRequest.newBuilder(uri("/api/v1/campaigns/current"))
                .header("Authorization", "Bearer " + CREDENTIAL).header("X-Session-Token", session).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        return new Gm(row.id(), session, UUID.fromString(json(campaign).path("id").asString()));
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
