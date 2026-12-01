package io.github.gmshield.exports.data;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * {@code data_export} (Story 8.6 part B, V62), at most one row per owner. Not a library table: it holds ids, a state,
 * sizes and times only, so it is read and written through JDBC, without {@code @TenantId}. Every write and every read
 * by owner names the owner, and joins the caller's transaction when there is one; {@link #preparing} and
 * {@link #expired} alone read across owners, for the sweep, which then works as each owner.
 */
public interface DataExportStore {

    /** The owner's export, whatever its state; empty when there is none. */
    Optional<DataExportRow> find(UUID ownerId);

    /** Stores a new export unless the owner has one already: whether it was stored. */
    boolean insert(DataExportRow row);

    /** Removes the owner's export {@code id}: false when it is unknown or another's. */
    boolean delete(UUID ownerId, UUID id);

    /**
     * The pass of the owner's preparing export {@code id} writes the file {@code fileId} from now on (the file of an
     * earlier pass, if any, is the caller's to remove): false when the export is unknown, another's or not preparing.
     */
    boolean startFile(UUID ownerId, UUID id, UUID fileId);

    /**
     * The owner's preparing export {@code id}, whose pass wrote the file {@code fileId}, is ready at {@code at} with
     * that file's size and pieces: false when it is unknown, another's, not preparing or names another file (nothing
     * changes then).
     */
    boolean ready(UUID ownerId, UUID id, UUID fileId, long sizeBytes, int pieceCount, Instant at);

    /** The owner's preparing export {@code id} failed: no file is kept. False when it is unknown, another's or not preparing. */
    boolean failed(UUID ownerId, UUID id);

    /** At most {@code limit} exports of every owner still preparing, the oldest asked for first. */
    List<DataExportRow> preparing(int limit);

    /** At most {@code limit} exports of every owner whose time ended at {@code now} or before, whatever their state. */
    List<DataExportRow> expired(Instant now, int limit);
}
