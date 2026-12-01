package io.github.gmshield.accounts.service;

import io.github.gmshield.shared.service.StartupSettings;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

/**
 * The list of deleted accounts kept outside the backups (Story 8.7): an append-only file,
 * {@value #FILE}, in {@code gmshield.accounts.ledger-dir}, a volume of its own ({@code gmshield-backend-ledger}) that
 * the backups leave out. Each line is an account's id, a time and a word, nothing else (no name, no address):
 * {@value #PENDING}, written and forced to disk last in the confirmation's transaction, before it commits; then
 * {@value #CONFIRMED}, written and forced once it committed. {@link AccountDeletion#replay} reads it at each start and
 * deletes again each confirmed account that exists and is not {@code deleting} (a restore of an older backup brought it
 * back). A pending line alone is harmless: its confirmation may never have committed, so the replay skips an account
 * it finds {@code active}; one it finds {@code deleting} or gone did commit, and the replay then adds the confirmed
 * line the confirmation could not write.
 *
 * <p>Outside test mode the backend refuses to start when the folder cannot be created or written; in test mode it only
 * says so in a line.
 */
@Component
public class DeletionLedger {

    static final String FILE = "account-deletions.log";
    static final String PENDING = "pending";
    static final String CONFIRMED = "confirmed";
    private static final Logger log = LoggerFactory.getLogger(DeletionLedger.class);

    private final Path file;

    DeletionLedger(@Value("${gmshield.accounts.ledger-dir}") Path directory, Environment environment) {
        Path folder = directory.toAbsolutePath().normalize();
        this.file = folder.resolve(FILE);
        boolean testMode = environment.acceptsProfiles(Profiles.of(StartupSettings.TEST_MODE_PROFILE));
        if (!writable(folder)) {
            if (!testMode) {
                throw new IllegalStateException("gmshield.accounts.ledger-dir is not a writable folder");
            }
            log.atWarn().log("account.ledger_not_writable");
        }
    }

    /**
     * Whether the folder exists (created if missing) and a file can be written in it. The ledger's file is created empty
     * when missing, so the volume always holds it (the develop pipeline's NFR-1 check searches every mounted volume and
     * refuses one that holds no file).
     */
    private boolean writable(Path folder) {
        try {
            Files.createDirectories(folder);
            Path probe = Files.createTempFile(folder, ".probe", ".tmp");
            Files.delete(probe);
            if (Files.notExists(file)) {
                Files.createFile(file);
            }
            return true;
        } catch (IOException | UnsupportedOperationException | SecurityException refused) {
            return false;
        }
    }

    /** Appends the account's pending line and forces it to disk; a failure throws, so the confirmation rolls back. */
    public void pending(UUID accountId, Instant at) {
        append(accountId, at, PENDING);
    }

    /** Appends the account's confirmed line, once its confirmation committed, and forces it to disk. */
    public void confirmed(UUID accountId, Instant at) {
        append(accountId, at, CONFIRMED);
    }

    private synchronized void append(UUID accountId, Instant at, String word) {
        byte[] line = (accountId + " " + at + " " + word + "\n").getBytes(StandardCharsets.US_ASCII);
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                StandardOpenOption.APPEND)) {
            ByteBuffer buffer = ByteBuffer.wrap(line);
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
            channel.force(true);
        } catch (IOException e) {
            throw new UncheckedIOException("deletion ledger not written", e);
        }
        syncFolder();
        log.atInfo().addKeyValue("accountId", accountId).addKeyValue("entry", word).log("account.ledger_appended");
    }

    /** An account the ledger lists, and whether a confirmed line names it. */
    public record Entry(UUID accountId, boolean confirmed) {
    }

    /**
     * The accounts the ledger lists, each once, in the order first written, confirmed when any of its lines is; a line
     * that is not the ledger's is skipped.
     */
    public synchronized List<Entry> entries() {
        List<String> lines;
        try {
            lines = Files.readAllLines(file, StandardCharsets.US_ASCII);
        } catch (NoSuchFileException none) {
            return List.of();
        } catch (IOException e) {
            throw new UncheckedIOException("deletion ledger not read", e);
        }
        Map<UUID, Boolean> found = new LinkedHashMap<>();
        int skipped = 0;
        for (String line : lines) {
            String[] parts = line.strip().split(" ");
            try {
                if (parts.length != 3 || !(PENDING.equals(parts[2]) || CONFIRMED.equals(parts[2]))) {
                    throw new IllegalArgumentException("not a ledger line");
                }
                found.merge(UUID.fromString(parts[0]), CONFIRMED.equals(parts[2]), Boolean::logicalOr);
            } catch (IllegalArgumentException notALine) {
                skipped += line.isBlank() ? 0 : 1;
            }
        }
        if (skipped > 0) {
            log.atWarn().addKeyValue("skipped", skipped).log("account.ledger_lines_skipped");
        }
        List<Entry> entries = new ArrayList<>();
        found.forEach((id, confirmed) -> entries.add(new Entry(id, confirmed)));
        return entries;
    }

    /** Makes a new file's name durable too, where the platform lets a folder be opened. */
    private void syncFolder() {
        try (FileChannel channel = FileChannel.open(file.getParent(), StandardOpenOption.READ)) {
            channel.force(true);
        } catch (IOException | UnsupportedOperationException notOnThisPlatform) {
            // The line itself is forced; only a brand-new file's name could be lost, on a platform that cannot sync it.
        }
    }
}
