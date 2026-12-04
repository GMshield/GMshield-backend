package io.github.gmshield.materials.service;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.gmshield.accounts.service.ReservedAccount;
import io.github.gmshield.administration.service.RestoreCheck;
import io.github.gmshield.administration.service.SampleLibraryReadBack;
import io.github.gmshield.library.service.Library;
import io.github.gmshield.materials.data.MaterialRow;
import io.github.gmshield.materials.data.MaterialStore;
import io.github.gmshield.materials.data.VersionFileRow;
import io.github.gmshield.materials.data.VersionRow;
import io.github.gmshield.shared.service.Ids;
import io.github.gmshield.shared.service.OwnerContext;
import io.github.gmshield.vault.service.Binding;
import io.github.gmshield.vault.service.FileStore;
import io.github.gmshield.vault.service.Vault;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Story 10.6 part B against a real PostgreSQL (test mode, here with the restore check's profile and no web server, as
 * the restore-check mode starts): the context starts with no HTTP server and no schedule; the sample library (its
 * passages, a version file of two pieces and a complete upload of one) is read back whole as the reserved owner and
 * matches a manifest of the same counts; a changed passage, a missing piece and other counts fail; and a library that is
 * not set up fails {@code sample_missing}. The ledger is this context's own, empty folder: the replay's check passes
 * (the accounts side is {@code AccountDeletionIntegrationTest}'s).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {"GMSHIELD_MODE=test",
    "gmshield.files.dir=${java.io.tmpdir}/gmshield-restore-check-it",
    "gmshield.accounts.ledger-dir=${java.io.tmpdir}/gmshield-restore-check-it-ledger/${random.uuid}"})
@ActiveProfiles({"test-mode", "restore-check"})
class RestoreCheckIntegrationTest {

    @Autowired
    private ApplicationContext context;
    @Autowired
    private RestoreCheck check;
    @Autowired
    private SampleLibraryReadBack readBack;
    @Autowired
    private Library library;
    @Autowired
    private MaterialStore store;
    @Autowired
    private ReservedAccount reservedAccount;
    @Autowired
    private FileStore files;
    @Autowired
    private Vault vault;
    @Autowired
    private JdbcClient jdbc;
    @Autowired
    private PlatformTransactionManager transactions;

    @TempDir
    private Path folder;

    private Instant clock = Instant.now().truncatedTo(ChronoUnit.MICROS);

    /** As {@code SampleLibraryIntegrationTest}: the reserved account and the sample library's rows go after each test. */
    @AfterEach
    void removeTheReservedAccount() {
        jdbc.sql("delete from sample_library_file").update();
        jdbc.sql("delete from sample_library").update();
        jdbc.sql("delete from account where tier = 'reserved'").update();
    }

    private record Reserved(UUID owner, UUID system, UUID passage, UUID versionFile, UUID upload) {
    }

    @Test
    void theRestoreCheckProfileStartsNoWebServerAndNoSchedule() {
        assertThat(context).isNotInstanceOf(org.springframework.web.context.WebApplicationContext.class);
        assertThat(context.getBeansOfType(org.springframework.scheduling.config.ScheduledTaskHolder.class).values())
                .allSatisfy(holder -> assertThat(holder.getScheduledTasks()).isEmpty());
    }

    @Test
    void theWholeSampleLibraryIsReadBackAndMatchesItsManifest() throws Exception {
        Reserved reserved = setUpReserved();

        SampleLibraryReadBack.ReadBack back = readBack.readBack().orElseThrow();
        assertThat(back).isEqualTo(new SampleLibraryReadBack.ReadBack(reserved.owner(), reserved.system(), 3, 3, 0, 0,
                null));

        RestoreCheck.Outcome outcome = check.run(manifest(reserved, 3, 3));
        assertThat(outcome.passed()).isTrue();
        assertThat(check.run(manifest(reserved, 4, 3)).failures()).containsExactly(RestoreCheck.Failure.COUNTS);
    }

    @Test
    void aChangedPassageOrAMissingPieceFailsDecryptFailed() throws Exception {
        Reserved reserved = setUpReserved();
        // The text of another passage, moved over: its binding names another row, so it does not decrypt.
        jdbc.sql("update passage set text = (select text from passage p where p.owner_id = passage.owner_id"
                        + " and p.id <> passage.id limit 1) where id = ?").param(reserved.passage()).update();
        Files.delete(filesDir().resolve(reserved.owner().toString()).resolve(reserved.upload().toString())
                .resolve("0.piece"));

        SampleLibraryReadBack.ReadBack back = readBack.readBack().orElseThrow();
        assertThat(back.passages()).isEqualTo(3);
        assertThat(back.passageFailures()).isOne();
        assertThat(back.pieceFailures()).isOne();
        assertThat(back.firstFailedId()).isEqualTo(reserved.passage());
        RestoreCheck.Outcome outcome = check.run(manifest(reserved, 3, 3));
        assertThat(outcome.failures()).containsExactly(RestoreCheck.Failure.DECRYPT);
        assertThat(outcome.exitStatus()).isEqualTo(73);
    }

