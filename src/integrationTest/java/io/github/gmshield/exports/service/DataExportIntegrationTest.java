package io.github.gmshield.exports.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.gmshield.accounts.service.Sessions;
import io.github.gmshield.accounts.service.SignIn;
import io.github.gmshield.artifacts.service.Artifacts;
import io.github.gmshield.exports.data.DataExportRow;
import io.github.gmshield.exports.data.DataExportStore;
import io.github.gmshield.knowledge.data.KnowledgeStore;
import io.github.gmshield.knowledge.data.RecordCorrection;
import io.github.gmshield.knowledge.data.RecordStore;
import io.github.gmshield.knowledge.data.RecordTypeRow;
import io.github.gmshield.knowledge.service.Records;
import io.github.gmshield.library.service.Language;
import io.github.gmshield.library.service.Library;
import io.github.gmshield.library.service.TestLibraries;
import io.github.gmshield.materials.data.MaterialRow;
import io.github.gmshield.materials.data.MaterialStore;
import io.github.gmshield.materials.data.MaterialSystemRow;
import io.github.gmshield.materials.data.PassageRow;
import io.github.gmshield.materials.data.VersionRow;
import io.github.gmshield.materials.service.ExtractedRecords;
import io.github.gmshield.shared.service.Ids;
import io.github.gmshield.shared.service.OwnerContext;
import io.github.gmshield.vault.service.Binding;
import io.github.gmshield.vault.service.FileStore;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The data export of Story 8.6 part B on PostgreSQL: V62's table and its keys, a whole export (asked for, prepared,
 * downloaded once, removed), the pass after a restart that removes the partial file and starts over, and an archive of
 * several hundred MiB written and served piece by piece in the default 512 MiB test heap; from part C, a corrected record
 * and an approved record type read into the archive through their PostgreSQL queries. It shares the cached context
 * of the deletion integration classes (same properties, profile and files folder).
 */
@SpringBootTest(properties = {"GMSHIELD_MODE=test", "gmshield.jobs.sweep.enabled=false",
    "gmshield.materials.upload-sweep.enabled=false",
    "gmshield.materials.version-removal-sweep.enabled=false",
    "gmshield.library.deletion-sweep.enabled=false", "gmshield.exports.sweep.enabled=false",
    "gmshield.materials.index-retry-sweep.enabled=false",
    "gmshield.materials.index-count.enabled=false",
    "gmshield.files.dir=${java.io.tmpdir}/gmshield-deletion-it"})
