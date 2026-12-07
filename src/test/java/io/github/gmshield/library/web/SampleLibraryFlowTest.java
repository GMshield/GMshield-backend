package io.github.gmshield.library.web;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.gmshield.accounts.data.AccountRow;
import io.github.gmshield.accounts.data.InMemoryAccountStore;
import io.github.gmshield.accounts.service.Account;
import io.github.gmshield.audit.data.AuditRow;
import io.github.gmshield.audit.data.InMemoryAuditStore;
import io.github.gmshield.jobs.data.MutableClock;
import io.github.gmshield.library.data.InMemoryLibraryStore;
import io.github.gmshield.materials.data.InMemoryMaterialStore;
import io.github.gmshield.materials.data.VersionRow;
import io.github.gmshield.materials.service.TestMaterials;
import io.github.gmshield.shared.service.Ids;
import io.github.gmshield.shared.service.OwnerContext;
import io.github.gmshield.vault.service.Vault;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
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
 * Story 10.4 over HTTP in test mode, without a database: the rows of its I/O matrix the backend answers. Opening the
 * sample library before it is set up (409, nothing created); the setup by an administrator only (404 for anyone else),
 * refusing a body that is not a PDF (400), creating the reserved account and system and taking the file in, audited
 * with ids and counts only, and idempotent when run again; the reserved account never signed in as, nor recovered;
 * opening the library once it is ready (the sample campaign created and chosen once, then chosen again), the sample
 * system's read-only page, and every change attempt on the sample system, campaign or reserved items refused as not
 * found; the reserved owner's material never reached through another module.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"GMSHIELD_MODE=test", "gmshield.first-administrator=" + SampleLibraryFlowTest.ADMIN_ADDRESS})