    @Test
    void withoutTheSampleLibraryTheCheckFailsSampleMissing() throws Exception {
        assertThat(readBack.readBack()).isEmpty();

        RestoreCheck.Outcome outcome = check.run(Files.writeString(folder.resolve("manifest.json"),
                "{\"version\": 1, \"sample\": null}", StandardCharsets.UTF_8));

        assertThat(outcome.failures()).containsExactly(RestoreCheck.Failure.SAMPLE);
        assertThat(outcome.exitStatus()).isEqualTo(72);
    }

    private Path manifest(Reserved reserved, long passages, long pieces) throws Exception {
        return Files.writeString(folder.resolve("manifest.json"), "{\"version\": 1, \"sample\": {\"ownerId\": \""
                + reserved.owner() + "\", \"systemId\": \"" + reserved.system() + "\", \"passages\": " + passages
                + ", \"filePieces\": " + pieces + "}}", StandardCharsets.UTF_8);
    }

    /** The reserved library: one ready version with three passages, a file of two pieces and a complete upload of one. */
    private Reserved setUpReserved() {
        UUID owner = reservedAccount.ensure();
        UUID system = as(owner, () -> library.setUpSampleSystem("D&D SRD 5.2.1", "5.2.1").systemId());
        UUID materialId = Ids.newId();
        UUID versionId = Ids.newId();
        UUID fileId = Ids.newId();
        UUID uploadId = Ids.newId();
        List<UUID> passages = as(owner, () -> {
            Instant at = next();
            store.insertMaterial(new MaterialRow(materialId, owner, vault.encryptText(new Binding(Uploads.MATERIAL,
                    Uploads.FIELD_NAME, materialId, owner), "SRD_CC_v5.2.1.pdf"), at, "rulebook", "en", null));
            store.insertVersion(new VersionRow(versionId, owner, materialId, "ready", "pdf", 1000L, at, at));
            files.writePiece(owner, fileId, 0, "piece zero".getBytes(StandardCharsets.UTF_8));
            files.writePiece(owner, fileId, 1, "piece one".getBytes(StandardCharsets.UTF_8));
            store.insertVersionFile(new VersionFileRow(Ids.newId(), owner, versionId, fileId, VersionFileRow.ORIGINAL,
                    1, 3, 19, 2, next()));
            List<UUID> ids = List.of(Ids.newId(), Ids.newId(), Ids.newId());
            for (int i = 0; i < ids.size(); i++) {
                store.insertPassages(List.of(TestMaterials.passage(vault, ids.get(i), owner, versionId, i, i + 1,
                        "Fire Bolt " + i, List.of("Magias"), null, List.of(0, 11), next())));
            }
            return ids;
        });
        files.writePiece(owner, uploadId, 0, "raw".getBytes(StandardCharsets.UTF_8));
        jdbc.sql("insert into upload (id, owner_id, version_id, length, upload_offset, piece_count, format, expires_at,"
                        + " state, created_at, updated_at) values (?, ?, ?, 3, 3, 1, 'pdf', now(), 'complete', now(), now())")
                .params(uploadId, owner, versionId).update();
        // An upload still open is not a stored file: its pieces are not counted.
        jdbc.sql("insert into upload (id, owner_id, version_id, length, upload_offset, piece_count, format, expires_at,"
                        + " state, created_at, updated_at) values (?, ?, ?, 9, 0, 4, 'pdf', now(), 'open', now(), now())")
                .params(Ids.newId(), owner, versionId).update();
        return new Reserved(owner, system, passages.getFirst(), fileId, uploadId);
    }

    private Path filesDir() {
        return Path.of(System.getProperty("java.io.tmpdir"), "gmshield-restore-check-it");
    }

    private Instant next() {
        clock = clock.plusMillis(1);
        return clock;
    }

    private <T> T as(UUID owner, Supplier<T> work) {
        return OwnerContext.callAs(owner, () -> new TransactionTemplate(transactions).execute(status -> work.get()));
    }
}
