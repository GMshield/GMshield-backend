package io.github.gmshield.administration.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.github.gmshield.accounts.service.AccountDeletion;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The restore check (Story 10.6 part B) against a stand-in read of the sample library and a stand-in ledger check: each
 * row of the story's matrix it sees (passed, sample missing, decrypt failed, count mismatch, replay missing), a manifest
 * that cannot be read, every check run when several fail, and the exit statuses.
 */
class RestoreCheckTest {

    private static final UUID OWNER = UUID.fromString("0f000000-0000-4000-8000-000000000001");
    private static final UUID SYSTEM = UUID.fromString("0f000000-0000-4000-8000-000000000002");

    @TempDir
    private Path folder;

    private final SampleLibraryReadBack sample = mock(SampleLibraryReadBack.class);
    private final AccountDeletion deletion = mock(AccountDeletion.class);
    private final RestoreCheck check = new RestoreCheck(sample, deletion);

    private Path manifest(String json) throws Exception {
        return Files.writeString(folder.resolve("manifest.json"), json, StandardCharsets.UTF_8);
    }

    private Path manifest(long passages, long pieces) throws Exception {
        return manifest("{\"version\": 1, \"createdAt\": \"2026-12-04T05:30:00Z\", \"backendImage\": \"b:1\","
                + " \"sample\": {\"ownerId\": \"" + OWNER + "\", \"systemId\": \"" + SYSTEM + "\", \"passages\": "
                + passages + ", \"filePieces\": " + pieces + "}}");
    }

    private void found(long passages, long pieces, long passageFailures, long pieceFailures) {
        when(sample.readBack()).thenReturn(Optional.of(new SampleLibraryReadBack.ReadBack(OWNER, SYSTEM, passages,
                pieces, passageFailures, pieceFailures, passageFailures + pieceFailures > 0 ? UUID.randomUUID() : null)));
    }

    private void ledger(int confirmed, UUID... notApplied) {
        when(deletion.ledgerApplied()).thenReturn(new AccountDeletion.LedgerCheck(confirmed, List.of(notApplied)));
    }

    @Test
    void aLibraryThatDecryptsAndMatchesTheManifestWithTheReplayAppliedPasses() throws Exception {
        found(1200, 64, 0, 0);
        ledger(2);

        RestoreCheck.Outcome outcome = check.run(manifest(1200, 64));

        assertThat(outcome.passed()).isTrue();
        assertThat(outcome.exitStatus()).isZero();
    }

    @Test
    void aBackupWithoutTheSampleLibraryOrACopyWithoutItFailsSampleMissing() throws Exception {
        found(10, 1, 0, 0);
        ledger(0);
        RestoreCheck.Outcome noneInTheBackup = check.run(manifest("{\"version\": 1, \"sample\": null}"));

        when(sample.readBack()).thenReturn(Optional.empty());
        RestoreCheck.Outcome noneInTheCopy = check.run(manifest(10, 1));

        for (RestoreCheck.Outcome outcome : List.of(noneInTheBackup, noneInTheCopy)) {
            assertThat(outcome.failures()).containsExactly(RestoreCheck.Failure.SAMPLE);
            assertThat(outcome.exitStatus()).isEqualTo(72);
        }
    }

    @Test
    void aSampleLibrarySetUpButEmptyProvesNothingAndFailsSampleMissing() throws Exception {
        found(0, 0, 0, 0);
        ledger(0);

        RestoreCheck.Outcome outcome = check.run(manifest(0, 0));

        assertThat(outcome.failures()).containsExactly(RestoreCheck.Failure.SAMPLE);
        assertThat(outcome.exitStatus()).isEqualTo(72);
    }

    @Test
    void aPassageOrPieceThatDoesNotDecryptFailsDecryptFailed() throws Exception {
        ledger(0);
        found(1200, 64, 1, 0);
        assertThat(check.run(manifest(1200, 64)).failures()).containsExactly(RestoreCheck.Failure.DECRYPT);

        found(1200, 64, 0, 3);
        RestoreCheck.Outcome outcome = check.run(manifest(1200, 64));
        assertThat(outcome.failures()).containsExactly(RestoreCheck.Failure.DECRYPT);
        assertThat(outcome.exitStatus()).isEqualTo(73);

        when(sample.readBack()).thenThrow(new IllegalStateException("no database"));
        assertThat(check.run(manifest(1200, 64)).failures()).containsExactly(RestoreCheck.Failure.DECRYPT);
    }

