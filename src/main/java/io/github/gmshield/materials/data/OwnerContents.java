package io.github.gmshield.materials.data;

import java.util.List;
import java.util.UUID;

/**
 * Every passage and every stored file of one owner (Story 10.6 part B: the restore check reads the whole sample library
 * back). Plain reads that name the owner, each in the caller's transaction or none.
 */
public interface OwnerContents {

    /** A passage's encrypted fields, by its id. {@code toString} shows the id and lengths only. */
    record SealedPassage(UUID id, byte[] text, byte[] place) {
        @Override
        public boolean equals(Object other) {
            return other instanceof SealedPassage that && id.equals(that.id)
                    && java.util.Arrays.equals(text, that.text) && java.util.Arrays.equals(place, that.place);
        }

        @Override
        public int hashCode() {
            return 31 * id.hashCode() + java.util.Arrays.hashCode(text) + java.util.Arrays.hashCode(place);
        }

        @Override
        public String toString() {
            return "SealedPassage[id=" + id + ", text=" + text.length + " bytes, place=" + place.length + " bytes]";
        }
    }

    /** A file of the encrypted file store and its piece count. */
    record StoredFile(UUID fileId, int pieceCount) {
    }

    /** At most {@code limit} of the owner's passages whose id is after {@code after} (null: from the first), by id. */
    List<SealedPassage> passagesAfter(UUID ownerId, UUID after, int limit);

    /**
     * The owner's files with their piece counts, by file id: every {@code version_file}, and every {@code complete}
     * upload (the raw file a version is ingested from). An open, failed or removing upload is not a stored file.
     */
    List<StoredFile> storedFiles(UUID ownerId);
}
