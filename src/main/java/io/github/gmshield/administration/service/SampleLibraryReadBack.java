package io.github.gmshield.administration.service;

import java.util.Optional;
import java.util.UUID;

/**
 * The restore check's read of the sample library (Story 10.6 part B), a port the module that holds materials implements,
 * as {@link SampleLibrarySetUp} is, so the administration reads no library content (AD-30): as the reserved owner,
 * every passage (its text and its place) and every piece of every stored file is decrypted, one at a time, and dropped.
 * The answer carries ids and counts only.
 */
public interface SampleLibraryReadBack {

    /**
     * What was read: the reserved owner and its system, how many passages and file pieces there are, how many of each
     * could not be decrypted (or, for a piece, read), and the id of the first passage or file that failed (null when
     * none did).
     */
    record ReadBack(UUID ownerId, UUID systemId, long passages, long filePieces, long passageFailures,
                    long pieceFailures, UUID firstFailedId) {

        /** Whether anything failed. */
        public boolean failed() {
            return passageFailures > 0 || pieceFailures > 0;
        }
    }

    /** Reads the whole sample library back, as the interface says; empty when it is not set up (no reserved system). */
    Optional<ReadBack> readBack();
}
