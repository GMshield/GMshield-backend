package io.github.gmshield.accounts.web;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.gmshield.accounts.data.AccountRow;
import io.github.gmshield.accounts.data.InMemoryAccountStore;
import io.github.gmshield.accounts.service.DeletionLedger;
import io.github.gmshield.audit.data.InMemoryAuditStore;
import io.github.gmshield.conversations.data.InMemoryConversationStore;
import io.github.gmshield.conversations.service.TestTurns;
import io.github.gmshield.jobs.data.InMemoryJobStorage;
import io.github.gmshield.jobs.data.JobRow;
import io.github.gmshield.jobs.data.MutableClock;
import io.github.gmshield.library.data.DeletionRow;
import io.github.gmshield.library.data.InMemoryDeletionStore;
import io.github.gmshield.library.web.StarterLibrary;
import io.github.gmshield.materials.data.InMemoryMaterialStore;
import io.github.gmshield.materials.data.MaterialRow;
import io.github.gmshield.materials.data.VersionRow;
import io.github.gmshield.materials.service.TestMaterials;
import io.github.gmshield.materials.web.MaterialFlowStores;
import io.github.gmshield.shared.service.Ids;
import io.github.gmshield.shared.service.OwnerContext;
import io.github.gmshield.vault.service.Vault;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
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
 * Story 8.7 part A's routes as the frontend calls them in test mode, on the in-memory stores of the materials flow
 * tests (one shared context): the counts of the dialog, a fresh confirmation (the account {@code deleting}, its
 * sessions refused everywhere, its names free for a new sign-up, its jobs cancelled, the ledger's lines, the audit
 * entry and the recorded deletion) and a stale one (nothing changes). The removal pass itself runs on PostgreSQL
 * ({@code AccountDeletionIntegrationTest}).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "GMSHIELD_MODE=test")