    @Test
    void countsOrAnOwnerOtherThanTheManifestsFailCountMismatch() throws Exception {
        ledger(0);
        found(1199, 64, 0, 0);
        assertThat(check.run(manifest(1200, 64)).exitStatus()).isEqualTo(74);
        found(1200, 63, 0, 0);
        assertThat(check.run(manifest(1200, 64)).failures()).containsExactly(RestoreCheck.Failure.COUNTS);

        when(sample.readBack()).thenReturn(Optional.of(new SampleLibraryReadBack.ReadBack(UUID.randomUUID(), SYSTEM,
                1200, 64, 0, 0, null)));
        assertThat(check.run(manifest(1200, 64)).failures()).containsExactly(RestoreCheck.Failure.COUNTS);
    }

    @Test
    void anAccountTheLedgerConfirmsThatIsStillActiveFailsReplayMissingAsDoesAnUnreadableLedger() throws Exception {
        found(1200, 64, 0, 0);
        ledger(3, UUID.randomUUID());

        RestoreCheck.Outcome outcome = check.run(manifest(1200, 64));
        assertThat(outcome.failures()).containsExactly(RestoreCheck.Failure.REPLAY);
        assertThat(outcome.exitStatus()).isEqualTo(75);

        when(deletion.ledgerApplied()).thenThrow(new java.io.UncheckedIOException(new java.io.IOException("gone")));
        assertThat(check.run(manifest(1200, 64)).failures()).containsExactly(RestoreCheck.Failure.REPLAY);
    }

    @Test
    void everyCheckRunsAndTheFirstFailureInOrderGivesTheExitStatus() throws Exception {
        found(5, 1, 2, 0);
        ledger(1, UUID.randomUUID());

        RestoreCheck.Outcome outcome = check.run(manifest(1200, 64));

        assertThat(outcome.failures()).containsExactly(RestoreCheck.Failure.DECRYPT, RestoreCheck.Failure.COUNTS,
                RestoreCheck.Failure.REPLAY);
        assertThat(outcome.exitStatus()).isEqualTo(73);
    }

    @Test
    void aMissingOrMalformedManifestFailsManifestInvalidAndTheOtherChecksStillRun() throws Exception {
        found(1200, 64, 0, 0);
        ledger(1, UUID.randomUUID());

        RestoreCheck.Outcome missing = check.run(folder.resolve("none.json"));
        assertThat(missing.failures()).containsExactly(RestoreCheck.Failure.MANIFEST, RestoreCheck.Failure.REPLAY);
        assertThat(missing.exitStatus()).isEqualTo(71);

        for (String malformed : List.of("not json", "[]", "{\"sample\": null}", "{\"version\": 2, \"sample\": null}",
                "{\"version\": 1}", "{\"version\": 1, \"sample\": 3}",
                "{\"version\": 1, \"sample\": {\"ownerId\": \"x\", \"passages\": 1, \"filePieces\": 1}}",
                "{\"version\": 1, \"sample\": {\"ownerId\": \"" + OWNER + "\", \"passages\": -1, \"filePieces\": 1}}",
                "{\"version\": 1, \"sample\": {\"ownerId\": \"" + OWNER + "\", \"passages\": 1}}",
                "{\"version\": 1, \"sample\": {\"ownerId\": \"" + OWNER + "\", \"systemId\": 4, \"passages\": 1,"
                        + " \"filePieces\": 1}}")) {
            assertThat(RestoreCheck.manifest(manifest(malformed))).as(malformed).isEmpty();
        }
        Files.write(folder.resolve("large.json"), new byte[(int) RestoreCheck.MANIFEST_MAX_BYTES + 1]);
        assertThat(RestoreCheck.manifest(folder.resolve("large.json"))).isEmpty();
    }

    @Test
    void aManifestWithoutASystemIdComparesTheOwnerAndCountsOnly() throws Exception {
        found(7, 2, 0, 0);
        ledger(0);

        Path file = manifest("{\"version\": 1, \"sample\": {\"ownerId\": \"" + OWNER + "\", \"passages\": 7,"
                + " \"filePieces\": 2}, \"extra\": true}");

        assertThat(RestoreCheck.manifest(file)).hasValue(new RestoreCheck.Manifest(
                new RestoreCheck.ManifestSample(OWNER, null, 7, 2)));
        assertThat(check.run(file).passed()).isTrue();
    }
}