@ActiveProfiles("test-mode")
class DataExportIntegrationTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int MIB = 1024 * 1024;

    @Autowired
    private DataExports exports;
    @Autowired
    private DataExportStore store;
    @Autowired
    private Library library;
    @Autowired
    private Artifacts artifacts;
    @Autowired
    private FileStore files;
    @Autowired
    private JdbcClient jdbc;
    @Autowired
    private PlatformTransactionManager transactions;
    @Autowired
    private io.github.gmshield.conversations.data.ConversationStore conversationStore;
    @Autowired
    private io.github.gmshield.vault.service.Vault vault;
    @Autowired
    private SignIn signIn;
    @Autowired
    private Sessions sessions;
    @Autowired
    private MaterialStore materials;
    @Autowired
    private ExtractedRecords extracted;
    @Autowired
    private RecordStore recordStore;
    @Autowired
    private KnowledgeStore knowledge;
    @Autowired
    private Records records;

    @Test
    void aPassForAnOwnerWithNoAccountFailsAndKeepsNoFile() throws Exception {
        UUID orphan = Ids.newId();
        as(orphan, () -> {
            new TransactionTemplate(transactions).executeWithoutResult(status -> TestLibraries.starter(library, Language.PT_BR));
            return null;
        });
        DataExports.View asked = as(orphan, () -> exports.request(Language.PT_BR));
        assertThat(exports.run(orphan, asked.id())).isFalse();
        DataExportRow failed = store.find(orphan).orElseThrow();
        assertThat(failed.state()).isEqualTo("failed");
        assertThat(failed.fileId()).isNull();
    }

    @Test
    void anExportHoldsTheCorrectedRecordAndTheApprovedTypeButNotTheUncorrectedRecord() throws Exception {
        UUID owner = owner();
        UUID system = as(owner, () -> library.currentCampaign().orElseThrow().system().id());
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        UUID material = Ids.newId();
        UUID version = Ids.newId();
        List<UUID> passages = List.of(Ids.newId(), Ids.newId());
        write(owner, () -> {
            materials.insertMaterial(new MaterialRow(material, owner, vault.encryptText(new Binding("material", "name",
                    material, owner), "Livro"), now, "rulebook", null, null));
            materials.insertMaterialSystem(new MaterialSystemRow(Ids.newId(), owner, material, system, now));
            materials.insertVersion(new VersionRow(version, owner, material, "ready", "pdf", 1000L, now, now));
            byte[] place = "{\"sectionPath\":[\"Magias\"],\"range\":[0,4]}".getBytes(StandardCharsets.UTF_8);
            for (int i = 0; i < passages.size(); i++) {
                UUID passage = passages.get(i);
                materials.insertPassages(List.of(new PassageRow(passage, owner, version, i, i + 1,
                        vault.encryptText(new Binding("passage", "text", passage, owner), "Texto."),
                        vault.encrypt(new Binding("passage", "place", passage, owner), place), now)));
            }
            extracted.replaceRange(version, 1, 2, List.of(
                    new ExtractedRecords.Extracted("spell", "Luz", List.of(), List.of(passages.get(0)), 1),
                    new ExtractedRecords.Extracted("spell", "Sombra", List.of(), List.of(passages.get(1)), 2)));
            return null;
        });
        UUID light = jdbc.sql("select id from record where version_id = ? and first_page = 1").param(version)
                .query(UUID.class).single();
        Instant correctedAt = now.minusSeconds(30);
        write(owner, () -> recordStore.correct(light, 0, new RecordCorrection("creature",
                vault.encryptText(new Binding("record", "name", light, owner), "Luz Viva"),
                vault.fingerprint("record", "name", Library.uniqueForm("Luz Viva")),
                vault.encrypt(new Binding("record", "fields", light, owner),
                        "[{\"name\":\"Alcance\",\"value\":\"Toque\"}]".getBytes(StandardCharsets.UTF_8)),
                correctedAt)).orElseThrow());

        // A record type approved from a proposal of that book.
        UUID proposal = Ids.newId();
        jdbc.sql("insert into proposal (id, owner_id, system_id, material_id, version_id, kind, name, name_fingerprint,"
                + " examples, state, decided_at, created_at) values (?, ?, ?, ?, ?, 'record_type', ?, ?, ?, 'approved',"
                + " now(), now())").params(proposal, owner, system, material, version,
                vault.encryptText(new Binding("proposal", "name", proposal, owner), "Veículo"),
                vault.fingerprint("record_type", "name", Library.uniqueForm("Veículo")),
                vault.encrypt(new Binding("proposal", "examples", proposal, owner),
                        "[]".getBytes(StandardCharsets.UTF_8))).update();
        UUID vehicle = Ids.newId();
        write(owner, () -> {
            knowledge.insertRecordTypes(List.of(new RecordTypeRow(vehicle, owner, system, null, "veiculo", proposal,
                    vault.encryptText(new Binding("record_type", "name", vehicle, owner), "Veículo"),
                    vault.fingerprint("record_type", "name", Library.uniqueForm("Veículo")), 0, now)));
            return null;
        });

        DataExports.View asked = as(owner, () -> exports.request(Language.PT_BR));
        assertThat(exports.run(owner, asked.id())).isTrue();
        DataExports.Download download = as(owner, () -> exports.download(asked.id())).orElseThrow();
        ByteArrayOutputStream archive = new ByteArrayOutputStream();
        download.writeTo(archive);
        Map<String, byte[]> entries = unzip(archive.toByteArray());

        JsonNode systems = JSON.readTree(entries.get("systems.json"));
        assertThat(systems.size()).isEqualTo(1);
        JsonNode types = systems.get(0).path("recordTypes");
        assertThat(types.size()).isEqualTo(1);
        assertThat(types.get(0).path("id").asString()).isEqualTo(vehicle.toString());
        assertThat(types.get(0).path("name").asString()).isEqualTo("Veículo");
        assertThat(types.get(0).path("key").asString()).isEqualTo("veiculo");
        assertThat(types.get(0).path("origin").path("material").path("name").asString()).isEqualTo("Livro");

        JsonNode records = JSON.readTree(entries.get("records.json"));
        assertThat(records.size()).isEqualTo(1);
        JsonNode record = records.get(0);
        assertThat(record.path("id").asString()).isEqualTo(light.toString());
        assertThat(record.path("name").asString()).isEqualTo("Luz Viva");
        assertThat(record.path("recordType").asString()).isEqualTo("creature");
        assertThat(record.path("recordTypeName").asString()).isEqualTo("Criatura");
        assertThat(record.path("extractedType").asString()).isEqualTo("spell");
        assertThat(record.path("extractedTypeName").asString()).isEqualTo("Magia");
        assertThat(Instant.parse(record.path("correctedAt").asString())).isEqualTo(correctedAt);
        assertThat(record.path("fields").get(0).path("value").asString()).isEqualTo("Toque");
        assertThat(record.path("references").get(0).path("materialName").asString()).isEqualTo("Livro");
        assertThat(record.path("references").get(0).path("page").asInt()).isEqualTo(1);

        JsonNode account = JSON.readTree(entries.get("account.json"));
        assertThat(account.path("signInMethods").toString()).isEqualTo("[\"google\"]");
        assertThat(account.path("username").asString()).startsWith("exp_");
        OwnerContext.runAs(owner, () -> exports.delivered(download));

        // With the second record corrected too, the read pages by id on PostgreSQL (its query after a cursor).
        UUID shadow = jdbc.sql("select id from record where version_id = ? and first_page = 2").param(version)
                .query(UUID.class).single();
        write(owner, () -> recordStore.correct(shadow, 0, new RecordCorrection("spell",
                vault.encryptText(new Binding("record", "name", shadow, owner), "Sombra Viva"),
                vault.fingerprint("record", "name", Library.uniqueForm("Sombra Viva")),
                vault.encrypt(new Binding("record", "fields", shadow, owner), "[]".getBytes(StandardCharsets.UTF_8)),
                correctedAt)).orElseThrow());
        Records.CorrectedPage first = as(owner, () -> this.records.corrected(system, null, 1)).orElseThrow();
        assertThat(first.items()).hasSize(1);
        assertThat(first.nextCursor()).isNotNull();
        Records.CorrectedPage second = as(owner, () -> this.records.corrected(system, first.nextCursor(), 1))
                .orElseThrow();
        assertThat(second.items()).hasSize(1);
        assertThat(second.nextCursor()).isNull();
        assertThat(List.of(first.items().getFirst().id(), second.items().getFirst().id()))
                .containsExactlyInAnyOrder(light, shadow);
        assertThat(first.items().getFirst().id()).isNotEqualTo(second.items().getFirst().id());
        assertThat(second.items().getFirst().references()).isNotEmpty();
    }

    @Test
    void theTableKeepsOneExportPerAccountAndOnlyItsStates() throws Exception {
        UUID owner = owner();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        DataExportRow first = DataExportRow.preparing(Ids.newId(), owner, "pt-BR", now, now.plus(Duration.ofHours(24)));
        assertThat(write(owner, () -> store.insert(first))).isTrue();
        assertThat(write(owner, () -> store.insert(DataExportRow.preparing(Ids.newId(), owner, "en", now,
                now.plus(Duration.ofHours(24)))))).isFalse();
        assertThat(store.find(owner)).contains(first);
        // Another owner's id changes nothing.
        assertThat(write(owner, () -> store.delete(Ids.newId(), first.id()))).isFalse();
        assertThat(write(owner, () -> store.failed(Ids.newId(), first.id()))).isFalse();

        assertThatThrownBy(() -> jdbc.sql("update data_export set state = 'gone' where id = ?").param(first.id())
                .update()).hasMessageContaining("data_export_state_check");
        assertThatThrownBy(() -> jdbc.sql("update data_export set state = 'ready' where id = ?").param(first.id())
                .update()).hasMessageContaining("data_export_ready_check");
        assertThat(jdbc.sql("select count(*) from pg_indexes where tablename = 'data_export'").query(Long.class)
                .single()).isEqualTo(4);
        assertThat(write(owner, () -> store.delete(owner, first.id()))).isTrue();
        assertThat(store.find(owner)).isEmpty();
    }

    @Test
    void anExportIsPreparedDownloadedOnceAndRemoved() throws Exception {
        UUID owner = owner();
        UUID campaign = as(owner, () -> library.currentCampaign().orElseThrow().id());
        String artifact = as(owner, () -> artifacts.create(campaign, new Artifacts.Written("item", "Arco Élfico",
                List.of(new Artifacts.Field("Dano", "1d8")), "Feito de teixo."))).orElseThrow().id().toString();

        DataExports.View asked = as(owner, () -> exports.request(Language.PT_BR));
        assertThat(asked.state()).isEqualTo("preparing");
        assertThat(as(owner, () -> exports.request(Language.EN)).id()).isEqualTo(asked.id());
        assertThat(exports.run(owner, asked.id())).isTrue();
        DataExports.View ready = as(owner, () -> exports.current()).orElseThrow();
        assertThat(ready.state()).isEqualTo("ready");
        assertThat(ready.expiresAt()).isEqualTo(asked.requestedAt().plus(Duration.ofHours(24)));
        // Another account finds nothing.
        assertThat(as(Ids.newId(), () -> exports.download(asked.id()))).isEmpty();

        DataExports.Download download = as(owner, () -> exports.download(asked.id())).orElseThrow();
        ByteArrayOutputStream archive = new ByteArrayOutputStream();
        download.writeTo(archive);
        assertThat((long) archive.size()).isEqualTo(ready.sizeBytes());
        Map<String, byte[]> entries = unzip(archive.toByteArray());
        assertThat(entries).containsKeys("LEIA-ME.md", "artifacts.json", "conversations.json", "materials.json",
                "rolls.json", "artifacts/Primeira campanha/Arco Élfico/v1.md");
        JsonNode listed = JSON.readTree(entries.get("artifacts.json"));
        assertThat(listed.size()).isEqualTo(1);
        assertThat(listed.get(0).path("id").asString()).isEqualTo(artifact);

        OwnerContext.runAs(owner, () -> exports.delivered(download));
        assertThat(store.find(owner)).isEmpty();
        assertThat(files.fileExists(owner, download.fileId())).isFalse();
        assertThat(as(owner, () -> exports.download(asked.id()))).isEmpty();
    }

    @Test
    void aPassAfterARestartRemovesThePartialFileAndPreparesTheExportAgain() throws Exception {
        UUID owner = owner();
        Instant asked = Instant.now().truncatedTo(ChronoUnit.MICROS);
        UUID exportId = Ids.newId();
        UUID partial = Ids.newId();
        files.writePiece(owner, partial, 0, "PK partial".getBytes(StandardCharsets.US_ASCII));
        // As a pass the backend stopped in left it: preparing, naming its partial file.
        jdbc.sql("insert into data_export (id, owner_id, state, language, file_id, requested_at, expires_at)"
                        + " values (?, ?, 'preparing', 'en', ?, ?, ?)").params(exportId, owner, partial,
                utc(asked), utc(asked.plus(Duration.ofHours(24)))).update();

        assertThat(exports.run(owner, exportId)).isTrue();

        DataExportRow row = store.find(owner).orElseThrow();
        assertThat(row.state()).isEqualTo("ready");
        assertThat(row.fileId()).isNotEqualTo(partial);
        assertThat(files.fileExists(owner, partial)).isFalse();
        ByteArrayOutputStream archive = new ByteArrayOutputStream();
        as(owner, () -> exports.download(exportId)).orElseThrow().writeTo(archive);
        assertThat(unzip(archive.toByteArray())).containsKey("README.md");
        DataExports.Download again = as(owner, () -> exports.download(exportId)).orElseThrow();
        OwnerContext.runAs(owner, () -> exports.delivered(again));
    }

    @Test
    void anArchiveOfSeveralHundredMebibytesIsWrittenAndServedPieceByPiece() throws Exception {
        UUID owner = owner();
        UUID exportId = Ids.newId();
        UUID fileId = Ids.newId();
        MessageDigest written = MessageDigest.getInstance("SHA-256");
        PieceOutputStream pieces = new PieceOutputStream(files, owner, fileId);
        try {
            // 320 MiB that do not compress, zipped into the piece stream as the archive is.
            try (ZipOutputStream zip = new ZipOutputStream(new java.security.DigestOutputStream(pieces, written))) {
                zip.setLevel(0);
                zip.putNextEntry(new ZipEntry("large.bin"));
                SplittableRandom random = new SplittableRandom(8);
                byte[] chunk = new byte[MIB];
                for (int i = 0; i < 320; i++) {
                    for (int at = 0; at < chunk.length; at += 8) {
                        long value = random.nextLong();
                        for (int b = 0; b < 8; b++) {
                            chunk[at + b] = (byte) (value >>> (8 * b));
                        }
                    }
                    zip.write(chunk);
                }
                zip.closeEntry();
            }
            assertThat(pieces.size()).isGreaterThan(320L * MIB);
            assertThat(pieces.pieces()).isEqualTo((int) ((pieces.size() + PieceOutputStream.PIECE_BYTES - 1)
                    / PieceOutputStream.PIECE_BYTES));
            Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
            jdbc.sql("insert into data_export (id, owner_id, state, language, file_id, size_bytes, piece_count,"
                            + " requested_at, ready_at, expires_at) values (?, ?, 'ready', 'pt-BR', ?, ?, ?, ?, ?, ?)")
                    .params(exportId, owner, fileId, pieces.size(), pieces.pieces(), utc(now),
                            utc(now), utc(now.plus(Duration.ofHours(24))))
                    .update();

            DataExports.Download download = as(owner, () -> exports.download(exportId)).orElseThrow();
            assertThat(download.size()).isEqualTo(pieces.size());
            MessageDigest served = MessageDigest.getInstance("SHA-256");
            long[] length = {0};
            download.writeTo(new OutputStream() {
                @Override
                public void write(int b) {
                    served.update((byte) b);
                    length[0]++;
                }

                @Override
                public void write(byte[] bytes, int offset, int count) {
                    served.update(bytes, offset, count);
                    length[0] += count;
                }
            });
            assertThat(length[0]).isEqualTo(pieces.size());
            assertThat(HexFormat.of().formatHex(served.digest())).isEqualTo(HexFormat.of().formatHex(written.digest()));
            OwnerContext.runAs(owner, () -> exports.delivered(download));
            assertThat(files.fileExists(owner, fileId)).isFalse();
        } finally {
            files.deleteFile(owner, fileId);
            jdbc.sql("delete from data_export where id = ?").param(exportId).update();
        }
    }

    @Test
    void aConversationOfOneHundredTwentyTurnsIsExportedWholeAndInOrder() throws Exception {
        UUID owner = owner();
        UUID campaign = as(owner, () -> library.currentCampaign().orElseThrow().id());
        Instant start = Instant.now().minus(Duration.ofHours(1)).truncatedTo(ChronoUnit.MICROS);
        UUID conversation = write(owner, () -> io.github.gmshield.conversations.service.TestTurns.conversation(
                conversationStore, owner, campaign, "questions", start));
        for (int i = 0; i < 120; i++) {
            int number = i;
            write(owner, () -> io.github.gmshield.conversations.service.TestTurns.answered(conversationStore, vault,
                    owner, conversation, "Pergunta " + number, "Resposta " + number, start.plusSeconds(number + 1)));
        }
        DataExports.View asked = as(owner, () -> exports.request(Language.PT_BR));
        assertThat(exports.run(owner, asked.id())).isTrue();
        DataExports.Download download = as(owner, () -> exports.download(asked.id())).orElseThrow();
        ByteArrayOutputStream archive = new ByteArrayOutputStream();
        download.writeTo(archive);
        JsonNode talks = JSON.readTree(unzip(archive.toByteArray()).get("conversations.json"));
        assertThat(talks.size()).isEqualTo(1);
        JsonNode turns = talks.get(0).path("turns");
        assertThat(turns.size()).isEqualTo(120);
        for (int i = 0; i < 120; i++) {
            assertThat(turns.get(i).path("question").asString()).isEqualTo("Pergunta " + i);
            assertThat(turns.get(i).path("answer").asString()).isEqualTo("Resposta " + i);
        }
        OwnerContext.runAs(owner, () -> exports.delivered(download));
    }

    @Test
    void theSweepRemovesAnExportPastItsTimeKeepsOneThatIsNotAndResumesOnePreparing() throws Exception {
        UUID expired = owner();
        UUID kept = owner();
        UUID preparing = owner();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        UUID expiredFile = Ids.newId();
        UUID keptFile = Ids.newId();
        files.writePiece(expired, expiredFile, 0, "PK old".getBytes(StandardCharsets.US_ASCII));
        files.writePiece(kept, keptFile, 0, "PK new".getBytes(StandardCharsets.US_ASCII));
        UUID expiredId = Ids.newId();
        UUID keptId = Ids.newId();
        UUID preparingId = Ids.newId();
        String ready = "insert into data_export (id, owner_id, state, language, file_id, size_bytes, piece_count,"
                + " requested_at, ready_at, expires_at) values (?, ?, 'ready', 'pt-BR', ?, 6, 1, ?, ?, ?)";
        jdbc.sql(ready).params(expiredId, expired, expiredFile, utc(now.minus(Duration.ofHours(25))),
                utc(now.minus(Duration.ofHours(25))), utc(now.minus(Duration.ofHours(1)))).update();
        jdbc.sql(ready).params(keptId, kept, keptFile, utc(now.minus(Duration.ofHours(1))),
                utc(now.minus(Duration.ofHours(1))), utc(now.plus(Duration.ofHours(23)))).update();
        jdbc.sql("insert into data_export (id, owner_id, state, language, requested_at, expires_at)"
                + " values (?, ?, 'preparing', 'pt-BR', ?, ?)").params(preparingId, preparing, utc(now),
                utc(now.plus(Duration.ofHours(24)))).update();
        try {
            exports.sweep();

            assertThat(store.find(expired)).isEmpty();
            assertThat(files.fileExists(expired, expiredFile)).isFalse();
            assertThat(store.find(kept).map(DataExportRow::id)).contains(keptId);
            assertThat(files.fileExists(kept, keptFile)).isTrue();
            DataExportRow resumed = store.find(preparing).orElseThrow();
            assertThat(resumed.state()).isEqualTo("ready");
            assertThat(files.fileExists(preparing, resumed.fileId())).isTrue();
        } finally {
            files.deleteFile(kept, keptFile);
            store.find(preparing).filter(row -> row.fileId() != null)
                    .ifPresent(row -> files.deleteFile(preparing, row.fileId()));
            jdbc.sql("delete from data_export where owner_id in (?, ?, ?)").params(expired, kept, preparing).update();
        }
    }

    // --- helpers

    /**
     * An account made by a first Google sign-in through test mode's stand-in, with a system and a campaign named as the
     * first-run guidance suggests (Story 10.5: the sign-in creates none): the export's {@code account.json} reads it
     * (Story 8.6 part C), and a pass for an owner with no account fails.
     */
    private UUID owner() throws Exception {
        String tag = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        SignIn.Started started = signIn.start();
        Matcher state = Pattern.compile("[?&]state=([^&]+)").matcher(started.authorizationUrl());
        assertThat(state.find()).isTrue();
        assertThat(signIn.callback(started.attemptToken(), URLDecoder.decode(state.group(1), StandardCharsets.UTF_8),
                "stand-in.export-" + tag + ".export-" + tag + "@example.test", null, Language.PT_BR).session())
                .isEmpty();
        Sessions.Grant grant = signIn.complete(started.attemptToken(), "exp_" + tag, true, SignIn.TERMS_VERSION);
        UUID owner = sessions.account(grant.token()).id();
        as(owner, () -> TestLibraries.starter(library, Language.PT_BR));
        return owner;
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

    private <T> T write(UUID owner, Callable<T> work) throws Exception {
        return as(owner, () -> new TransactionTemplate(transactions).execute(status -> {
            try {
                return work.call();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }));
    }

    private static java.time.OffsetDateTime utc(Instant instant) {
        return instant.atOffset(java.time.ZoneOffset.UTC);
    }

    private static <T> T as(UUID owner, Callable<T> work) throws Exception {
        return OwnerContext.callAs(owner, work::call);
    }
}