@ActiveProfiles({"test-mode", "unit"})
@Import(MaterialFlowStores.class)
class AccountDeletionFlowTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String CREDENTIAL = "gmshield-test-mode-frontend-credential-not-a-secret";
    private static final Instant START = Instant.parse("2026-12-01T12:00:00Z");
    private static final String ROLL = "{\"key\":\"%s\",\"formula\":\"1d20\",\"results\":[%d],"
            + "\"label\":\"Teste\",\"rolledAt\":\"2026-12-01T11:00:00Z\"}";

    @Value("${local.server.port}")
    private int port;
    @Autowired
    private InMemoryAccountStore accounts;
    @Autowired
    private InMemoryDeletionStore deletions;
    @Autowired
    private InMemoryMaterialStore materials;
    @Autowired
    private InMemoryConversationStore conversations;
    @Autowired
    private InMemoryJobStorage jobs;
    @Autowired
    private InMemoryAuditStore audit;
    @Autowired
    private DeletionLedger ledger;
    @Autowired
    private MutableClock clock;
    @Autowired
    private Vault vault;
    @Autowired
    private PlatformTransactionManager transactions;

    private final HttpClient client = HttpClient.newHttpClient();

    private record Gm(UUID id, String session, UUID campaign, String sub, String username) {
    }

    @BeforeEach
    void start() {
        clock.set(START);
    }

    /** No sweep of another test of this shared context may run a pass on these stores: the pass needs PostgreSQL. */
    @AfterEach
    void endTheRecordedAccountDeletions() {
        for (DeletionRow row : List.copyOf(deletions.rows.values())) {
            if (row.kind().equals(DeletionRow.ACCOUNT) && row.doneAt() == null) {
                deletions.done(row.ownerId(), row.id(), START);
            }
        }
    }

    @Test
    void theCountsNameWhatTheAccountOwnsArchivedCampaignsIncluded() throws Exception {
        Gm gm = signUp();
        UUID system = UUID.fromString(json(get(gm, "/api/v1/campaigns/current")).path("system").path("id")
                .asString());
        HttpResponse<String> second = send(gm, "POST", "/api/v1/campaigns", "{\"systemId\":\"" + system
                + "\",\"name\":\"Mesa de sexta\"}");
        assertThat(second.statusCode()).as(second.body()).isEqualTo(201);
        UUID other = UUID.fromString(json(second).path("id").asString());
        assertThat(send(gm, "PUT", "/api/v1/campaigns/current", "{\"campaignId\":\"" + gm.campaign() + "\"}")
                .statusCode()).isEqualTo(200);
        HttpResponse<String> archived = send(gm, "PATCH", "/api/v1/campaigns/" + other,
                "{\"version\":0,\"archived\":true}");
        assertThat(archived.statusCode()).as(archived.body()).isEqualTo(200);
        material(gm, "Livro.pdf", "ready");
        material(gm, "Notas.md", "processing");
        material(gm, "Fotos", "failed");
        material(gm, "Descartado.pdf", "discarded");
        HttpResponse<String> artifact = send(gm, "POST", "/api/v1/campaigns/" + gm.campaign() + "/artifacts",
                "{\"recordType\":\"item\",\"name\":\"Arco\",\"fields\":[],\"content\":\"Teixo\"}");
        assertThat(artifact.statusCode()).as(artifact.body()).isEqualTo(201);
        for (UUID campaign : List.of(gm.campaign(), gm.campaign(), other, other)) {
            as(gm.id(), () -> TestTurns.conversation(conversations, gm.id(), campaign, "questions",
                    START.minusSeconds(60)));
        }
        String shield = json(get(gm, "/api/v1/campaigns/" + gm.campaign() + "/shields")).path("items").get(0)
                .path("id").asString();
        for (int i = 1; i <= 5; i++) {
            HttpResponse<String> rolled = send(gm, "POST", "/api/v1/campaigns/" + gm.campaign() + "/shields/"
                    + shield + "/rolls", ROLL.formatted(UUID.randomUUID(), i));
            assertThat(rolled.statusCode()).as(rolled.body()).isEqualTo(201);
        }

        HttpResponse<String> counts = get(gm, AccountController.DELETION);

        assertThat(counts.statusCode()).as(counts.body()).isEqualTo(200);
        assertThat(counts.headers().firstValue("Cache-Control")).hasValue("no-store");
        assertThat(JSON.readTree(counts.body())).isEqualTo(JSON.readTree("{\"systems\":1,\"campaigns\":2,"
                + "\"materials\":3,\"artifacts\":1,\"conversations\":4,\"rolls\":5}"));
        // Counting changes nothing, and needs a session.
        assertThat(json(get(gm, AccountController.DELETION)).path("rolls").asLong()).isEqualTo(5);
        assertThat(deletions.rows.values()).noneMatch(row -> row.ownerId().equals(gm.id()));
        HttpResponse<String> anonymous = client.send(HttpRequest.newBuilder(uri(AccountController.DELETION))
                .header("Authorization", "Bearer " + CREDENTIAL).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(anonymous.statusCode()).isEqualTo(401);
        assertThat(json(anonymous).path("code").asString()).isEqualTo("session.required");
    }

    @Test
    void aFreshConfirmationEndsEverySessionFreesTheNamesCancelsTheJobsAndListsTheAccount() throws Exception {
        Gm gm = signUp();
        String other = googleSignIn(gm.sub());
        HttpResponse<String> asked = send(gm, "POST", "/api/v1/campaigns/" + gm.campaign() + "/turns",
                "{\"question\":\"Quanto dano?\"}");
        assertThat(asked.statusCode()).as(asked.body()).isEqualTo(201);
        List<UUID> unended = jobsOf(gm.id()).stream().filter(job -> !job.state().equals("cancelled"))
                .map(JobRow::id).toList();
        assertThat(unended).isNotEmpty();
        AccountRow before = accounts.findById(gm.id()).orElseThrow();
        clock.advance(Duration.ofMinutes(9));

        HttpResponse<String> deleted = send(gm, "DELETE", AccountController.ACCOUNT, null);

        assertThat(deleted.statusCode()).as(deleted.body()).isEqualTo(204);
        assertThat(deleted.headers().firstValue("Cache-Control")).hasValue("no-store");
        AccountRow after = accounts.findById(gm.id()).orElseThrow();
        assertThat(after.state()).isEqualTo("deleting");
        assertThat(after.sealVersion()).isEqualTo(before.sealVersion() + 1);
        byte[] freed = ByteBuffer.allocate(16).putLong(gm.id().getMostSignificantBits())
                .putLong(gm.id().getLeastSignificantBits()).array();
        assertThat(after.usernameFingerprint()).isEqualTo(freed);
        assertThat(after.emailFingerprint()).isEqualTo(freed);
        assertThat(after.googleIdFingerprint()).isEqualTo(freed);
        assertThat(deletions.findTarget(gm.id(), DeletionRow.ACCOUNT, gm.id())).hasValueSatisfying(row ->
                assertThat(row.doneAt()).isNull());
        assertThat(ledger.entries()).contains(new DeletionLedger.Entry(gm.id(), true));
        assertThat(audit.rows).anySatisfy(row -> {
            assertThat(row.action()).isEqualTo("account.deletion_requested");
            assertThat(row.accountId()).isEqualTo(gm.id());
            assertThat(row.actorId()).isEqualTo(gm.id());
        });
        // Every job of the account was cancelled in the same transaction.
        assertThat(unended).allSatisfy(id -> assertThat(jobs.row(id).state()).isEqualTo("cancelled"));
        // The old tokens: every session is refused, on the account's routes and the library's.
        for (String token : List.of(gm.session(), other)) {
            for (String path : List.of("/api/v1/campaigns/current", AccountController.ACCOUNT,
                    AccountController.DELETION)) {
                HttpResponse<String> refused = client.send(HttpRequest.newBuilder(uri(path))
                        .header("Authorization", "Bearer " + CREDENTIAL).header("X-Session-Token", token).GET()
                        .build(), HttpResponse.BodyHandlers.ofString());
                assertThat(refused.statusCode()).as(path).isEqualTo(401);
                assertThat(json(refused).path("code").asString()).isEqualTo("session.required");
            }
        }
        assertThat(send(gm, "DELETE", AccountController.ACCOUNT, null).statusCode()).isEqualTo(401);

        // Sign-up again: the same Google identity, address and username make a new account at once.
        Gm again = signUp(gm.sub(), gm.username());
        assertThat(again.id()).isNotEqualTo(gm.id());
        assertThat(accounts.findById(again.id()).orElseThrow().state()).isEqualTo("active");
    }

    @Test
    void aSessionSignedInMoreThanTenMinutesAgoIsRefusedAndNothingChanges() throws Exception {
        Gm gm = signUp();
        AccountRow before = accounts.findById(gm.id()).orElseThrow();
        clock.advance(Duration.ofMinutes(11));
        // A renewal keeps the sign-in's time.
        HttpResponse<String> renewed = send(gm, "POST", "/api/v1/session/renewal", null);
        assertThat(renewed.statusCode()).as(renewed.body()).isEqualTo(200);
        Gm later = new Gm(gm.id(), json(renewed).path("sessionToken").asString(), gm.campaign(), gm.sub(),
                gm.username());

        for (Gm stale : List.of(gm, later)) {
            HttpResponse<String> refused = send(stale, "DELETE", AccountController.ACCOUNT, null);
            assertThat(refused.statusCode()).as(refused.body()).isEqualTo(403);
            assertThat(json(refused).path("code").asString()).isEqualTo("session.reauthentication_required");
        }

        assertThat(accounts.findById(gm.id()).orElseThrow()).isEqualTo(before);
        assertThat(deletions.rows.values()).noneMatch(row -> row.ownerId().equals(gm.id()));
        assertThat(ledger.entries()).noneMatch(entry -> entry.accountId().equals(gm.id()));
        assertThat(get(later, "/api/v1/campaigns/current").statusCode()).isEqualTo(200);
        // A fresh sign-in may.
        Gm fresh = new Gm(gm.id(), googleSignIn(gm.sub()), gm.campaign(), gm.sub(), gm.username());
        assertThat(send(fresh, "DELETE", AccountController.ACCOUNT, null).statusCode()).isEqualTo(204);
    }

    // --- helpers

    private void material(Gm gm, String name, String state) {
        UUID materialId = Ids.newId();
        as(gm.id(), () -> {
            materials.insertMaterial(new MaterialRow(materialId, gm.id(),
                    TestMaterials.materialName(vault, materialId, gm.id(), name), START, "rulebook", null, null));
            materials.insertVersion(new VersionRow(Ids.newId(), gm.id(), materialId, state, "pdf", 10L, START, START));
            return null;
        });
    }

    private List<JobRow> jobsOf(UUID owner) {
        return jobs.rows.values().stream().filter(job -> job.ownerId().equals(owner)).toList();
    }

    private <T> T as(UUID owner, Supplier<T> work) {
        return OwnerContext.callAs(owner, () -> new TransactionTemplate(transactions).execute(status -> work.get()));
    }

    private Gm signUp() throws Exception {
        String sub = "mdel-" + UUID.randomUUID();
        return signUp(sub, "u" + sub.substring(sub.length() - 12).replace("-", "_"));
    }

    /** A first Google sign-in of {@code sub}, choosing {@code username}: a new account and its session. */
    private Gm signUp(String sub, String username) throws Exception {
        JsonNode started = json(anonymous("/api/v1/sign-in/google", null));
        Map<String, Object> callback = new LinkedHashMap<>();
        callback.put("attemptToken", started.path("attemptToken").asString());
        callback.put("state", state(started));
        callback.put("code", "stand-in." + sub + ".gm@example.test");
        assertThat(json(anonymous("/api/v1/sign-in/google/callback", callback)).path("outcome").asString())
                .isEqualTo("username_required");
        Map<String, Object> complete = new LinkedHashMap<>();
        complete.put("attemptToken", started.path("attemptToken").asString());
        complete.put("username", username);
        complete.put("termsAccepted", true);
        HttpResponse<String> response = anonymous("/api/v1/sign-in/complete", complete);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        AccountRow row = accounts.findByGoogleIdFingerprint(vault.fingerprint("account", "google_id", sub))
                .orElseThrow();
        String session = json(response).path("sessionToken").asString();
        // Story 10.5: a first sign-in creates no library; this is what the first-run guidance creates.
        StarterLibrary.create(uri(""), CREDENTIAL, session);
        HttpResponse<String> current = client.send(HttpRequest.newBuilder(uri("/api/v1/campaigns/current"))
                .header("Authorization", "Bearer " + CREDENTIAL).header("X-Session-Token", session).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        return new Gm(row.id(), session, UUID.fromString(json(current).path("id").asString()), sub, username);
    }

    /** Another Google sign-in of an existing account: a new session's token. */
    private String googleSignIn(String sub) throws Exception {
        JsonNode started = json(anonymous("/api/v1/sign-in/google", null));
        Map<String, Object> callback = new LinkedHashMap<>();
        callback.put("attemptToken", started.path("attemptToken").asString());
        callback.put("state", state(started));
        callback.put("code", "stand-in." + sub + ".gm@example.test");
        JsonNode answered = json(anonymous("/api/v1/sign-in/google/callback", callback));
        assertThat(answered.path("outcome").asString()).isEqualTo("signed_in");
        return answered.path("session").path("sessionToken").asString();
    }

    private static String state(JsonNode started) {
        for (String pair : URI.create(started.path("authorizationUrl").asString()).getRawQuery().split("&")) {
            String[] parts = pair.split("=", 2);
            if (parts[0].equals("state")) {
                return URLDecoder.decode(parts[1], StandardCharsets.UTF_8);
            }
        }
        throw new AssertionError("no state");
    }

    private HttpResponse<String> anonymous(String path, Map<String, Object> body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri(path)).header("Authorization", "Bearer " + CREDENTIAL);
        if (body == null) {
            request.POST(HttpRequest.BodyPublishers.noBody());
        } else {
            request.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(Gm gm, String path) throws Exception {
        return send(gm, "GET", path, null);
    }

    private HttpResponse<String> send(Gm gm, String method, String path, String body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri(path)).header("Authorization", "Bearer " + CREDENTIAL)
                .header("X-Session-Token", gm.session());
        if (body == null) {
            request.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            request.header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(body));
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private static JsonNode json(HttpResponse<String> response) {
        return JSON.readTree(response.body());
    }
}
