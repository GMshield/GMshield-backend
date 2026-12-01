package io.github.gmshield.exports.service;

import io.github.gmshield.exports.data.DataExportRow;
import io.github.gmshield.exports.data.DataExportStore;
import io.github.gmshield.library.service.Language;
import io.github.gmshield.shared.service.Ids;
import io.github.gmshield.shared.service.OwnerContext;
import io.github.gmshield.vault.service.FileStore;
import java.io.IOException;
import java.io.OutputStream;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The export of an account's data (Story 8.6 part B): a recorded process that resumes after a restart, one export per
 * account at a time, in the {@code data_export} row of its owner.
 *
 * <ul>
 *   <li>{@link #request}: no export, or a {@code ready} or {@code failed} one, starts a new {@code preparing} export
 *       (the old one's file and row go); a {@code preparing} one is answered as it is. After the commit a one-shot pass
 *       runs at once ({@link DataExportSweepSchedule}).</li>
 *   <li>A pass ({@link #run}) records a new file for the export, removes the file of an earlier pass (a restart cut
 *       it), writes the archive ({@link ExportArchive}) as encrypted 4 MiB pieces through {@link FileStore} as it is
 *       zipped, never whole in memory, then marks the export {@code ready} with its size. A read that fails marks it
 *       {@code failed} and keeps no file.</li>
 *   <li>{@link #download}: the owner's {@code ready} export by id streams its pieces; once the whole archive was
 *       written to the client, {@link #delivered} removes its file and its row. A download cut part-way removes
 *       nothing.</li>
 *   <li>{@link #sweep}: at the start and every {@code gmshield.exports.sweep-every}, a pass of every export still
 *       preparing, and the removal (file, then row) of every export {@code gmshield.exports.keep-for} (24 h) after it was
 *       asked for, whatever its state.</li>
 * </ul>
 *
 * Everything acts for the owner of the work ({@link OwnerContext}): another account's export is "not found". Two passes
 * of one export never run at once in this backend. Logs carry ids, counts and sizes only.
 */
@Service
public class DataExports {

    static final int BATCH = 20;
    /** Story 8.7: how long an account's deletion waits for a running pass of its export before it looks again. */
    static final Duration DELETION_WAIT = Duration.ofSeconds(30);
    private static final Logger log = LoggerFactory.getLogger(DataExports.class);

    private final DataExportStore store;
    private final ExportArchive archive;
    private final FileStore files;
    private final ObjectProvider<PlatformTransactionManager> transactions;
    private final ObjectProvider<DataExportSweepSchedule> schedule;
    private final Clock clock;
    private final Duration keepFor;
    /** The exports whose pass runs here now (package-private for the tests of an account's deletion). */
    final Set<UUID> running = ConcurrentHashMap.newKeySet();

    DataExports(DataExportStore store, ExportArchive archive, FileStore files,
                ObjectProvider<PlatformTransactionManager> transactions,
                ObjectProvider<DataExportSweepSchedule> schedule, ObjectProvider<Clock> clock,
                @Value("${gmshield.exports.keep-for:24h}") Duration keepFor) {
        if (keepFor.isNegative() || keepFor.isZero()) {
            throw new IllegalArgumentException("gmshield.exports.keep-for must be positive");
        }
        this.store = store;
        this.archive = archive;
        this.files = files;
        this.transactions = transactions;
        this.schedule = schedule;
        this.clock = clock.getIfAvailable(Clock::systemUTC);
        this.keepFor = keepFor;
    }

    /**
     * An export as the account reads it: its id, its state ({@code preparing}, {@code ready} or {@code failed}), when it
     * was asked for, when it became ready (null before), until when it is kept, and its size (null until ready).
     */
    public record View(UUID id, String state, Instant requestedAt, Instant readyAt, Instant expiresAt, Long sizeBytes) {

        static View of(DataExportRow row) {
            return new View(row.id(), row.state(), row.requestedAt(), row.readyAt(), row.expiresAt(),
                    DataExportRow.READY.equals(row.state()) ? row.sizeBytes() : null);
        }
    }

    /**
     * A ready export's archive, as the file store holds it: streamed one decrypted piece at a time, never whole in
     * memory, with its size and the date it is named after. {@code toString} names ids and the size only.
     */
    public final class Download {
        private final UUID owner;
        private final UUID exportId;
        private final UUID fileId;
        private final long size;
        private final int pieces;
        private final Instant requestedAt;

        private Download(DataExportRow row) {
            this.owner = row.ownerId();
            this.exportId = row.id();
            this.fileId = row.fileId();
            this.size = row.sizeBytes();
            this.pieces = row.pieceCount();
            this.requestedAt = row.requestedAt();
        }

        public UUID exportId() {
            return exportId;
        }

        public UUID fileId() {
            return fileId;
        }

        public long size() {
            return size;
        }

        /** When the export was asked for: its file is named after that day ({@code gmshield-export-<date>.zip}). */
        public Instant requestedAt() {
            return requestedAt;
        }

        /** Writes the archive, one piece at a time; a piece missing (a removal meanwhile) fails mid-stream. */
        public void writeTo(OutputStream out) throws IOException {
            for (int index = 0; index < pieces; index++) {
                out.write(files.readPiece(owner, fileId, index));
            }
        }

        @Override
        public String toString() {
            return "Download[exportId=" + exportId + ", fileId=" + fileId + ", size=" + size + "]";
        }
    }

    /**
     * The owner asks for an export, as the class says: answers the export now preparing (a new one, or the one already
     * preparing). {@code language} names the README's language.
     */
    public View request(Language language) {
        UUID owner = OwnerContext.require();
        String tag = (language == null ? Language.DEFAULT : language).tag();
        // A ready or failed export's file goes first, so a failure further on leaves nothing kept (removing is idempotent).
        Optional<DataExportRow> before = reading(() -> store.find(owner));
        Instant now = now();
        before.filter(row -> (!DataExportRow.PREPARING.equals(row.state()) || !row.expiresAt().isAfter(now))
                        && row.fileId() != null)
                .ifPresent(row -> files.deleteFile(owner, row.fileId()));
        Started started = writing(() -> {
            Optional<DataExportRow> current = store.find(owner);
            if (current.isPresent() && DataExportRow.PREPARING.equals(current.get().state())
                    && current.get().expiresAt().isAfter(now)) {
                return new Started(current.get(), false, null);
            }
            UUID replaced = null;
            if (current.isPresent()) {
                store.delete(owner, current.get().id());
                replaced = current.get().fileId();
            }
            DataExportRow row = DataExportRow.preparing(Ids.newId(), owner, tag, now, now.plus(keepFor));
            if (!store.insert(row)) {
                // Another request of the same account won meanwhile: its export answers.
                return new Started(store.find(owner).orElseThrow(() -> new IllegalStateException(
                        "exports.export_vanished")), false, null);
            }
            later(owner, row.id());
            return new Started(row, true, replaced);
        });
        if (started.replacedFile() != null) {
            files.deleteFile(owner, started.replacedFile());
        }
        if (started.created()) {
            log.atInfo().addKeyValue("ownerId", owner).addKeyValue("exportId", started.row().id())
                    .addKeyValue("replaced", before.map(DataExportRow::id).orElse(null)).log("export.requested");
        }
        return View.of(started.row());
    }

    private record Started(DataExportRow row, boolean created, UUID replacedFile) {
    }

    /** The owner's export; empty when there is none, or its time has ended (the sweep removes it). */
    public Optional<View> current() {
        UUID owner = OwnerContext.require();
        Instant now = now();
        return reading(() -> store.find(owner)).filter(row -> row.expiresAt().isAfter(now)).map(View::of);
    }

    /**
     * The owner's {@code ready} export {@code exportId}, to stream; empty for an unknown id, another account's, one not
     * ready, one whose time has ended or one already delivered.
     */
    public Optional<Download> download(UUID exportId) {
        UUID owner = OwnerContext.require();
        Instant now = now();
        return reading(() -> store.find(owner)).filter(row -> row.id().equals(exportId))
                .filter(row -> DataExportRow.READY.equals(row.state()) && row.expiresAt().isAfter(now))
                .map(Download::new);
    }

    /**
     * The whole archive of {@code download} reached the client: its file and then its row are removed. Never throws: a
     * removal that fails is logged and left to the sweep (the export's time ends anyway).
     */
    public void delivered(Download download) {
        UUID owner = OwnerContext.require();
        try {
            files.deleteFile(owner, download.fileId());
            writing(() -> store.delete(owner, download.exportId()));
            log.atInfo().addKeyValue("ownerId", owner).addKeyValue("exportId", download.exportId())
                    .addKeyValue("fileId", download.fileId()).addKeyValue("sizeBytes", download.size())
                    .log("export.delivered");
        } catch (RuntimeException failure) {
            log.atWarn().addKeyValue("ownerId", owner).addKeyValue("exportId", download.exportId())
                    .addKeyValue("errorType", failure.getClass().getName()).log("export.removal_deferred");
        }
    }

    /**
     * One sweep: a pass of every export still preparing, and the removal of every export whose time has ended, as its
     * owner. Answers how many it finished or removed. Never throws.
     */
    public int sweep() {
        int done = 0;
        try {
            for (DataExportRow row : store.expired(now(), BATCH)) {
                done += remove(row) ? 1 : 0;
            }
            for (DataExportRow row : store.preparing(BATCH)) {
                done += run(row.ownerId(), row.id()) ? 1 : 0;
            }
        } catch (RuntimeException failure) {
            log.atWarn().addKeyValue("errorType", failure.getClass().getName()).log("export.sweep_failed");
        }
        return done;
    }

    /** Removes an export whose time has ended: its file, then its row. False when that failed (the next sweep tries). */
    private boolean remove(DataExportRow row) {
        try {
            OwnerContext.runAs(row.ownerId(), () -> {
                if (row.fileId() != null) {
                    files.deleteFile(row.ownerId(), row.fileId());
                }
                writing(() -> store.delete(row.ownerId(), row.id()));
            });
            log.atInfo().addKeyValue("ownerId", row.ownerId()).addKeyValue("exportId", row.id())
                    .addKeyValue("state", row.state()).log("export.expired");
            return true;
        } catch (RuntimeException failure) {
            log.atWarn().addKeyValue("ownerId", row.ownerId()).addKeyValue("exportId", row.id())
                    .addKeyValue("errorType", failure.getClass().getName()).log("export.removal_deferred");
            return false;
        }
    }

    /**
     * One pass of the owner's export {@code exportId}, as that owner: whether it became ready now. Never throws: a
     * failure marks it failed (no file kept), as the class says.
     */
    public boolean run(UUID ownerId, UUID exportId) {
        if (!running.add(exportId)) {
            return false;
        }
        try {
            return OwnerContext.callAs(ownerId, () -> pass(exportId));
        } catch (RuntimeException failure) {
            // Before the archive was started (the table out of reach): the export stays preparing, for the sweep.
            log.atWarn().addKeyValue("ownerId", ownerId).addKeyValue("exportId", exportId)
                    .addKeyValue("errorType", failure.getClass().getName()).log("export.pass_deferred");
            return false;
        } finally {
            running.remove(exportId);
        }
    }

    private boolean pass(UUID exportId) {
        UUID owner = OwnerContext.require();
        Optional<DataExportRow> pending = reading(() -> store.find(owner))
                .filter(row -> row.id().equals(exportId) && DataExportRow.PREPARING.equals(row.state()));
        if (pending.isEmpty()) {
            return false;
        }
        DataExportRow row = pending.get();
        UUID fileId = Ids.newId();
        if (!Boolean.TRUE.equals(writing(() -> store.startFile(owner, exportId, fileId)))) {
            return false;
        }
        if (row.fileId() != null) {
            // An earlier pass stopped part-way (a restart): its partial file goes, and this pass starts over.
            files.deleteFile(owner, row.fileId());
            log.atInfo().addKeyValue("ownerId", owner).addKeyValue("exportId", exportId)
                    .addKeyValue("fileId", row.fileId()).log("export.partial_removed");
        }
        Instant started = now();
        ExportArchive.Counts counts;
        long size;
        int pieces;
        try (PieceOutputStream out = new PieceOutputStream(files, owner, fileId)) {
            counts = archive.write(out, Language.fromTag(row.language()).orElse(Language.DEFAULT), started);
            // Closed here (it stores the last piece) so the size and piece count are final; closing again is a no-op.
            out.close();
            size = out.size();
            pieces = out.pieces();
        } catch (RuntimeException failure) {
            fail(owner, exportId, fileId, failure);
            return false;
        } catch (Error error) {
            // Out of memory, a stack overflow...: failed, not left preparing for 24 hours of retries; then on up.
            fail(owner, exportId, fileId, error);
            throw error;
        }
        boolean ready;
        try {
            ready = Boolean.TRUE.equals(writing(() -> store.ready(owner, exportId, fileId, size, pieces, now())));
        } catch (RuntimeException failure) {
            fail(owner, exportId, fileId, failure);
            return false;
        } catch (Error error) {
            fail(owner, exportId, fileId, error);
            throw error;
        }
        if (!ready) {
            // Replaced, removed or taken over meanwhile: this pass's file is nobody's.
            files.deleteFile(owner, fileId);
            return false;
        }
        log.atInfo().addKeyValue("ownerId", owner).addKeyValue("exportId", exportId).addKeyValue("fileId", fileId)
                .addKeyValue("sizeBytes", size).addKeyValue("pieces", pieces)
                .addKeyValue("artifacts", counts.artifacts).addKeyValue("versions", counts.versions)
                .addKeyValue("conversations", counts.conversations).addKeyValue("turns", counts.turns)
                .addKeyValue("materials", counts.materials).addKeyValue("rolls", counts.rolls)
                .addKeyValue("systems", counts.systems).addKeyValue("campaigns", counts.campaigns)
                .addKeyValue("records", counts.records)
                .addKeyValue("millis", Duration.between(started, now()).toMillis()).log("export.ready");
        return true;
    }

    /**
     * Story 8.7 (an account's deletion), in the caller's transaction, as the owner: the owner's export still preparing
     * becomes {@code failed}, so no pass starts on it any more. Answers a time to look again while a pass of it still
     * runs here (it then finds the export failed and removes its own file); empty otherwise.
     */
    public Optional<Instant> stopForDeletion() {
        UUID owner = OwnerContext.require();
        Optional<DataExportRow> found = store.find(owner);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        DataExportRow row = found.get();
        if (DataExportRow.PREPARING.equals(row.state())) {
            store.failed(owner, row.id());
        }
        if (running.contains(row.id())) {
            log.atInfo().addKeyValue("ownerId", owner).addKeyValue("exportId", row.id()).log("export.deletion_waits");
            return Optional.of(now().plus(DELETION_WAIT));
        }
        return Optional.empty();
    }

    /**
     * Story 8.7 (an account's deletion), as the owner: the owner's export goes, its file and then its row, as the sweep
     * removes one; safe to repeat. Fails while a pass of it still runs here, so the deletion's next pass tries again.
     */
    public void removeForDeletion() {
        UUID owner = OwnerContext.require();
        Optional<DataExportRow> found = reading(() -> store.find(owner));
        if (found.isEmpty()) {
            return;
        }
        DataExportRow row = found.get();
        if (running.contains(row.id())) {
            throw new IllegalStateException("exports.pass_running");
        }
        if (row.fileId() != null) {
            files.deleteFile(owner, row.fileId());
        }
        writing(() -> store.delete(owner, row.id()));
        log.atInfo().addKeyValue("ownerId", owner).addKeyValue("exportId", row.id()).log("export.deletion_removed");
    }

    /** The pass failed: its file goes and the export becomes failed. Never throws. */
    private void fail(UUID owner, UUID exportId, UUID fileId, Throwable failure) {
        log.atWarn().addKeyValue("ownerId", owner).addKeyValue("exportId", exportId)
                .addKeyValue("errorType", failure.getClass().getName()).log("export.failed");
        try {
            files.deleteFile(owner, fileId);
            writing(() -> store.failed(owner, exportId));
        } catch (RuntimeException again) {
            // The sweep passes it again (still preparing) or removes it at its time.
            log.atWarn().addKeyValue("ownerId", owner).addKeyValue("exportId", exportId)
                    .addKeyValue("errorType", again.getClass().getName()).log("export.failure_not_recorded");
        }
    }

    /** The one-shot pass, once the caller's transaction commits, when a scheduler runs here; otherwise the sweep. */
    private void later(UUID ownerId, UUID exportId) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    schedule(ownerId, exportId);
                }
            });
            return;
        }
        schedule(ownerId, exportId);
    }

    private void schedule(UUID ownerId, UUID exportId) {
        try {
            DataExportSweepSchedule soon = schedule.getIfAvailable();
            if (soon != null) {
                soon.once(() -> run(ownerId, exportId));
            }
        } catch (RuntimeException failure) {
            // Never the request's failure: the sweep passes every export still preparing.
            log.atWarn().addKeyValue("exportId", exportId).addKeyValue("errorType", failure.getClass().getName())
                    .log("export.not_scheduled");
        }
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private <T> T reading(Supplier<T> read) {
        OwnerContext.require();
        TransactionTemplate template = new TransactionTemplate(transactions.getObject());
        template.setReadOnly(true);
        return template.execute(status -> read.get());
    }

    private <T> T writing(Supplier<T> write) {
        OwnerContext.require();
        return new TransactionTemplate(transactions.getObject()).execute(status -> write.get());
    }
}
