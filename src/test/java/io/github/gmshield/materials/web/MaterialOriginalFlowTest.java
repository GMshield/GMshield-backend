package io.github.gmshield.materials.web;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.gmshield.accounts.data.AccountRow;
import io.github.gmshield.accounts.data.InMemoryAccountStore;
import io.github.gmshield.materials.data.InMemoryMaterialStore;
import io.github.gmshield.materials.data.MaterialRow;
import io.github.gmshield.materials.data.VersionFileRow;
import io.github.gmshield.materials.data.VersionRow;
import io.github.gmshield.materials.service.TestMaterials;
import io.github.gmshield.shared.service.Ids;
import io.github.gmshield.shared.service.OwnerContext;
import io.github.gmshield.vault.service.FileStore;
import io.github.gmshield.vault.service.Vault;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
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
 * Story 8.6 part A without a database or Redis: every row of its I/O matrix through
 * {@code GET /api/v1/materials/{id}/original}. A ready PDF, a Markdown file, an image set's assembled PDF, a version
 * that needs review, a new version on its way (the ready one serves), a material with no original (404, and
 * {@code original: null} in its view), another account's material, a malformed id, and a signed-out visitor. The 2 GiB
 * stream is in {@code UploadIntegrationTest}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "GMSHIELD_MODE=test")
