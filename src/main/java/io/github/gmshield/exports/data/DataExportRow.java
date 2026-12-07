package io.github.gmshield.exports.data;

import java.time.Instant;
import java.util.UUID;

/**
 * One row of {@code data_export} (Story 8.6 part B, V62): the account's one export, its state ({@value #PREPARING},
 * {@value #READY} or {@value #FAILED}), the language of its README, its file in the file store (null before a pass
 * starts and once failed), the archive's size and piece count (null until ready), and when it was asked for, finished
 * and expires. It names no content.
 */
public record DataExportRow(UUID id, UUID ownerId, String state, String language, UUID fileId, Long sizeBytes,
                            Integer pieceCount, Instant requestedAt, Instant readyAt, Instant expiresAt) {

    public static final String PREPARING = "preparing";
    public static final String READY = "ready";
    public static final String FAILED = "failed";

    /** A new export, preparing, with no file yet. */
    public static DataExportRow preparing(UUID id, UUID ownerId, String language, Instant requestedAt,
                                          Instant expiresAt) {
        return new DataExportRow(id, ownerId, PREPARING, language, null, null, null, requestedAt, null, expiresAt);
    }
}
