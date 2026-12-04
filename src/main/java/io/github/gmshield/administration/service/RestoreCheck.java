package io.github.gmshield.administration.service;

import io.github.gmshield.accounts.service.AccountDeletion;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.spi.LoggingEventBuilder;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The restore check (Story 10.6 part B, AD-30, NFR-13): after a backup was restored into a throwaway copy and the
 * backend started there in the restore-check mode ({@code GMSHIELD_RESTORE_CHECK}, Flyway and the ledger's replay
 * done as at any start), {@link #run} proves the copy can be used:
 *
 * <ol>
 *   <li>the backup's manifest, written by GMshield-pipeline's backup, can be read: {@value #MANIFEST_INVALID} otherwise;</li>
 *   <li>the sample library is there, in the manifest and in the copy, and not empty (the manifest counts at least one
 *       passage or file piece): {@value #SAMPLE_MISSING} otherwise;</li>
 *   <li>as the reserved owner every passage and every file piece of it decrypts ({@link SampleLibraryReadBack}):
 *       {@value #DECRYPT_FAILED} otherwise, also when the library cannot be read at all (a database error);</li>
 *   <li>their counts and the reserved owner are the manifest's: {@value #COUNT_MISMATCH} otherwise;</li>
 *   <li>every account the deletion ledger confirms is {@code deleting} or gone ({@link AccountDeletion#ledgerApplied}):
 *       {@value #REPLAY_MISSING} otherwise.</li>
 * </ol>
 *
 * The checks run in that order and do not stop at the first failure; the first failing one gives the exit status. Two
 * are skipped when what they need is missing: with an unreadable manifest, the sample and count checks (nothing to
 * compare with; the read-back and its decryption still run); when the read-back throws, the sample and count checks
 * (only {@value #DECRYPT_FAILED} is reported for it). The ledger check always runs. One line, {@code restore_check.passed}
 * or {@code restore_check.failed}, carries the codes, ids and counts, never any content. A start that fails (a Flyway
 * error among others) never reaches this class: {@code GmshieldApplication} logs {@value #START_FAILED} itself.
 */
@Service
public class RestoreCheck {

    public static final String START_FAILED = "start_failed";
    public static final String MANIFEST_INVALID = "manifest_invalid";
    public static final String SAMPLE_MISSING = "sample_missing";
    public static final String DECRYPT_FAILED = "decrypt_failed";
    public static final String COUNT_MISMATCH = "count_mismatch";
    public static final String REPLAY_MISSING = "replay_missing";
    /** Exit status of a check that passed. */
    public static final int EXIT_PASSED = 0;
    /** Exit status of a start that failed before the check. */
    public static final int EXIT_START_FAILED = 70;
    /** The manifest is small: a larger file is not one. */
    static final long MANIFEST_MAX_BYTES = 64 * 1024;
    /** At most this many account ids in the line; the count is always there. */
    static final int IDS_LOGGED = 10;
    private static final Logger log = LoggerFactory.getLogger(RestoreCheck.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** A failed check: its code and its exit status. */
    public enum Failure {
        MANIFEST(MANIFEST_INVALID, 71),
        SAMPLE(SAMPLE_MISSING, 72),
        DECRYPT(DECRYPT_FAILED, 73),
        COUNTS(COUNT_MISMATCH, 74),
        REPLAY(REPLAY_MISSING, 75);

        private final String code;
        private final int exitStatus;

        Failure(String code, int exitStatus) {
            this.code = code;
            this.exitStatus = exitStatus;
        }

        public String code() {
            return code;
        }

        public int exitStatus() {
            return exitStatus;
        }
    }

    /** The sample library as the backup counted it: its reserved owner and system, its passages and file pieces. */
    public record ManifestSample(UUID ownerId, UUID systemId, long passages, long filePieces) {
    }

    /** A manifest that could be read: its sample library, null when the backup had none ({@code "sample": null}). */
    public record Manifest(ManifestSample sample) {
    }

    /** What the checks found: the failed ones in order, none when the check passed. */
    public record Outcome(List<Failure> failures) {
        public Outcome {
            failures = List.copyOf(failures);
        }

        public boolean passed() {
            return failures.isEmpty();
        }

        /** {@value #EXIT_PASSED}, or the first failure's status. */
        public int exitStatus() {
            return failures.isEmpty() ? EXIT_PASSED : failures.getFirst().exitStatus();
        }
    }

    private final SampleLibraryReadBack sample;
    private final AccountDeletion deletion;

    RestoreCheck(SampleLibraryReadBack sample, AccountDeletion deletion) {
        this.sample = sample;
        this.deletion = deletion;
    }

    /** Runs every check against the manifest at {@code manifest}, as the class says, and logs the one line. */
    public Outcome run(Path manifest) {
        long started = System.nanoTime();
        List<Failure> failures = new ArrayList<>();
        List<String> errors = new ArrayList<>();

        Optional<Manifest> read = manifest(manifest);
        if (read.isEmpty()) {
            failures.add(Failure.MANIFEST);
        }
        ManifestSample expected = read.map(Manifest::sample).orElse(null);

        SampleLibraryReadBack.ReadBack found = null;
        try {
            found = sample.readBack().orElse(null);
            if (read.isPresent() && (expected == null || found == null || isEmpty(expected))) {
                failures.add(Failure.SAMPLE);
            }
        } catch (RuntimeException failure) {
            // The library could not be read at all: nothing of it was proved.
            failures.add(Failure.DECRYPT);
            errors.add("sample:" + failure.getClass().getName());
        }
        if (found != null && found.failed()) {
            failures.add(Failure.DECRYPT);
        }
        if (found != null && expected != null && !matches(expected, found)) {
            failures.add(Failure.COUNTS);
        }

        AccountDeletion.LedgerCheck ledger = null;
        try {
            ledger = deletion.ledgerApplied();
            if (!ledger.notApplied().isEmpty()) {
                failures.add(Failure.REPLAY);
            }
        } catch (RuntimeException failure) {
            failures.add(Failure.REPLAY);
            errors.add("ledger:" + failure.getClass().getName());
        }

        Outcome outcome = new Outcome(failures.stream().distinct().sorted().toList());
        log(outcome, expected, found, ledger, errors, (System.nanoTime() - started) / 1_000_000_000L);
        return outcome;
    }

    /** The one line: codes, ids and counts. */
    private static void log(Outcome outcome, ManifestSample expected, SampleLibraryReadBack.ReadBack found,
                            AccountDeletion.LedgerCheck ledger, List<String> errors, long seconds) {
        LoggingEventBuilder line;
        if (outcome.passed()) {
            line = log.atInfo();
        } else {
            line = log.atError().addKeyValue("code", outcome.failures().getFirst().code())
                    .addKeyValue("codes", outcome.failures().stream().map(Failure::code)
                            .collect(Collectors.joining(",")));
        }
        if (expected != null) {
            line.addKeyValue("expectedOwnerId", expected.ownerId()).addKeyValue("expectedPassages", expected.passages())
                    .addKeyValue("expectedFilePieces", expected.filePieces());
            if (expected.systemId() != null) {
                line.addKeyValue("expectedSystemId", expected.systemId());
            }
        }
        if (found != null) {
            line.addKeyValue("ownerId", found.ownerId()).addKeyValue("systemId", found.systemId())
                    .addKeyValue("passages", found.passages()).addKeyValue("filePieces", found.filePieces())
                    .addKeyValue("passageFailures", found.passageFailures())
                    .addKeyValue("pieceFailures", found.pieceFailures());
            if (found.firstFailedId() != null) {
                line.addKeyValue("firstFailedId", found.firstFailedId());
            }
        }
        if (ledger != null) {
            line.addKeyValue("ledgerConfirmed", ledger.confirmed())
                    .addKeyValue("replayMissing", ledger.notApplied().size());
            if (!ledger.notApplied().isEmpty()) {
                line.addKeyValue("replayMissingIds", ledger.notApplied().stream().limit(IDS_LOGGED)
                        .map(UUID::toString).collect(Collectors.joining(",")));
            }
        }
        if (!errors.isEmpty()) {
            line.addKeyValue("errorTypes", String.join(",", errors));
        }
        line.addKeyValue("seconds", seconds).log(outcome.passed() ? "restore_check.passed" : "restore_check.failed");
    }

    /** A library set up without any passage or piece: nothing of it could be proved. */
    private static boolean isEmpty(ManifestSample expected) {
        return expected.passages() == 0 && expected.filePieces() == 0;
    }

    private static boolean matches(ManifestSample expected, SampleLibraryReadBack.ReadBack found) {
        return expected.ownerId().equals(found.ownerId())
                && (expected.systemId() == null || expected.systemId().equals(found.systemId()))
                && expected.passages() == found.passages() && expected.filePieces() == found.filePieces();
    }

    /**
     * The manifest at {@code file}; empty when the file is missing, too large or not a manifest of version 1. Never logs
     * its content.
     */
    static Optional<Manifest> manifest(Path file) {
        JsonNode root;
        try {
            if (!Files.isRegularFile(file) || Files.size(file) > MANIFEST_MAX_BYTES) {
                return Optional.empty();
            }
            try (InputStream in = Files.newInputStream(file)) {
                root = JSON.readTree(in);
            }
        } catch (IOException | JacksonException | SecurityException unreadable) {
            return Optional.empty();
        }
        return manifest(root);
    }

    /** The manifest in {@code root}, as {@link #manifest(Path)} says. */
    static Optional<Manifest> manifest(JsonNode root) {
        if (root == null || !root.isObject() || !root.path("version").isIntegralNumber()
                || root.path("version").asLong() != 1 || !root.has("sample")) {
            return Optional.empty();
        }
        JsonNode sampleNode = root.get("sample");
        if (sampleNode.isNull()) {
            return Optional.of(new Manifest(null));
        }
        if (!sampleNode.isObject()) {
            return Optional.empty();
        }
        Optional<UUID> owner = uuid(sampleNode.path("ownerId"));
        JsonNode system = sampleNode.path("systemId");
        Optional<UUID> systemId = uuid(system);
        JsonNode passages = sampleNode.path("passages");
        JsonNode pieces = sampleNode.path("filePieces");
        if (owner.isEmpty() || (!system.isMissingNode() && !system.isNull() && systemId.isEmpty())
                || !passages.isIntegralNumber() || passages.asLong() < 0
                || !pieces.isIntegralNumber() || pieces.asLong() < 0) {
            return Optional.empty();
        }
        return Optional.of(new Manifest(new ManifestSample(owner.get(), systemId.orElse(null), passages.asLong(),
                pieces.asLong())));
    }

    private static Optional<UUID> uuid(JsonNode node) {
        if (!node.isString()) {
            return Optional.empty();
        }
        try {
            return Optional.of(UUID.fromString(node.asString()));
        } catch (IllegalArgumentException notAnId) {
            return Optional.empty();
        }
    }
}