@ActiveProfiles({"test-mode", "unit"})
@Import(MaterialFlowStores.class)
class MaterialOriginalFlowTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String CREDENTIAL = "gmshield-test-mode-frontend-credential-not-a-secret";
    private static final Instant START = Instant.parse("2026-12-01T12:00:00Z");

    @Value("${local.server.port}")
    private int port;
    @Autowired
    private InMemoryAccountStore accounts;
    @Autowired
    private InMemoryMaterialStore materials;
    @Autowired
    private Vault vault;
    @Autowired
    private FileStore files;
    @Autowired
    private PlatformTransactionManager transactions;

    private final HttpClient client = HttpClient.newHttpClient();

    record Gm(UUID id, String session) {
    }

    @Test
    void aReadyPdfIsTheCleanedOriginalAsAnAttachmentNamedAfterTheMaterial() throws Exception {
        Gm gm = signUp();
        byte[] first = "%PDF-1.7\n1 0 obj".getBytes(StandardCharsets.US_ASCII);
        byte[] second = " endobj\n%%EOF".getBytes(StandardCharsets.US_ASCII);
        UUID material = material(gm, "Livro do Jogador", "ready", "pdf", START.minusSeconds(60));
        original(gm, version(gm, material), first, second);

        HttpResponse<byte[]> answer = download(gm, material.toString());
        assertThat(answer.statusCode()).isEqualTo(200);
        assertThat(answer.body()).isEqualTo(concat(first, second));
        assertThat(answer.headers().firstValue("Content-Type")).hasValue("application/pdf");
        assertThat(answer.headers().firstValueAsLong("Content-Length")).hasValue(first.length + second.length);
        assertThat(answer.headers().firstValue("Content-Disposition"))
                .hasValue("attachment; filename=\"Livro do Jogador.pdf\"; filename*=UTF-8''Livro%20do%20Jogador.pdf");
        assertThat(answer.headers().firstValue("Cache-Control")).hasValue("no-store");
        assertThat(answer.headers().firstValue("X-Content-Type-Options")).hasValue("nosniff");
        assertThat(answer.headers().firstValue("Accept-Ranges")).isEmpty();

        // The material's view names it; a list row never does.
        JsonNode view = json(get(gm, "/api/v1/materials/" + material));
        assertThat(view.path("original").path("format").asString()).isEqualTo("pdf");
        assertThat(view.path("original").path("sizeBytes").asLong()).isEqualTo(first.length + second.length);
        JsonNode list = json(get(gm, "/api/v1/materials"));
        assertThat(list.path("items").get(0).has("original")).isTrue();
        assertThat(list.path("items").get(0).path("original").isNull()).isTrue();
    }

    @Test
    void aMarkdownFileIsItsUnchangedBytesUnderItsOwnName() throws Exception {
        Gm gm = signUp();
        byte[] text = "# Notas\n\nA sessão começa às 20h.\n".getBytes(StandardCharsets.UTF_8);
        UUID material = material(gm, "notas.md", "ready", "markdown", START.minusSeconds(60));
        original(gm, version(gm, material), text);

        HttpResponse<byte[]> answer = download(gm, material.toString());
        assertThat(answer.statusCode()).isEqualTo(200);
        assertThat(answer.body()).isEqualTo(text);
        assertThat(answer.headers().firstValue("Content-Type").orElseThrow())
                .isEqualToIgnoringCase("text/markdown;charset=utf-8");
        assertThat(answer.headers().firstValue("Content-Disposition"))
                .hasValue("attachment; filename=\"notas.md\"; filename*=UTF-8''notas.md");
        assertThat(json(get(gm, "/api/v1/materials/" + material)).path("original").path("format").asString())
                .isEqualTo("markdown");

        UUID plain = material(gm, "diário", "ready", "txt", START.minusSeconds(30));
        original(gm, version(gm, plain), text);
        HttpResponse<byte[]> txt = download(gm, plain.toString());
        assertThat(txt.headers().firstValue("Content-Type").orElseThrow())
                .isEqualToIgnoringCase("text/plain;charset=utf-8");
        assertThat(txt.headers().firstValue("Content-Disposition"))
                .hasValue("attachment; filename=\"diario.txt\"; filename*=UTF-8''di%C3%A1rio.txt");
    }

    @Test
    void anImageSetIsItsAssembledPdfAndAVersionUnderReviewServesItsOwn() throws Exception {
        Gm gm = signUp();
        byte[] assembled = "%PDF-1.7 assembled".getBytes(StandardCharsets.US_ASCII);
        UUID set = material(gm, "Fotos da sessão", "ready", "images", START.minusSeconds(60));
        original(gm, version(gm, set), assembled);
        HttpResponse<byte[]> answer = download(gm, set.toString());
        assertThat(answer.statusCode()).isEqualTo(200);
        assertThat(answer.body()).isEqualTo(assembled);
        assertThat(answer.headers().firstValue("Content-Type")).hasValue("application/pdf");
        assertThat(answer.headers().firstValue("Content-Disposition"))
                .hasValue("attachment; filename=\"Fotos da sessao.pdf\"; filename*=UTF-8''Fotos%20da%20sess%C3%A3o.pdf");

        byte[] reviewed = "%PDF-1.7 reviewed".getBytes(StandardCharsets.US_ASCII);
        UUID review = material(gm, "Bestiário.pdf", "needs_review", "pdf", START.minusSeconds(30));
        original(gm, version(gm, review), reviewed);
        HttpResponse<byte[]> underReview = download(gm, review.toString());
        assertThat(underReview.statusCode()).isEqualTo(200);
        assertThat(underReview.body()).isEqualTo(reviewed);
        assertThat(underReview.headers().firstValue("Content-Disposition").orElseThrow())
                .startsWith("attachment; filename=\"Bestiario.pdf\";");
    }

    @Test
    void aNewVersionOnItsWayLeavesTheReadyOneServingAndNoOriginalIsNotFound() throws Exception {
        Gm gm = signUp();
        byte[] ready = "%PDF-1.7 v1".getBytes(StandardCharsets.US_ASCII);
        UUID material = material(gm, "Livro", "ready", "pdf", START.minusSeconds(120));
        original(gm, version(gm, material), ready);
        insertVersion(gm, material, "processing", "pdf", START.minusSeconds(60));

        HttpResponse<byte[]> answer = download(gm, material.toString());
        assertThat(answer.statusCode()).isEqualTo(200);
        assertThat(answer.body()).isEqualTo(ready);
        assertThat(json(get(gm, "/api/v1/materials/" + material)).path("state").asString()).isEqualTo("processing");

        // A first version still processing, or failed before its clean step: nothing to serve.
        for (String state : java.util.List.of("processing", "failed")) {
            UUID none = material(gm, "Sem original " + state, state, "pdf", START.minusSeconds(30));
            assertNotFound(download(gm, none.toString()));
            JsonNode view = json(get(gm, "/api/v1/materials/" + none));
            assertThat(view.has("original")).as(state).isTrue();
            assertThat(view.path("original").isNull()).as(state).isTrue();
        }
    }

    @Test
    void anotherAccountsMaterialAMalformedIdAndASignedOutVisitorLearnNothing() throws Exception {
        Gm owner = signUp();
        Gm other = signUp();
        UUID material = material(owner, "Segredo.pdf", "ready", "pdf", START.minusSeconds(60));
        original(owner, version(owner, material), "%PDF-1.7 secret".getBytes(StandardCharsets.US_ASCII));

        HttpResponse<byte[]> crossOwner = download(other, material.toString());
        HttpResponse<byte[]> unknown = download(other, Ids.newId().toString());
        assertNotFound(crossOwner);
        assertNotFound(unknown);
        assertThat(withoutTraceId(crossOwner)).isEqualTo(withoutTraceId(unknown));
        assertThat(new String(crossOwner.body(), StandardCharsets.UTF_8)).doesNotContain("Segredo");
        assertNotFound(download(owner, "abc"));

        HttpResponse<String> signedOut = client.send(HttpRequest.newBuilder(uri("/api/v1/materials/" + material
                        + "/original")).header("Authorization", "Bearer " + CREDENTIAL).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(signedOut.statusCode()).isEqualTo(401);
        assertThat(signedOut.body()).doesNotContain("Segredo").doesNotContain("PDF");
    }

    // --- helpers

    /** A material named {@code name} whose one version is in {@code state}, of {@code format}. */
    private UUID material(Gm gm, String name, String state, String format, Instant at) {
        UUID materialId = Ids.newId();
        Instant created = at.truncatedTo(ChronoUnit.MICROS);
        as(gm.id(), () -> {
            materials.insertMaterial(new MaterialRow(materialId, gm.id(),
                    TestMaterials.materialName(vault, materialId, gm.id(), name), created, "rulebook", null, null));
            materials.insertVersion(new VersionRow(Ids.newId(), gm.id(), materialId, state, format, 10L, created,
                    created));
            return null;
        });
        return materialId;
    }

    private void insertVersion(Gm gm, UUID materialId, String state, String format, Instant at) {
        Instant created = at.truncatedTo(ChronoUnit.MICROS);
        as(gm.id(), () -> {
            materials.insertVersion(new VersionRow(Ids.newId(), gm.id(), materialId, state, format, 10L, created,
                    created));
            return null;
        });
    }

    /** The material's only (first) version. */
    private UUID version(Gm gm, UUID materialId) {
        return materials.versions.values().stream().filter(row -> row.materialId().equals(materialId))
                .map(VersionRow::id).findFirst().orElseThrow();
    }

    /** Stores {@code pieces} as the version's cleaned original, one encrypted file piece each. */
    private void original(Gm gm, UUID versionId, byte[]... pieces) {
        UUID fileId = Ids.newId();
        long size = 0;
        for (int index = 0; index < pieces.length; index++) {
            files.writePiece(gm.id(), fileId, index, pieces[index]);
            size += pieces[index].length;
        }
        long total = size;
        as(gm.id(), () -> {
            materials.insertVersionFile(new VersionFileRow(Ids.newId(), gm.id(), versionId, fileId,
                    VersionFileRow.ORIGINAL, 1, 1, total, pieces.length, START));
            return null;
        });
    }

    private static byte[] concat(byte[] first, byte[] second) {
        byte[] both = new byte[first.length + second.length];
        System.arraycopy(first, 0, both, 0, first.length);
        System.arraycopy(second, 0, both, first.length, second.length);
        return both;
    }

    private <T> T as(UUID owner, Supplier<T> work) {
        return OwnerContext.callAs(owner, () -> new TransactionTemplate(transactions).execute(status -> work.get()));
    }

    private static void assertNotFound(HttpResponse<byte[]> answer) {
        assertThat(answer.statusCode()).isEqualTo(404);
        assertThat(JSON.readTree(answer.body()).path("code").asString()).isEqualTo("request.not_found");
        assertThat(answer.headers().firstValue("Content-Disposition")).isEmpty();
    }

    private static Map<String, Object> withoutTraceId(HttpResponse<byte[]> answer) {
        @SuppressWarnings("unchecked")
        Map<String, Object> fields = JSON.convertValue(JSON.readTree(answer.body()), Map.class);
        fields.remove("traceId");
        return fields;
    }

    private HttpResponse<byte[]> download(Gm gm, String id) throws Exception {
        return client.send(HttpRequest.newBuilder(uri("/api/v1/materials/" + id + "/original"))
                .header("Authorization", "Bearer " + CREDENTIAL).header("X-Session-Token", gm.session()).GET()
                .build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<String> get(Gm gm, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path)).header("Authorization", "Bearer " + CREDENTIAL)
                .header("X-Session-Token", gm.session()).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private Gm signUp() throws Exception {
        String sub = "morig-" + UUID.randomUUID();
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
        return new Gm(row.id(), json(response).path("sessionToken").asString());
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
