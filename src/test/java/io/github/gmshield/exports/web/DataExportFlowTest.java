package io.github.gmshield.exports.web;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.gmshield.accounts.data.AccountRow;
import io.github.gmshield.accounts.data.InMemoryAccountStore;
import io.github.gmshield.conversations.data.InMemoryConversationStore;
import io.github.gmshield.conversations.service.TestTurns;
import io.github.gmshield.exports.data.DataExportRow;
import io.github.gmshield.exports.data.InMemoryDataExportStore;
import io.github.gmshield.exports.service.DataExports;
import io.github.gmshield.jobs.data.MutableClock;
import io.github.gmshield.knowledge.data.InMemoryKnowledgeStore;
import io.github.gmshield.knowledge.data.InMemoryOntologyStore;
import io.github.gmshield.knowledge.data.InMemoryRecordStore;
import io.github.gmshield.knowledge.data.ProposalRow;
import io.github.gmshield.knowledge.data.RecordRow;
import io.github.gmshield.knowledge.data.RecordTypeRow;
import io.github.gmshield.knowledge.data.TermAliasRow;
import io.github.gmshield.knowledge.data.TermRow;
import io.github.gmshield.library.service.Library;
import io.github.gmshield.library.data.InMemoryLibraryStore;
import io.github.gmshield.library.data.RollRow;
import io.github.gmshield.library.web.StarterLibrary;
import io.github.gmshield.materials.data.InMemoryMaterialStore;
import io.github.gmshield.materials.data.MaterialRow;
import io.github.gmshield.materials.data.MaterialSystemRow;
import io.github.gmshield.materials.data.VersionFileRow;
import io.github.gmshield.materials.data.VersionRow;
import io.github.gmshield.materials.service.TestMaterials;
import io.github.gmshield.materials.web.MaterialFlowStores;
import io.github.gmshield.shared.service.Ids;
import io.github.gmshield.shared.service.OwnerContext;
import io.github.gmshield.vault.service.Binding;
import io.github.gmshield.vault.service.FileStore;
import io.github.gmshield.vault.service.Vault;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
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
 * Story 8.6 part B without a database or Redis: every row of the data export's I/O matrix (but the large archive, in
 * {@code DataExportIntegrationTest}) through its routes, with the in-memory stores and a moved clock; the passes and the
 * sweep are run by the test (the schedule is off in the unit profile). It shares the materials flow tests' context
 * ({@link MaterialFlowStores}).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "GMSHIELD_MODE=test")
