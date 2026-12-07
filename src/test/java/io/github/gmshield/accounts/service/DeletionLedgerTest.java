package io.github.gmshield.accounts.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

/**
 * The deletion ledger (Story 8.7): its lines read back, a pending and a confirmed line of one account merged as
 * confirmed, malformed and blank lines skipped, and a folder that cannot be written refused outside test mode and only
 * warned about in test mode.
 */
class DeletionLedgerTest {

    private static final Instant AT = Instant.parse("2026-12-01T12:00:00Z");

    @TempDir
    private Path folder;

    @Test
    void linesAreReadBackEachAccountOnceConfirmedWhenAnyLineIsAndMalformedOnesAreSkipped() throws Exception {
        DeletionLedger ledger = new DeletionLedger(folder, new MockEnvironment());
        UUID confirmed = UUID.randomUUID();
        UUID pending = UUID.randomUUID();
        // The file is there, empty, from the start: the volume always holds it (the develop pipeline's NFR-1 check).
        assertThat(folder.resolve(DeletionLedger.FILE)).isEmptyFile();
        assertThat(ledger.entries()).isEmpty();

        ledger.pending(confirmed, AT);
        ledger.pending(pending, AT);
        ledger.confirmed(confirmed, AT);
        Files.writeString(folder.resolve(DeletionLedger.FILE), "\n   \nnot-an-id " + AT + " confirmed\n"
                + UUID.randomUUID() + " " + AT + " done\n" + UUID.randomUUID() + "\n" + UUID.randomUUID() + " "
                + AT + " confirmed extra\n", StandardCharsets.US_ASCII, java.nio.file.StandardOpenOption.APPEND);

        assertThat(ledger.entries()).containsExactly(new DeletionLedger.Entry(confirmed, true),
                new DeletionLedger.Entry(pending, false));
        assertThat(Files.readAllLines(folder.resolve(DeletionLedger.FILE)).getFirst())
                .isEqualTo(confirmed + " " + AT + " pending");
    }

    @Test
    void aFolderThatCannotBeWrittenIsRefusedOutsideTestModeAndOnlyWarnedAboutInTestMode() throws Exception {
        Path file = Files.writeString(folder.resolve("a-file"), "x");
        Path underAFile = file.resolve("ledger");

        assertThatThrownBy(() -> new DeletionLedger(underAFile, new MockEnvironment()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("ledger-dir");

        MockEnvironment testMode = new MockEnvironment();
        testMode.setActiveProfiles("test-mode");
        assertThat(new DeletionLedger(underAFile, testMode)).isNotNull();
    }
}