@ActiveProfiles({"test-mode", "unit"})
@Import(CampaignDeletionFlowTest.Stores.class)
class SampleLibraryFlowTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String CREDENTIAL = "gmshield-test-mode-frontend-credential-not-a-secret";
    static final String ADMIN_ADDRESS = "sample.admin@example.test";
    private static final String SETUP = "/api/v1/administration/sample-library";
    /** The first administrator, made once in this context (the allowlist is never empty again). */
    private static Gm admin;
    private static final String OPEN = "/api/v1/sample-library";
    private static final byte[] PDF = "%PDF-1.7\n1 0 obj\n<<>>\nendobj\ntrailer\n<<>>\n%%EOF\n"
            .getBytes(StandardCharsets.US_ASCII);

    @Value("${local.server.port}")
    private int port;
    @Autowired
    private InMemoryAccountStore accounts;
    @Autowired
    private InMemoryLibraryStore library;
    @Autowired
    private InMemoryMaterialStore materials;
    @Autowired
    private InMemoryAuditStore audit;
    @Autowired
    private MutableClock clock;
    @Autowired
    private io.github.gmshield.accounts.service.Accounts accountService;
    @Autowired
    private Vault vault;
    @Autowired
    private PlatformTransactionManager transactions;

    private final HttpClient client = HttpClient.newHttpClient();

    record Gm(UUID id, String session, UUID campaign, UUID system) {
    }

    @BeforeEach
    void notSetUp() {
        library.sampleLibrary.set(null);
        library.sampleFiles.clear();
        accounts.rows.values().removeIf(row -> Account.TIER_RESERVED.equals(row.tier()));
        clock.set(Instant.parse("2026-12-04T12:00:00Z"));
    }

    @Test
    void openingBeforeTheSetupIsRefusedAndCreatesNothing() throws Exception {
        Gm gm = signUp();
        int systems = library.systems.size();

        HttpResponse<String> refused = send(gm, "POST", OPEN, "{\"language\":\"pt-BR\"}");

        assertProblem(refused, 409, "request.sample_unavailable");
        assertThat(library.systems.size()).isEqualTo(systems);
        assertThat(json(send(gm, "GET", "/api/v1/campaigns/current")).path("id").asString())
                .isEqualTo(gm.campaign().toString());
    }

    @Test
    void onlyAnAdministratorSetsTheLibraryUpAndOnlyWithAPdf() throws Exception {
        Gm gm = signUp();
        Gm admin = administrator();

        assertThat(setUp(gm, PDF).statusCode()).isEqualTo(404);
        assertThat(setUp(null, PDF).statusCode()).isEqualTo(401);
        assertProblem(setUp(admin, "not a pdf".getBytes(StandardCharsets.US_ASCII)), 400, "request.invalid");
        assertProblem(setUp(admin, new byte[0]), 400, "request.invalid");
        // A body declared over 90 MiB is refused by its Content-Length, before any of it is read.
        assertThat(declaredOverTheLimit(admin)).startsWith("HTTP/1.1 400").contains("\"code\":\"request.invalid\"");
        assertThat(accounts.rows.values()).noneMatch(row -> Account.TIER_RESERVED.equals(row.tier()));
        assertThat(library.sampleLibrary()).isEmpty();
    }

    @Test
    void theSetupCreatesTheReservedAccountAndTakesTheFileInOnceThenTheLibraryOpensReadOnly() throws Exception {
        Gm admin = administrator();
        Gm gm = signUp();

        JsonNode first = json(setUp(admin, PDF), 200);
        JsonNode again = json(setUp(admin, PDF), 200);

        assertThat(first.path("created").asBoolean()).isTrue();
        assertThat(again.path("created").asBoolean()).isFalse();
        assertThat(again.path("materialId").asString()).isEqualTo(first.path("materialId").asString());
        assertThat(again.path("systemId").asString()).isEqualTo(first.path("systemId").asString());
        List<AccountRow> reserved = accounts.rows.values().stream()
                .filter(row -> Account.TIER_RESERVED.equals(row.tier())).toList();
        assertThat(reserved).hasSize(1);
        AccountRow owner = reserved.getFirst();
        assertThat(owner.googleId()).isNull();
        assertThat(owner.passwordHash()).isNull();
        // Story 10.5: nobody signs in as it, so it has no first-run guidance.
        assertThat(owner.firstRun()).isEqualTo(AccountRow.FIRST_RUN_DONE);
        UUID materialId = UUID.fromString(first.path("materialId").asString());
        UUID versionId = UUID.fromString(first.path("versionId").asString());
        // Audited twice, with ids, a state and counts only.
        List<AuditRow> entries = audit.rows.stream().filter(row -> row.action().equals("sample_library.set_up"))
                .toList();
        assertThat(entries).hasSize(2).allSatisfy(row -> {
            assertThat(row.actorId()).isEqualTo(admin.id());
            assertThat(row.accountId()).isEqualTo(owner.id());
            assertThat(row.details()).doesNotContain("SRD").doesNotContain("pdf").doesNotContain("@");
        });
        // Nothing reaches the reserved account: every look-up by address or username (sign-in, recovery, sign-up,
        // Google linking) leaves it out, and it has neither credential.
        assertThat(OwnerContext.callAs(owner.id(), () -> accountService.byUsername("gmshield-exemplo"))).isEmpty();
        assertThat(OwnerContext.callAs(owner.id(), () -> accountService.byEmail("biblioteca-exemplo@gmshield.invalid")))
                .isEmpty();

        // Not ready yet: the library cannot be opened.
        assertProblem(send(gm, "POST", OPEN, "{}"), 409, "request.sample_unavailable");
        ready(owner.id(), versionId);

        JsonNode opened = json(send(gm, "POST", OPEN, "{\"language\":\"pt-BR\"}"), 200);
        UUID sampleCampaign = UUID.fromString(opened.path("campaignId").asString());
        UUID sampleSystem = UUID.fromString(opened.path("systemId").asString());
        JsonNode current = json(send(gm, "GET", "/api/v1/campaigns/current"));
        assertThat(current.path("id").asString()).isEqualTo(sampleCampaign.toString());
        assertThat(current.path("sample").asBoolean()).isTrue();
        assertThat(current.path("system").path("sample").asBoolean()).isTrue();
        assertThat(current.path("system").path("name").asString()).isEqualTo("D&D SRD 5.2.1 (exemplo)");
        // Choosing another campaign, then opening again, chooses the same sample campaign; nothing new is created.
        assertThat(send(gm, "PUT", "/api/v1/campaigns/current", "{\"campaignId\":\"" + gm.campaign() + "\"}")
                .statusCode()).isEqualTo(200);
        int systems = library.systems.size();
        JsonNode reopened = json(send(gm, "POST", OPEN, "{\"language\":\"en\"}"), 200);
        assertThat(reopened.path("campaignId").asString()).isEqualTo(sampleCampaign.toString());
        assertThat(library.systems.size()).isEqualTo(systems);
        // An archived sample campaign is restored, then chosen, when the library is opened again.
        long version = json(send(gm, "GET", "/api/v1/campaigns/" + sampleCampaign)).path("version").asLong();
        JsonNode archived = json(send(gm, "PATCH", "/api/v1/campaigns/" + sampleCampaign,
                "{\"version\":" + version + ",\"archived\":true}"), 200);
        assertThat(archived.path("archived").asBoolean()).isTrue();
        assertThat(send(gm, "PUT", "/api/v1/campaigns/current", "{\"campaignId\":\"" + gm.campaign() + "\"}")
                .statusCode()).isEqualTo(200);
        // Chosen later than the user's own campaign: the current campaign is the one chosen last.
        clock.set(clock.instant().plusSeconds(60));
        JsonNode restored = json(send(gm, "POST", OPEN, "{}"), 200);
        assertThat(restored.path("campaignId").asString()).isEqualTo(sampleCampaign.toString());
        JsonNode chosen = json(send(gm, "GET", "/api/v1/campaigns/current"));
        assertThat(chosen.path("id").asString()).isEqualTo(sampleCampaign.toString());
        assertThat(chosen.path("archived").asBoolean()).isFalse();
        assertThat(library.systems.size()).isEqualTo(systems);

        // The sample system's page: the reserved material, read-only.
        JsonNode page = json(send(gm, "GET", "/api/v1/systems/" + sampleSystem + "/sample"), 200);
        assertThat(page.path("campaignId").asString()).isEqualTo(sampleCampaign.toString());
        assertThat(page.path("materials")).hasSize(1);
        assertThat(page.path("materials").get(0).path("id").asString()).isEqualTo(materialId.toString());
        assertThat(page.path("recordTypes").get(0).path("key").asString()).isEqualTo("rule");
        assertThat(send(gm, "GET", "/api/v1/systems/" + gm.system() + "/sample").statusCode()).isEqualTo(404);
        assertThat(send(gm, "GET", "/api/v1/systems/" + sampleSystem + "/sample/record-types/spell/records")
                .statusCode()).isEqualTo(200);
        assertThat(send(gm, "GET", "/api/v1/systems/" + sampleSystem + "/sample/records/" + Ids.newId())
                .statusCode()).isEqualTo(404);

        // Every change attempt is "not found".
        assertProblem(send(gm, "PATCH", "/api/v1/systems/" + sampleSystem, "{\"version\":0,\"name\":\"Meu\"}"),
                404, "request.not_found");
        assertProblem(post(gm, "/api/v1/campaigns", Map.of("name", "Outra", "systemId", sampleSystem.toString())),
                404, "request.not_found");
        assertProblem(upload(gm, "campaign", sampleCampaign), 404, "request.not_found");
        assertProblem(upload(gm, "systems", sampleSystem), 404, "request.not_found");
        assertProblem(upload(gm, "system", sampleSystem), 404, "request.not_found");
        // A user's sample system among their own is refused whole.
        assertProblem(upload(gm, "systems", sampleSystem + "," + gm.system()), 404, "request.not_found");
        for (String action : List.of("accept", "discard", "reprocess", "retry")) {
            assertThat(send(gm, "POST", "/api/v1/materials/" + materialId + "/" + action, "{}").statusCode())
                    .as(action).isEqualTo(404);
        }
        assertThat(send(gm, "GET", "/api/v1/materials/" + materialId).statusCode()).isEqualTo(404);
        assertThat(send(gm, "DELETE", "/api/v1/materials/" + materialId).statusCode()).isEqualTo(404);
        assertThat(send(gm, "GET", "/api/v1/materials/" + materialId + "/proposals").statusCode()).isEqualTo(404);

        // The user deletes the sample campaign: their sample system goes with it, the reserved library stays.
        assertThat(send(gm, "DELETE", "/api/v1/campaigns/" + sampleCampaign).statusCode()).isEqualTo(202);
        assertThat(send(gm, "GET", "/api/v1/systems/" + sampleSystem).statusCode()).isEqualTo(404);
        assertThat(library.sampleLibrary()).isPresent();
        assertThat(as(owner.id(), () -> materials.findVersion(versionId)).map(VersionRow::state)).contains("ready");
    }

    @Test
    void aSetupRunAgainRetriesAFileWhoseVersionFailed() throws Exception {
        Gm admin = administrator();
        JsonNode first = json(setUp(admin, PDF), 200);
        UUID owner = accounts.rows.values().stream().filter(row -> Account.TIER_RESERVED.equals(row.tier()))
                .findFirst().orElseThrow().id();
        UUID versionId = UUID.fromString(first.path("versionId").asString());
        as(owner, () -> materials.failVersion(versionId, "job.attempts_exhausted",
                clock.instant().truncatedTo(ChronoUnit.MICROS)));
        assertThat(as(owner, () -> materials.findVersion(versionId)).map(VersionRow::state)).contains("failed");

        JsonNode again = json(setUp(admin, PDF), 200);

        assertThat(again.path("created").asBoolean()).isFalse();
        assertThat(again.path("materialId").asString()).isEqualTo(first.path("materialId").asString());
        UUID newest = UUID.fromString(again.path("versionId").asString());
        String state = as(owner, () -> materials.findVersion(newest)).map(VersionRow::state).orElseThrow();
        assertThat(state).isNotEqualTo("failed").isEqualTo(again.path("state").asString());
    }

    @Test
    void anAdministratorNeitherBlocksNorDeletesTheReservedAccount() throws Exception {
        Gm admin = administrator();
        json(setUp(admin, PDF), 200);
        AccountRow owner = accounts.rows.values().stream().filter(row -> Account.TIER_RESERVED.equals(row.tier()))
                .findFirst().orElseThrow();

        assertProblem(send(admin, "PUT", "/api/v1/administration/blocks/" + owner.id()), 409,
                "request.account_not_eligible");
        assertProblem(send(admin, "DELETE", "/api/v1/administration/accounts/" + owner.id()), 409,
                "request.account_not_eligible");

        AccountRow after = accounts.rows.get(owner.id());
        assertThat(after.state()).isEqualTo("active");
        assertThat(after.sealVersion()).isEqualTo(owner.sealVersion());
    }

    /** The reserved version made ready with one passage, as its ingestion and review would leave it. */
    private void ready(UUID owner, UUID versionId) {
        as(owner, () -> {
            Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
            materials.changeVersionState(versionId, "ready", now);
            materials.insertPassages(List.of(TestMaterials.passage(vault, Ids.newId(), owner, versionId, 0, 1,
                    "Bola de fogo", List.of("Magias"), now)));
            return null;
        });
    }

    private Gm administrator() throws Exception {
        if (admin == null) {
            admin = signUp(ADMIN_ADDRESS);
        }
        assertThat(accounts.rows.get(admin.id()).tier()).isEqualTo("allowlisted");
        return admin;
    }

    private HttpResponse<String> setUp(Gm gm, byte[] body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri(SETUP)).header("Authorization", "Bearer " + CREDENTIAL)
                .header("Content-Type", "application/pdf").POST(HttpRequest.BodyPublishers.ofByteArray(body));
        if (gm != null) {
            request.header("X-Session-Token", gm.session());
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> upload(Gm gm, String field, Object place) throws Exception {
        return client.send(HttpRequest.newBuilder(uri("/api/v1/uploads")).header("Authorization", "Bearer " + CREDENTIAL)
                .header("X-Session-Token", gm.session()).header("Tus-Resumable", "1.0.0").header("Upload-Length", "10")
                .header("Upload-Metadata", "filename " + b64("a.pdf") + "," + field + " " + b64(place.toString()))
                .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
    }

    /**
     * The setup's answer to a body whose Content-Length is one byte over 90 MiB, of which nothing is sent: over a plain
     * socket, so the client never writes into a connection the server has already answered and closed.
     */
    private String declaredOverTheLimit(Gm gm) throws Exception {
        try (java.net.Socket socket = new java.net.Socket("127.0.0.1", port)) {
            socket.setSoTimeout(10_000);
            String head = "POST " + SETUP + " HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\nAuthorization: Bearer "
                    + CREDENTIAL + "\r\nX-Session-Token: " + gm.session() + "\r\nContent-Type: application/pdf\r\n"
                    + "Content-Length: " + (90L * 1024 * 1024 + 1) + "\r\nConnection: close\r\n\r\n";
            socket.getOutputStream().write(head.getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            // The answer, read up to its end (the server may hold the connection open for the unsent body).
            java.io.InputStream in = socket.getInputStream();
            java.io.ByteArrayOutputStream read = new java.io.ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            while (!complete(read.toString(StandardCharsets.UTF_8))) {
                int count = in.read(chunk);
                if (count < 0) {
                    break;
                }
                read.write(chunk, 0, count);
            }
            return read.toString(StandardCharsets.UTF_8);
        }
    }

    /** Whether an HTTP/1.1 answer is whole: its head, then its Content-Length's bytes or its last chunk. */
    private static boolean complete(String answer) {
        int end = answer.indexOf("\r\n\r\n");
        if (end < 0) {
            return false;
        }
        String head = answer.substring(0, end).toLowerCase(java.util.Locale.ROOT);
        java.util.regex.Matcher length = java.util.regex.Pattern.compile("content-length: *(\\d+)").matcher(head);
        if (length.find()) {
            return answer.getBytes(StandardCharsets.UTF_8).length - end - 4 >= Integer.parseInt(length.group(1));
        }
        return answer.endsWith("\r\n0\r\n\r\n");
    }

    private static String b64(String text) {
        return Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    private <T> T as(UUID owner, Supplier<T> work) {
        return OwnerContext.callAs(owner, () -> new TransactionTemplate(transactions).execute(status -> work.get()));
    }

    private static void assertProblem(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(JSON.readTree(response.body()).path("code").asString()).isEqualTo(code);
    }

    private HttpResponse<String> send(Gm gm, String method, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path)).header("Authorization", "Bearer " + CREDENTIAL)
                .header("X-Session-Token", gm.session()).method(method, HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> send(Gm gm, String method, String path, String json) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path)).header("Authorization", "Bearer " + CREDENTIAL)
                .header("X-Session-Token", gm.session()).header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(json)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(Gm gm, String path, Map<String, Object> body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri(path)).header("Authorization", "Bearer " + CREDENTIAL)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        if (gm != null) {
            request.header("X-Session-Token", gm.session());
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private Gm signUp() throws Exception {
        return signUp("gm@example.test");
    }

    private Gm signUp(String address) throws Exception {
        String sub = "smp-" + UUID.randomUUID();
        JsonNode started = json(post(null, "/api/v1/sign-in/google", Map.of()));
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
        callback.put("code", "stand-in." + sub + "." + address);
        assertThat(json(post(null, "/api/v1/sign-in/google/callback", callback)).path("outcome").asString())
                .isEqualTo("username_required");
        Map<String, Object> complete = new LinkedHashMap<>();
        complete.put("attemptToken", started.path("attemptToken").asString());
        complete.put("username", "u" + sub.substring(sub.length() - 12).replace("-", "_"));
        complete.put("termsAccepted", true);
        HttpResponse<String> response = post(null, "/api/v1/sign-in/complete", complete);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        AccountRow row = accounts.findByGoogleIdFingerprint(vault.fingerprint("account", "google_id", sub)).orElseThrow();
        String session = json(response).path("sessionToken").asString();
        // Story 10.5: a first sign-in creates no library; this is what the first-run guidance creates.
        StarterLibrary.create(uri(""), CREDENTIAL, session);
        // The clock stands still: a campaign chosen later (the sample one) must be chosen at a later instant.
        clock.advance(java.time.Duration.ofSeconds(1));
        JsonNode campaign = json(client.send(HttpRequest.newBuilder(uri("/api/v1/campaigns/current"))
                .header("Authorization", "Bearer " + CREDENTIAL).header("X-Session-Token", session).GET().build(),
                HttpResponse.BodyHandlers.ofString()));
        return new Gm(row.id(), session, UUID.fromString(campaign.path("id").asString()),
                UUID.fromString(campaign.path("system").path("id").asString()));
    }

    private static JsonNode json(HttpResponse<String> response) {
        return JSON.readTree(response.body());
    }

    private static JsonNode json(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        return JSON.readTree(response.body());
    }
}