@ActiveProfiles({"test-mode", "unit"})
@Import(MaterialFlowStores.class)
class DataExportFlowTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String CREDENTIAL = "gmshield-test-mode-frontend-credential-not-a-secret";
    private static final Instant START = Instant.parse("2026-12-01T12:00:00Z");
    /** A low-entropy password of at least 12 characters, not on the breached list, so Gitleaks reads no secret. */
    private static final String PHRASE = "Aaaa bbbb ccc1";
    private static final String ROLL = "{\"key\":\"%s\",\"formula\":\"2d6+%d\",\"results\":[4,5],"
            + "\"label\":\"Ataque %d\",\"rolledAt\":\"2026-12-01T11:00:00Z\"}";

    @Value("${local.server.port}")
    private int port;
    @Value("${gmshield.files.dir}")
    private Path filesDir;
    @Autowired
    private InMemoryAccountStore accounts;
    @Autowired
    private InMemoryMaterialStore materials;
    @Autowired
    private InMemoryConversationStore conversations;
    @Autowired
    private InMemoryLibraryStore library;
    @Autowired
    private InMemoryDataExportStore exportRows;
    @Autowired
    private InMemoryKnowledgeStore knowledge;
    @Autowired
    private InMemoryOntologyStore ontology;
    @Autowired
    private InMemoryRecordStore records;
    @Autowired
    private DataExports exports;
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

    @BeforeEach
    void start() {
        clock.set(START);
    }

    // --- the lifecycle

    @Test
    void aRequestPreparesAnExportThatTurnsReadyAndAnotherRequestWhilePreparingAnswersTheSameOne() throws Exception {
        Gm gm = signUp();
        assertNotFound(get(gm, "/api/v1/account/export"));

        HttpResponse<String> asked = post(gm, "/api/v1/account/export", "{\"language\":\"pt-BR\"}");
        assertThat(asked.statusCode()).as(asked.body()).isEqualTo(202);
        assertThat(asked.headers().firstValue("Cache-Control")).hasValue("no-store");
        JsonNode preparing = json(asked);
        assertThat(preparing.path("state").asString()).isEqualTo("preparing");
        assertThat(preparing.path("requestedAt").asString()).isEqualTo(START.toString());
        assertThat(preparing.path("expiresAt").asString()).isEqualTo(START.plus(Duration.ofHours(24)).toString());
        assertThat(preparing.path("readyAt").isNull()).isTrue();
        assertThat(preparing.path("sizeBytes").isNull()).isTrue();

        // Asked again while preparing: the same export.
        HttpResponse<String> again = post(gm, "/api/v1/account/export", null);
        assertThat(again.statusCode()).isEqualTo(202);
        assertThat(json(again).path("id").asString()).isEqualTo(preparing.path("id").asString());
        JsonNode read = json(get(gm, "/api/v1/account/export"));
        assertThat(read.path("state").asString()).isEqualTo("preparing");
        // Not ready yet: nothing to download.
        assertNotFound(download(gm, preparing.path("id").asString()));

        clock.advance(Duration.ofSeconds(5));
        exports.sweep();

        HttpResponse<String> readyAnswer = get(gm, "/api/v1/account/export");
        assertThat(readyAnswer.headers().firstValue("Cache-Control")).hasValue("no-store");
        JsonNode ready = json(readyAnswer);
        assertThat(ready.path("id").asString()).isEqualTo(preparing.path("id").asString());
        assertThat(ready.path("state").asString()).isEqualTo("ready");
        assertThat(ready.path("readyAt").asString()).isEqualTo(START.plusSeconds(5).toString());
        assertThat(ready.path("expiresAt").asString()).isEqualTo(START.plus(Duration.ofHours(24)).toString());
        assertThat(ready.path("sizeBytes").asLong()).isPositive();
    }

    @Test
    void aRequestWhenReadyOrFailedReplacesItsFileAndRow() throws Exception {
        Gm gm = signUp();
        UUID first = UUID.fromString(json(post(gm, "/api/v1/account/export", null)).path("id").asString());
        exports.sweep();
        DataExportRow ready = exportRows.find(gm.id()).orElseThrow();
        assertThat(ready.state()).isEqualTo("ready");
        assertThat(files.fileExists(gm.id(), ready.fileId())).isTrue();

        clock.advance(Duration.ofMinutes(1));
        JsonNode replaced = json(post(gm, "/api/v1/account/export", "{\"language\":\"en\"}"));
        assertThat(replaced.path("state").asString()).isEqualTo("preparing");
        assertThat(replaced.path("id").asString()).isNotEqualTo(first.toString());
        assertThat(files.fileExists(gm.id(), ready.fileId())).isFalse();
        assertThat(exportRows.rows).doesNotContainKey(first);
        assertNotFound(download(gm, first.toString()));

        // The new one is in English.
        exports.sweep();
        Map<String, byte[]> archive = unzip(download(gm, replaced.path("id").asString()).body());
        assertThat(archive).containsKey("README.md").doesNotContainKey("LEIA-ME.md");

        // A language not offered is refused, and nothing changes.
        HttpResponse<String> refused = post(gm, "/api/v1/account/export", "{\"language\":\"fr\"}");
        assertThat(refused.statusCode()).isEqualTo(400);
        assertThat(json(refused).path("code").asString()).isEqualTo("request.invalid");
    }

    @Test
    void anArchiveHoldsEveryArtifactVersionTurnMaterialAndRollButNothingSharedInAndOneDownloadRemovesIt()
            throws Exception {
        Gm gm = signUp();
        UUID system = UUID.fromString(json(get(gm, "/api/v1/campaigns/current")).path("system").path("id")
                .asString());
        HttpResponse<String> second = post(gm, "/api/v1/campaigns", "{\"systemId\":\"" + system
                + "\",\"name\":\"Mesa: de sexta?\"}");
        assertThat(second.statusCode()).as(second.body()).isEqualTo(201);
        UUID otherCampaign = UUID.fromString(json(second).path("id").asString());

        // An artifact of three versions, shared into the second campaign.
        HttpResponse<String> created = post(gm, "/api/v1/campaigns/" + gm.campaign() + "/artifacts",
                "{\"recordType\":\"item\",\"name\":\"Espada/Longa\",\"fields\":[{\"name\":\"Dano\",\"value\":\"1d8\"}],"
                        + "\"content\":\"# Lâmina antiga\"}");
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        String artifact = json(created).path("id").asString();
        for (int version = 1; version <= 2; version++) {
            HttpResponse<String> edited = send(gm, "PATCH", "/api/v1/campaigns/" + gm.campaign() + "/artifacts/"
                    + artifact, "{\"version\":" + version + ",\"recordType\":\"item\",\"name\":\"Espada/Longa\","
                    + "\"fields\":[{\"name\":\"Dano\",\"value\":\"1d" + (8 + 2 * version) + "\"}],\"content\":\"v"
                    + (version + 1) + "\"}");
            assertThat(edited.statusCode()).as(edited.body()).isEqualTo(200);
        }
        HttpResponse<String> shared = send(gm, "PUT", "/api/v1/campaigns/" + gm.campaign() + "/artifacts/" + artifact
                + "/sharing", "{\"campaignIds\":[\"" + otherCampaign + "\"]}");
        assertThat(shared.statusCode()).as(shared.body()).isEqualTo(200);
        // Contract 1.99.0: valid for its whole system too, it is still exported once, under its own campaign.
        HttpResponse<String> wide = send(gm, "PUT", "/api/v1/campaigns/" + gm.campaign() + "/artifacts/" + artifact
                + "/scope", "{\"scope\":\"system\"}");
        assertThat(wide.statusCode()).as(wide.body()).isEqualTo(200);
        assertThat(json(get(gm, "/api/v1/campaigns/" + otherCampaign + "/artifacts")).path("total").asLong())
                .isEqualTo(1);

        // A conversation of 250 turns in the second campaign.
        UUID conversation = as(gm.id(), () -> TestTurns.conversation(conversations, gm.id(), otherCampaign,
                "questions", START.minusSeconds(1000)));
        for (int i = 0; i < 250; i++) {
            int number = i;
            as(gm.id(), () -> TestTurns.answered(conversations, vault, gm.id(), conversation, "Pergunta " + number,
                    "Resposta " + number, START.minusSeconds(900 - number)));
        }

        // Three materials, one with a cleaned original.
        UUID withOriginal = material(gm, "Livro do Jogador.pdf", "ready", "pdf", START.minusSeconds(300));
        original(gm, versionOf(withOriginal), "%PDF-1.7 livro".getBytes(StandardCharsets.US_ASCII));
        material(gm, "Notas.md", "processing", "markdown", START.minusSeconds(200));
        material(gm, "Fotos", "failed", "images", START.minusSeconds(100));

        // Five rolls in the first campaign's Shield.
        String shield = json(get(gm, "/api/v1/campaigns/" + gm.campaign() + "/shields")).path("items").get(0)
                .path("id").asString();
        for (int i = 0; i < 5; i++) {
            HttpResponse<String> rolled = post(gm, "/api/v1/campaigns/" + gm.campaign() + "/shields/" + shield
                    + "/rolls", ROLL.formatted(UUID.randomUUID(), i + 1, i));
            assertThat(rolled.statusCode()).as(rolled.body()).isEqualTo(201);
        }

        // The second campaign has no Shield (as a campaign from before Story 6.1): the export, which reads the Shields
        // for the rolls, must not make one.
        library.shields.values().removeIf(row -> row.campaignId().equals(otherCampaign));
        String id = json(post(gm, "/api/v1/account/export", null)).path("id").asString();
        assertThat(exports.sweep()).isPositive();
        assertThat(library.shields.values()).noneMatch(row -> row.campaignId().equals(otherCampaign));
        JsonNode view = json(get(gm, "/api/v1/account/export"));
        assertThat(view.path("state").asString()).isEqualTo("ready");

        HttpResponse<byte[]> answer = download(gm, id);
        assertThat(answer.statusCode()).isEqualTo(200);
        assertThat(answer.headers().firstValue("Content-Type")).hasValue("application/zip");
        assertThat(answer.headers().firstValueAsLong("Content-Length")).hasValue(view.path("sizeBytes").asLong());
        assertThat(answer.body()).hasSize((int) view.path("sizeBytes").asLong());
        assertThat(answer.headers().firstValue("Content-Disposition")).hasValue(
                "attachment; filename=\"gmshield-export-2026-12-01.zip\"; filename*=UTF-8''gmshield-export-2026-12-01.zip");
        assertThat(answer.headers().firstValue("Cache-Control")).hasValue("no-store");
        assertThat(answer.headers().firstValue("X-Content-Type-Options")).hasValue("nosniff");
        assertThat(answer.headers().firstValue("Accept-Ranges")).isEmpty();

        Map<String, byte[]> archive = unzip(answer.body());
        assertThat(archive).containsKeys("LEIA-ME.md", "artifacts.json", "conversations.json", "materials.json",
                "rolls.json");
        // The artifact's three versions as Markdown, under safe names; nothing under the campaign it is shared into.
        List<String> markdown = archive.keySet().stream().filter(name -> name.endsWith(".md")
                && name.startsWith("artifacts/")).sorted().toList();
        assertThat(markdown).containsExactly("artifacts/Primeira campanha/Espada_Longa/v1.md",
                "artifacts/Primeira campanha/Espada_Longa/v2.md", "artifacts/Primeira campanha/Espada_Longa/v3.md");
        String v1 = text(archive, "artifacts/Primeira campanha/Espada_Longa/v1.md");
        assertThat(v1).startsWith("# Espada/Longa").contains("1d8").contains("\\# Lâmina antiga");
        assertThat(text(archive, "artifacts/Primeira campanha/Espada_Longa/v3.md")).contains("1d12").contains("v3");

        JsonNode artifacts = JSON.readTree(archive.get("artifacts.json"));
        assertThat(artifacts.size()).isEqualTo(1);
        JsonNode sword = artifacts.get(0);
        assertThat(sword.path("id").asString()).isEqualTo(artifact);
        assertThat(sword.path("campaign").path("id").asString()).isEqualTo(gm.campaign().toString());
        assertThat(sword.path("campaign").path("name").asString()).isEqualTo("Primeira campanha");
        assertThat(sword.path("system").path("id").asString()).isEqualTo(system.toString());
        assertThat(sword.path("system").path("name").asString()).isNotBlank();
        assertThat(sword.path("currentVersion").asInt()).isEqualTo(3);
        assertThat(sword.path("versions").size()).isEqualTo(3);
        for (int i = 0; i < 3; i++) {
            JsonNode version = sword.path("versions").get(i);
            assertThat(version.path("number").asInt()).isEqualTo(i + 1);
            assertThat(version.path("file").asString())
                    .isEqualTo("artifacts/Primeira campanha/Espada_Longa/v" + (i + 1) + ".md");
            assertThat(Instant.parse(version.path("createdAt").asString())).isNotNull();
        }
        assertThat(sword.path("versions").get(0).path("fields").get(0).path("value").asString()).isEqualTo("1d8");
        assertThat(sword.path("versions").get(2).path("content").asString()).isEqualTo("v3");

        JsonNode conversationsJson = JSON.readTree(archive.get("conversations.json"));
        assertThat(conversationsJson.size()).isEqualTo(1);
        JsonNode talk = conversationsJson.get(0);
        assertThat(talk.path("id").asString()).isEqualTo(conversation.toString());
        assertThat(talk.path("campaign").path("name").asString()).isEqualTo("Mesa: de sexta?");
        assertThat(talk.path("area").asString()).isEqualTo("questions");
        assertThat(talk.path("turns").size()).isEqualTo(250);
        assertThat(talk.path("turns").get(0).path("question").asString()).isEqualTo("Pergunta 0");
        assertThat(talk.path("turns").get(249).path("question").asString()).isEqualTo("Pergunta 249");
        assertThat(talk.path("turns").get(249).path("answer").asString()).isEqualTo("Resposta 249");
        assertThat(talk.path("turns").get(0).path("references").isArray()).isTrue();
        assertThat(Instant.parse(talk.path("turns").get(0).path("askedAt").asString()))
                .isEqualTo(START.minusSeconds(900));

        JsonNode materialsJson = JSON.readTree(archive.get("materials.json"));
        assertThat(materialsJson.size()).isEqualTo(3);
        List<String> names = new ArrayList<>();
        materialsJson.forEach(item -> names.add(item.path("name").asString()));
        assertThat(names).containsExactlyInAnyOrder("Livro do Jogador.pdf", "Notas.md", "Fotos");
        for (JsonNode item : materialsJson) {
            boolean downloadable = item.path("id").asString().equals(withOriginal.toString());
            assertThat(item.path("originalDownloadable").asBoolean()).as(item.toString()).isEqualTo(downloadable);
            assertThat(item.has("format")).isTrue();
        }
        String readme = text(archive, "LEIA-ME.md");
        assertThat(readme).contains("Baixar original").contains("Livro do Jogador.pdf: original disponível")
                .contains("Notas.md: sem original para baixar");

        JsonNode rolls = JSON.readTree(archive.get("rolls.json"));
        assertThat(rolls.size()).isEqualTo(5);
        assertThat(rolls.get(0).path("formula").asString()).isEqualTo("2d6+1");
        assertThat(rolls.get(0).path("total").asLong()).isEqualTo(10);
        assertThat(rolls.get(0).path("shield").path("id").asString()).isEqualTo(shield);
        assertThat(rolls.get(0).path("campaign").path("name").asString()).isEqualTo("Primeira campanha");
        assertThat(rolls.get(0).path("system").path("id").asString()).isEqualTo(system.toString());

        // No page text, passage or original inside.
        assertThat(archive.keySet()).noneMatch(name -> name.endsWith(".pdf"));

        // Delivered: the file and the row are gone, and a second download is not found. The server removes them once it
        // has written the last byte, which the client may read first, so wait for it.
        waitUntil(() -> exportRows.rows.values().stream().noneMatch(row -> row.ownerId().equals(gm.id())));
        assertNotFound(download(gm, id));
        assertNotFound(get(gm, "/api/v1/account/export"));
    }

    @Test
    void anEmptyLibraryGivesEmptyLists() throws Exception {
        Gm gm = signUp();
        String id = json(post(gm, "/api/v1/account/export", null)).path("id").asString();
        exports.sweep();
        Map<String, byte[]> archive = unzip(download(gm, id).body());
        for (String list : List.of("artifacts.json", "conversations.json", "materials.json", "rolls.json",
                "records.json")) {
            JsonNode read = JSON.readTree(archive.get(list));
            assertThat(read.isArray()).as(list).isTrue();
            assertThat(read.size()).as(list).isZero();
        }
        assertThat(text(archive, "LEIA-ME.md")).contains("Você não tem materiais.").contains("`account.json`")
                .contains("`systems.json`").contains("`campaigns.json`").contains("`records.json`");
        // The starter system and campaign, with nothing approved, corrected or switched off.
        JsonNode systems = JSON.readTree(archive.get("systems.json"));
        assertThat(systems.size()).isEqualTo(1);
        assertThat(systems.get(0).path("recordTypes").size()).isZero();
        assertThat(systems.get(0).path("terms").size()).isZero();
        JsonNode campaigns = JSON.readTree(archive.get("campaigns.json"));
        assertThat(campaigns.size()).isEqualTo(1);
        assertThat(campaigns.get(0).path("id").asString()).isEqualTo(gm.campaign().toString());
        assertThat(campaigns.get(0).path("archived").asBoolean()).isFalse();
        assertThat(campaigns.get(0).path("scope").path("materialsOff").size()).isZero();
        // A Google account: its methods, no language or theme chosen yet.
        JsonNode account = JSON.readTree(archive.get("account.json"));
        assertThat(account.path("username").asString()).isNotBlank();
        assertThat(account.path("email").asString()).endsWith("@example.test");
        assertThat(account.path("signInMethods").toString()).isEqualTo("[\"google\"]");
        assertThat(account.path("tier").asString()).isEqualTo("ordinary");
    }

    @Test
    void aCutDownloadKeepsTheExportReady() throws Exception {
        Gm gm = signUp();
        // A ready export of 24 MiB, more than the connection holds, written straight into the file store.
        UUID exportId = Ids.newId();
        UUID fileId = Ids.newId();
        byte[] piece = new byte[4 * 1024 * 1024];
        new java.util.Random(7).nextBytes(piece);
        for (int index = 0; index < 6; index++) {
            files.writePiece(gm.id(), fileId, index, piece);
        }
        exportRows.rows.put(exportId, new DataExportRow(exportId, gm.id(), "ready", "pt-BR", fileId,
                6L * piece.length, 6, START, START, START.plus(Duration.ofHours(24))));

        try (Socket socket = new Socket("127.0.0.1", port)) {
            OutputStream out = socket.getOutputStream();
            out.write(("GET /api/v1/account/exports/" + exportId + "/file HTTP/1.1\r\nHost: 127.0.0.1\r\n"
                    + "Authorization: Bearer " + CREDENTIAL + "\r\nX-Session-Token: " + gm.session() + "\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            out.flush();
            InputStream in = socket.getInputStream();
            byte[] head = in.readNBytes(1024);
            assertThat(new String(head, StandardCharsets.ISO_8859_1)).startsWith("HTTP/1.1 200");
        }

        // Still ready: the whole archive downloads after the cut, then it is gone.
        HttpResponse<byte[]> whole = download(gm, exportId.toString());
        assertThat(whole.statusCode()).isEqualTo(200);
        assertThat(whole.body()).hasSize(6 * piece.length);
        assertThat(java.util.Arrays.copyOfRange(whole.body(), 5 * piece.length, 6 * piece.length)).isEqualTo(piece);
        waitUntil(() -> !exportRows.rows.containsKey(exportId));
        assertThat(files.fileExists(gm.id(), fileId)).isFalse();
        assertNotFound(download(gm, exportId.toString()));
    }

    @Test
    void aHeadAnswersTheHeadersOnlyAndRemovesNothing() throws Exception {
        Gm gm = signUp();
        String id = json(post(gm, "/api/v1/account/export", null)).path("id").asString();
        exports.sweep();
        long size = exportRows.find(gm.id()).orElseThrow().sizeBytes();

        HttpResponse<byte[]> head = client.send(HttpRequest.newBuilder(uri("/api/v1/account/exports/" + id + "/file"))
                .header("Authorization", "Bearer " + CREDENTIAL).header("X-Session-Token", gm.session())
                .method("HEAD", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofByteArray());
        assertThat(head.statusCode()).isEqualTo(200);
        assertThat(head.headers().firstValueAsLong("Content-Length")).hasValue(size);
        assertThat(head.body()).isEmpty();
        assertThat(exportRows.find(gm.id())).isPresent();
        assertThat(download(gm, id).body()).hasSize((int) size);
    }

    @Test
    void theSweepRemovesAnExportPastItsTime() throws Exception {
        Gm gm = signUp();
        String id = json(post(gm, "/api/v1/account/export", null)).path("id").asString();
        exports.sweep();
        UUID fileId = exportRows.find(gm.id()).orElseThrow().fileId();

        clock.advance(Duration.ofHours(24).minusSeconds(1));
        assertThat(json(get(gm, "/api/v1/account/export")).path("state").asString()).isEqualTo("ready");
        exports.sweep();
        assertThat(exportRows.find(gm.id())).isPresent();
        clock.advance(Duration.ofSeconds(1));
        // Past its time it is not found at once, before the sweep removes it (the session has ended by then too: the
        // service answers for the owner).
        assertThat(OwnerContext.callAs(gm.id(), () -> exports.download(UUID.fromString(id)))).isEmpty();
        assertThat(OwnerContext.callAs(gm.id(), () -> exports.current())).isEmpty();
        exports.sweep();
        assertThat(exportRows.find(gm.id())).isEmpty();
        assertThat(files.fileExists(gm.id(), fileId)).isFalse();
    }

    @Test
    void anotherAccountAnUnknownOrMalformedIdAndASignedOutVisitorLearnNothing() throws Exception {
        Gm owner = signUp();
        Gm other = signUp();
        String id = json(post(owner, "/api/v1/account/export", null)).path("id").asString();
        exports.sweep();

        HttpResponse<byte[]> crossOwner = download(other, id);
        HttpResponse<byte[]> unknown = download(other, Ids.newId().toString());
        assertNotFound(crossOwner);
        assertNotFound(unknown);
        assertThat(withoutTraceId(crossOwner)).isEqualTo(withoutTraceId(unknown));
        assertNotFound(download(owner, "abc"));
        assertNotFound(get(other, "/api/v1/account/export"));

        for (HttpRequest request : List.of(
                HttpRequest.newBuilder(uri("/api/v1/account/exports/" + id + "/file"))
                        .header("Authorization", "Bearer " + CREDENTIAL).GET().build(),
                HttpRequest.newBuilder(uri("/api/v1/account/export"))
                        .header("Authorization", "Bearer " + CREDENTIAL).GET().build(),
                HttpRequest.newBuilder(uri("/api/v1/account/export"))
                        .header("Authorization", "Bearer " + CREDENTIAL).POST(HttpRequest.BodyPublishers.noBody())
                        .build())) {
            HttpResponse<String> signedOut = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(signedOut.statusCode()).isEqualTo(401);
            assertThat(json(signedOut).path("code").asString()).isEqualTo("session.required");
        }
        // The owner's export is untouched by all of it.
        assertThat(download(owner, id).statusCode()).isEqualTo(200);
    }

    @Test
    void aPassAfterARestartRemovesThePartialFileAndStartsOver() throws Exception {
        Gm gm = signUp();
        UUID exportId = Ids.newId();
        UUID partial = Ids.newId();
        files.writePiece(gm.id(), partial, 0, "PK partial".getBytes(StandardCharsets.US_ASCII));
        exportRows.rows.put(exportId, new DataExportRow(exportId, gm.id(), "preparing", "pt-BR", partial, null,
                null, START, null, START.plus(Duration.ofHours(24))));

        exports.sweep();

        DataExportRow row = exportRows.find(gm.id()).orElseThrow();
        assertThat(row.state()).isEqualTo("ready");
        assertThat(row.fileId()).isNotEqualTo(partial);
        assertThat(files.fileExists(gm.id(), partial)).isFalse();
        assertThat(unzip(download(gm, exportId.toString()).body())).containsKey("LEIA-ME.md");
    }

    @Test
    void aReadThatFailsMarksTheExportFailedKeepsNoFileAndAskingAgainStartsOver() throws Exception {
        Gm gm = signUp();
        // A stored roll that no longer decrypts.
        RollRow broken = new RollRow(Ids.newId(), gm.id(), Ids.newId(), Ids.newId(), new byte[] {1, 2, 3}, START,
                START);
        library.rolls.put(broken.id(), broken);
        try {
            String id = json(post(gm, "/api/v1/account/export", null)).path("id").asString();
            exports.sweep();

            JsonNode failed = json(get(gm, "/api/v1/account/export"));
            assertThat(failed.path("id").asString()).isEqualTo(id);
            assertThat(failed.path("state").asString()).isEqualTo("failed");
            assertThat(failed.path("sizeBytes").isNull()).isTrue();
            assertThat(exportRows.find(gm.id()).orElseThrow().fileId()).isNull();
            Path owned = filesDir.resolve(gm.id().toString());
            assertThat(!Files.isDirectory(owned) || isEmpty(owned)).as("no file kept").isTrue();
            assertNotFound(download(gm, id));
        } finally {
            library.rolls.remove(broken.id());
        }

        JsonNode again = json(post(gm, "/api/v1/account/export", null));
        assertThat(again.path("state").asString()).isEqualTo("preparing");
        exports.sweep();
        assertThat(json(get(gm, "/api/v1/account/export")).path("state").asString()).isEqualTo("ready");
    }

    // --- what the user typed in (Story 8.6 part C)

    @Test
    void anArchiveHoldsTheAccountSystemsCampaignsCorrectedRecordsOverridesAndSavedAnswers() throws Exception {
        Both both = both();
        Gm gm = both.gm();
        HttpResponse<String> preferences = send(gm, "PATCH", "/api/v1/account/preferences",
                "{\"language\":\"en\",\"theme\":\"dark\"}");
        assertThat(preferences.statusCode()).as(preferences.body()).isEqualTo(204);

        // A system with an edition and a description, two campaigns in it.
        JsonNode systemMade = json(post(gm, "/api/v1/systems", "{\"name\":\"Tormenta\",\"edition\":\"20\","
                + "\"description\":\"Regras da casa\"}"));
        UUID system = UUID.fromString(systemMade.path("id").asString());
        UUID table = UUID.fromString(json(post(gm, "/api/v1/campaigns", "{\"systemId\":\"" + system
                + "\",\"name\":\"Mesa de quinta\"}")).path("id").asString());
        UUID archived = UUID.fromString(json(post(gm, "/api/v1/campaigns", "{\"systemId\":\"" + system
                + "\",\"name\":\"Mesa antiga\"}")).path("id").asString());

        // Two books of the system, ready; the first read 6 records, one of them corrected.
        UUID book = material(gm, "Livro Básico.pdf", "ready", "pdf", START.minusSeconds(500));
        UUID other = material(gm, "Bestiário.pdf", "ready", "pdf", START.minusSeconds(400));
        attach(gm, book, system);
        attach(gm, other, system);
        UUID version = versionOf(book);
        UUID corrected = null;
        for (int i = 0; i < 6; i++) {
            UUID id = record(gm, version, i, "Registro " + i, i == 0);
            if (i == 0) {
                corrected = id;
            }
        }

        // Two approved record types and three terms (one with an alias), from the first book.
        UUID proposal = proposal(gm, system, book, version);
        UUID potion = approvedType(gm, system, "Poção", "pocao", proposal);
        UUID trap = approvedType(gm, system, "Armadilha", "armadilha", proposal);
        List<UUID> termIds = new ArrayList<>();
        for (String name : List.of("PV", "PM", "CD")) {
            termIds.add(term(gm, system, name, "Definição de " + name, proposal));
        }
        alias(gm, system, termIds.getFirst(), "Pontos de Vida", proposal);

        // An artifact of the first campaign overriding the corrected record.
        HttpResponse<String> made = post(gm, "/api/v1/campaigns/" + table + "/artifacts",
                "{\"recordType\":\"spell\",\"name\":\"Minha Bola de Fogo\",\"fields\":[],\"content\":\"\"}");
        assertThat(made.statusCode()).as(made.body()).isEqualTo(201);
        String artifact = json(made).path("id").asString();
        HttpResponse<String> marked = send(gm, "PUT", "/api/v1/campaigns/" + table + "/artifacts/" + artifact
                + "/override", "{\"recordId\":\"" + corrected + "\"}");
        assertThat(marked.statusCode()).as(marked.body()).isEqualTo(200);

        // The second campaign: a party of 4 at level 5, the second book off, then archived.
        HttpResponse<String> party = send(gm, "PUT", "/api/v1/campaigns/" + archived + "/party",
                "{\"version\":0,\"size\":4,\"level\":5}");
        assertThat(party.statusCode()).as(party.body()).isEqualTo(200);
        HttpResponse<String> scope = send(gm, "PUT", "/api/v1/campaigns/" + archived + "/scope",
                "{\"version\":0,\"campaignTier\":true,\"systemTier\":true,\"otherTier\":true,"
                        + "\"modelKnowledge\":true,\"materialsOff\":[\"" + other + "\"]}");
        assertThat(scope.statusCode()).as(scope.body()).isEqualTo(200);
        long campaignVersion = json(get(gm, "/api/v1/campaigns/" + archived)).path("version").asLong();
        HttpResponse<String> archiving = send(gm, "PATCH", "/api/v1/campaigns/" + archived,
                "{\"version\":" + campaignVersion + ",\"archived\":true}");
        assertThat(archiving.statusCode()).as(archiving.body()).isEqualTo(200);

        // A saved answer and one not saved.
        UUID conversation = as(gm.id(), () -> TestTurns.conversation(conversations, gm.id(), table, "questions",
                START.minusSeconds(100)));
        UUID saved = as(gm.id(), () -> TestTurns.answered(conversations, vault, gm.id(), conversation, "Salva?",
                "Sim", START.minusSeconds(90)));
        as(gm.id(), () -> TestTurns.answered(conversations, vault, gm.id(), conversation, "Não salva?", "Não",
                START.minusSeconds(80)));
        // Saved as the bookmark route saves it (the stored test turn has no finished job for the route's check).
        assertThat(as(gm.id(), () -> conversations.markBookmarked(saved, START))).isTrue();

        String id = json(post(gm, "/api/v1/account/export", "{\"language\":\"en\"}")).path("id").asString();
        exports.sweep();
        HttpResponse<byte[]> answer = download(gm, id);
        assertThat(answer.statusCode()).isEqualTo(200);
        Map<String, byte[]> archive = unzip(answer.body());
        assertThat(archive).containsKeys("README.md", "account.json", "systems.json", "campaigns.json",
                "records.json");

        // account.json: both methods, the stored language and theme; no credential.
        String accountText = text(archive, "account.json");
        JsonNode account = JSON.readTree(accountText);
        assertThat(account.path("username").asString()).isEqualTo(both.username());
        assertThat(account.path("email").asString()).isEqualTo(both.email());
        assertThat(account.path("signInMethods").toString()).isEqualTo("[\"password\",\"google\"]");
        assertThat(account.path("tier").asString()).isEqualTo("ordinary");
        assertThat(account.path("language").asString()).isEqualTo("en");
        assertThat(account.path("theme").asString()).isEqualTo("dark");
        assertThat(account.propertyNames()).containsExactly("username", "email", "signInMethods", "tier", "language",
                "theme");
        AccountRow row = accounts.findById(gm.id()).orElseThrow();
        assertThat(accountText).doesNotContain(row.passwordHash()).doesNotContain(both.sub());

        // systems.json: the two approved types (no core one), three terms, the edition and the description.
        JsonNode tormenta = null;
        for (JsonNode item : JSON.readTree(archive.get("systems.json"))) {
            if (item.path("id").asString().equals(system.toString())) {
                tormenta = item;
            }
        }
        assertThat(tormenta).isNotNull();
        assertThat(tormenta.path("name").asString()).isEqualTo("Tormenta");
        assertThat(tormenta.path("edition").asString()).isEqualTo("20");
        assertThat(tormenta.path("description").asString()).isEqualTo("Regras da casa");
        JsonNode types = tormenta.path("recordTypes");
        assertThat(types.size()).isEqualTo(2);
        assertThat(List.of(types.get(0).path("id").asString(), types.get(1).path("id").asString()))
                .containsExactlyInAnyOrder(potion.toString(), trap.toString());
        for (JsonNode type : types) {
            assertThat(type.path("origin").path("material").path("id").asString()).isEqualTo(book.toString());
            assertThat(type.path("origin").path("material").path("name").asString()).isEqualTo("Livro Básico.pdf");
            assertThat(type.path("key").asString()).isIn("pocao", "armadilha");
        }
        JsonNode terms = tormenta.path("terms");
        assertThat(terms.size()).isEqualTo(3);
        JsonNode pv = null;
        for (JsonNode term : terms) {
            if (term.path("name").asString().equals("PV")) {
                pv = term;
            }
        }
        assertThat(pv).isNotNull();
        assertThat(pv.path("definition").asString()).isEqualTo("Definição de PV");
        assertThat(pv.path("aliases").toString()).isEqualTo("[\"Pontos de Vida\"]");
        assertThat(pv.path("origin").path("material").path("id").asString()).isEqualTo(book.toString());

        // campaigns.json: the archived campaign with its party and the second book off.
        JsonNode old = null;
        for (JsonNode item : JSON.readTree(archive.get("campaigns.json"))) {
            if (item.path("id").asString().equals(archived.toString())) {
                old = item;
            }
        }
        assertThat(old).isNotNull();
        assertThat(old.path("name").asString()).isEqualTo("Mesa antiga");
        assertThat(old.path("archived").asBoolean()).isTrue();
        assertThat(old.path("partySize").asInt()).isEqualTo(4);
        assertThat(old.path("partyLevel").asInt()).isEqualTo(5);
        assertThat(old.path("system").path("id").asString()).isEqualTo(system.toString());
        assertThat(old.path("scope").path("materialsOff").size()).isEqualTo(1);
        assertThat(old.path("scope").path("materialsOff").get(0).path("id").asString()).isEqualTo(other.toString());
        assertThat(old.path("scope").path("materialsOff").get(0).path("name").asString()).isEqualTo("Bestiário.pdf");
        assertThat(old.path("scope").path("campaignTier").asBoolean()).isTrue();
        assertThat(old.path("scope").path("systemTier").asBoolean()).isTrue();
        assertThat(old.path("scope").path("otherTier").asBoolean()).isTrue();
        assertThat(old.path("scope").path("modelKnowledge").asBoolean()).isTrue();
        // The first campaign keeps the starting settings.
        JsonNode first = null;
        for (JsonNode item : JSON.readTree(archive.get("campaigns.json"))) {
            if (item.path("id").asString().equals(table.toString())) {
                first = item;
            }
        }
        assertThat(first).isNotNull();
        assertThat(first.path("scope").path("otherTier").asBoolean()).isFalse();
        assertThat(first.path("scope").path("modelKnowledge").asBoolean()).isFalse();

        // records.json: only the corrected record, with its first type and when it was corrected.
        JsonNode recordsJson = JSON.readTree(archive.get("records.json"));
        assertThat(recordsJson.size()).isEqualTo(1);
        JsonNode fixed = recordsJson.get(0);
        assertThat(fixed.path("id").asString()).isEqualTo(corrected.toString());
        assertThat(fixed.path("name").asString()).isEqualTo("Registro 0");
        assertThat(fixed.path("recordType").asString()).isEqualTo("spell");
        assertThat(fixed.path("recordTypeName").asString()).isEqualTo("Spell");
        assertThat(fixed.path("extractedType").asString()).isEqualTo("item");
        assertThat(fixed.path("correctedAt").asString()).isEqualTo(START.minusSeconds(60).toString());
        assertThat(fixed.path("fields").get(0).path("value").asString()).isEqualTo("Valor 0");
        assertThat(fixed.path("system").path("id").asString()).isEqualTo(system.toString());

        // artifacts.json names the overridden record.
        JsonNode overriding = JSON.readTree(archive.get("artifacts.json")).get(0);
        assertThat(overriding.path("id").asString()).isEqualTo(artifact);
        assertThat(overriding.path("overrides").path("id").asString()).isEqualTo(corrected.toString());
        assertThat(overriding.path("overrides").path("name").asString()).isEqualTo("Registro 0");

        // conversations.json: savedAt on the saved turn only.
        JsonNode turns = JSON.readTree(archive.get("conversations.json")).get(0).path("turns");
        assertThat(turns.get(0).path("savedAt").asString()).isEqualTo(START.toString());
        assertThat(turns.get(1).path("savedAt").isNull()).isTrue();

        // The README describes every file and names what is left out.
        String readme = text(archive, "README.md");
        for (String file : List.of("account.json", "systems.json", "campaigns.json", "records.json", "artifacts.json",
                "conversations.json", "materials.json", "rolls.json", "savedAt")) {
            assertThat(readme).as(file).contains("`" + file + "`");
        }
        assertThat(readme).contains("search history").contains("did not correct");
    }

    @Test
    void longListsArePagedThroughAndASharedRecordAndAnOriginWithNoMaterialAreWritten() throws Exception {
        Gm gm = signUp();
        UUID starter = UUID.fromString(json(get(gm, "/api/v1/campaigns/current")).path("system").path("id")
                .asString());
        UUID second = UUID.fromString(json(post(gm, "/api/v1/systems", "{\"name\":\"Segundo\"}")).path("id")
                .asString());

        // 55 corrected records and 3 uncorrected ones of a book of the starter system: more than one page.
        UUID book = material(gm, "Livro Grande.pdf", "ready", "pdf", START.minusSeconds(500));
        attach(gm, book, starter);
        UUID version = versionOf(book);
        List<String> corrected = new ArrayList<>();
        for (int i = 0; i < 58; i++) {
            UUID id = record(gm, version, i, "Registro " + i, i < 55);
            if (i < 55) {
                corrected.add(id.toString());
            }
        }
        // One corrected record of a book both systems share: once, under the first system of the list (newest first:
        // the second one).
        UUID shared = material(gm, "Livro Comum.pdf", "ready", "pdf", START.minusSeconds(400));
        attach(gm, shared, starter);
        attach(gm, shared, second);
        String common = record(gm, versionOf(shared), 0, "Comum", true).toString();
        corrected.add(common);

        // 55 terms of the second system, more than one page; one approved type and one term whose proposal names no
        // material.
        UUID proposal = proposal(gm, second, null, null);
        List<String> termNames = new ArrayList<>();
        for (int i = 0; i < 55; i++) {
            term(gm, second, "Termo " + i, "Definição " + i, proposal);
            termNames.add("Termo " + i);
        }
        UUID vehicle = approvedType(gm, second, "Veículo", "veiculo", proposal);

        String id = json(post(gm, "/api/v1/account/export", null)).path("id").asString();
        exports.sweep();
        assertThat(json(get(gm, "/api/v1/account/export")).path("state").asString()).isEqualTo("ready");
        Map<String, byte[]> archive = unzip(download(gm, id).body());

        JsonNode records = JSON.readTree(archive.get("records.json"));
        List<String> written = new ArrayList<>();
        records.forEach(item -> written.add(item.path("id").asString()));
        assertThat(written).containsExactlyInAnyOrderElementsOf(corrected);
        for (JsonNode item : records) {
            assertThat(item.path("system").path("id").asString()).as(item.path("name").asString())
                    .isEqualTo(item.path("id").asString().equals(common) ? second.toString() : starter.toString());
        }

        JsonNode secondSystem = null;
        for (JsonNode item : JSON.readTree(archive.get("systems.json"))) {
            if (item.path("id").asString().equals(second.toString())) {
                secondSystem = item;
            }
        }
        assertThat(secondSystem).isNotNull();
        List<String> terms = new ArrayList<>();
        secondSystem.path("terms").forEach(term -> terms.add(term.path("name").asString()));
        assertThat(terms).containsExactlyInAnyOrderElementsOf(termNames);
        assertThat(secondSystem.path("terms").get(0).path("origin").has("material")).isTrue();
        assertThat(secondSystem.path("terms").get(0).path("origin").path("material").isNull()).isTrue();
        JsonNode type = secondSystem.path("recordTypes").get(0);
        assertThat(type.path("id").asString()).isEqualTo(vehicle.toString());
        assertThat(type.path("origin").path("material").isNull()).isTrue();
    }

    // --- helpers

    /** A confirmed password account that Google then reached with the same address: both sign-in methods. */
    private record Both(UUID id, String session, UUID campaign, String username, String email, String sub) {
        Gm gm() {
            return new Gm(id, session, campaign);
        }
    }

    private Both both() throws Exception {
        String tag = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        // Google hosts the address, so a Google sign-in links the password account (Story 8.2 part B).
        String email = "export-" + tag + "@gmail.com";
        String username = "exp_" + tag;
        Map<String, Object> signUp = new LinkedHashMap<>();
        signUp.put("username", username);
        signUp.put("email", email);
        signUp.put("password", PHRASE);
        signUp.put("termsAccepted", true);
        signUp.put("language", "pt-BR");
        HttpResponse<String> answered = anonymous("/api/v1/sign-up", signUp);
        assertThat(answered.statusCode()).as(answered.body()).isEqualTo(202);
        HttpResponse<String> mail = client.send(HttpRequest.newBuilder(uri("/api/v1/test-mode/mail/latest?to="
                + java.net.URLEncoder.encode(email, StandardCharsets.UTF_8)))
                .header("Authorization", "Bearer " + CREDENTIAL).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(mail.statusCode()).as(mail.body()).isEqualTo(200);
        String link = json(mail).path("link").asString();
        Map<String, Object> confirm = new LinkedHashMap<>();
        confirm.put("token", link.substring("/confirm?token=".length()));
        confirm.put("password", PHRASE);
        HttpResponse<String> confirmed = anonymous("/api/v1/sign-up/confirm", confirm);
        assertThat(confirmed.statusCode()).as(confirmed.body()).isEqualTo(200);

        String sub = "mexp-" + UUID.randomUUID();
        JsonNode started = json(anonymous("/api/v1/sign-in/google", null));
        Map<String, Object> callback = new LinkedHashMap<>();
        callback.put("attemptToken", started.path("attemptToken").asString());
        callback.put("state", stateOf(started));
        callback.put("code", "stand-in." + sub + "." + email);
        HttpResponse<String> reached = anonymous("/api/v1/sign-in/google/callback", callback);
        assertThat(reached.statusCode()).as(reached.body()).isEqualTo(200);
        assertThat(json(reached).path("outcome").asString()).isEqualTo("signed_in");
        String session = json(reached).path("session").path("sessionToken").asString();
        AccountRow row = accounts.findByEmailFingerprint(vault.fingerprint("account", "email",
                email.toLowerCase(Locale.ROOT))).getFirst();
        assertThat(row.googleIdFingerprint()).isNotNull();
        assertThat(row.passwordHash()).isNotNull();
        // Story 10.5: a sign-up creates no library; this is what the first-run guidance creates.
        StarterLibrary.create(uri(""), CREDENTIAL, session);
        HttpResponse<String> current = client.send(HttpRequest.newBuilder(uri("/api/v1/campaigns/current"))
                .header("Authorization", "Bearer " + CREDENTIAL).header("X-Session-Token", session).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        return new Both(row.id(), session, UUID.fromString(json(current).path("id").asString()), username, email,
                sub);
    }

    private static String stateOf(JsonNode started) {
        for (String pair : URI.create(started.path("authorizationUrl").asString()).getRawQuery().split("&")) {
            String[] parts = pair.split("=", 2);
            if (parts[0].equals("state")) {
                return URLDecoder.decode(parts[1], StandardCharsets.UTF_8);
            }
        }
        throw new AssertionError("no state");
    }

    private void attach(Gm gm, UUID materialId, UUID systemId) {
        as(gm.id(), () -> {
            materials.insertMaterialSystem(new MaterialSystemRow(Ids.newId(), gm.id(), materialId, systemId, START));
            return null;
        });
    }

    /** A record of the version as its extraction stores it, of the type {@code item}; corrected to a spell. */
    private UUID record(Gm gm, UUID versionId, int ordinal, String name, boolean corrected) {
        UUID id = Ids.newId();
        byte[] fields = ("[{\"name\":\"Campo\",\"value\":\"Valor " + ordinal + "\"}]")
                .getBytes(StandardCharsets.UTF_8);
        byte[] fingerprint = vault.fingerprint("record", "name", Library.uniqueForm(name));
        RecordRow row = new RecordRow(id, gm.id(), versionId, ordinal, 1, corrected ? "spell" : "item",
                vault.encryptText(new Binding("record", "name", id, gm.id()), name), fingerprint,
                vault.encrypt(new Binding("record", "fields", id, gm.id()), fields), List.of(), START.minusSeconds(600),
                corrected ? 1 : 0, corrected ? START.minusSeconds(60) : null, corrected ? "item" : null,
                corrected ? fingerprint : null);
        // Straight into the store: its insert wants passages, which an export never reads.
        records.records.put(id, row);
        return id;
    }

    private UUID proposal(Gm gm, UUID systemId, UUID materialId, UUID versionId) {
        UUID id = Ids.newId();
        ontology.proposals.put(id, new ProposalRow(id, gm.id(), systemId, materialId, versionId,
                ProposalRow.RECORD_TYPE, vault.encryptText(new Binding("proposal", "name", id, gm.id()), "Poção"),
                vault.fingerprint("proposal", "name", "pocao"), null, new byte[0], ProposalRow.APPROVED, START,
                1, START));
        return id;
    }

    private UUID approvedType(Gm gm, UUID systemId, String name, String key, UUID proposalId) {
        UUID id = Ids.newId();
        OwnerContext.runAs(gm.id(), () -> knowledge.insertRecordTypes(List.of(new RecordTypeRow(id, gm.id(), systemId,
                null, key, proposalId, vault.encryptText(new Binding("record_type", "name", id, gm.id()), name),
                vault.fingerprint("record_type", "name", Library.uniqueForm(name)), 0, START))));
        return id;
    }

    private UUID term(Gm gm, UUID systemId, String name, String definition, UUID proposalId) {
        UUID id = Ids.newId();
        ontology.terms.put(id, new TermRow(id, gm.id(), systemId,
                vault.encryptText(new Binding("term", "name", id, gm.id()), name),
                vault.fingerprint("term", "name", Library.uniqueForm(name)),
                vault.encryptText(new Binding("term", "definition", id, gm.id()), definition), proposalId, 0, START));
        return id;
    }

    private void alias(Gm gm, UUID systemId, UUID termId, String name, UUID proposalId) {
        UUID id = Ids.newId();
        ontology.aliases.put(id, new TermAliasRow(id, gm.id(), systemId, termId,
                vault.encryptText(new Binding("term_alias", "name", id, gm.id()), name),
                vault.fingerprint("term_alias", "name", Library.uniqueForm(name)), proposalId, START));
    }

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

    private UUID versionOf(UUID materialId) {
        return materials.versions.values().stream().filter(row -> row.materialId().equals(materialId))
                .map(VersionRow::id).findFirst().orElseThrow();
    }

    private void original(Gm gm, UUID versionId, byte[] content) {
        UUID fileId = Ids.newId();
        files.writePiece(gm.id(), fileId, 0, content);
        as(gm.id(), () -> {
            materials.insertVersionFile(new VersionFileRow(Ids.newId(), gm.id(), versionId, fileId,
                    VersionFileRow.ORIGINAL, 1, 1, content.length, 1, START));
            return null;
        });
    }

    private static boolean isEmpty(Path folder) throws Exception {
        try (var entries = Files.list(folder)) {
            return entries.findAny().isEmpty();
        }
    }

    private static void waitUntil(Supplier<Boolean> condition) throws InterruptedException {
        long until = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!condition.get() && System.nanoTime() < until) {
            Thread.sleep(20);
        }
        assertThat(condition.get()).isTrue();
    }

    private static Map<String, byte[]> unzip(byte[] archive) throws Exception {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(archive), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                ByteArrayOutputStream content = new ByteArrayOutputStream();
                zip.transferTo(content);
                entries.put(entry.getName(), content.toByteArray());
            }
        }
        return entries;
    }

    private static String text(Map<String, byte[]> archive, String name) {
        assertThat(archive).containsKey(name);
        return new String(archive.get(name), StandardCharsets.UTF_8);
    }

    private <T> T as(UUID owner, Supplier<T> work) {
        return OwnerContext.callAs(owner, () -> new TransactionTemplate(transactions).execute(status -> work.get()));
    }

    private static void assertNotFound(HttpResponse<?> answer) {
        assertThat(answer.statusCode()).isEqualTo(404);
        String body = answer.body() instanceof byte[] bytes ? new String(bytes, StandardCharsets.UTF_8)
                : String.valueOf(answer.body());
        assertThat(JSON.readTree(body).path("code").asString()).isEqualTo("request.not_found");
        assertThat(answer.headers().firstValue("Content-Disposition")).isEmpty();
    }

    private static Map<String, Object> withoutTraceId(HttpResponse<byte[]> answer) {
        @SuppressWarnings("unchecked")
        Map<String, Object> fields = JSON.convertValue(JSON.readTree(answer.body()), Map.class);
        fields.remove("traceId");
        return fields;
    }

    private HttpResponse<byte[]> download(Gm gm, String id) throws Exception {
        return client.send(HttpRequest.newBuilder(uri("/api/v1/account/exports/" + id + "/file"))
                .header("Authorization", "Bearer " + CREDENTIAL).header("X-Session-Token", gm.session()).GET()
                .build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<String> get(Gm gm, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path)).header("Authorization", "Bearer " + CREDENTIAL)
                .header("X-Session-Token", gm.session()).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(Gm gm, String path, String body) throws Exception {
        return send(gm, "POST", path, body);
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

    private Gm signUp() throws Exception {
        String sub = "mexp-" + UUID.randomUUID();
        JsonNode started = json(anonymous("/api/v1/sign-in/google", null));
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
        assertThat(json(anonymous("/api/v1/sign-in/google/callback", callback)).path("outcome").asString())
                .isEqualTo("username_required");
        Map<String, Object> complete = new LinkedHashMap<>();
        complete.put("attemptToken", started.path("attemptToken").asString());
        complete.put("username", "u" + sub.substring(sub.length() - 12).replace("-", "_"));
        complete.put("termsAccepted", true);
        HttpResponse<String> response = anonymous("/api/v1/sign-in/complete", complete);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        AccountRow row = accounts.findByGoogleIdFingerprint(vault.fingerprint("account", "google_id", sub)).orElseThrow();
        String session = json(response).path("sessionToken").asString();
        // Story 10.5: a first sign-in creates no library; this is what the first-run guidance creates.
        StarterLibrary.create(uri(""), CREDENTIAL, session);
        HttpResponse<String> current = client.send(HttpRequest.newBuilder(uri("/api/v1/campaigns/current"))
                .header("Authorization", "Bearer " + CREDENTIAL).header("X-Session-Token", session).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        return new Gm(row.id(), session, UUID.fromString(json(current).path("id").asString()));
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

    private static JsonNode json(HttpResponse<String> response) {
        return JSON.readTree(response.body());
    }
}
