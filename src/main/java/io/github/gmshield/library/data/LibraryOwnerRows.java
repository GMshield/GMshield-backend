package io.github.gmshield.library.data;

import java.util.UUID;

/**
 * The library's own rows of one owner, removed last when its account is deleted (Story 8.7): its rolls, Shields,
 * campaigns and systems (JPA), its row of {@code campaign_fingerprint_backfill} and every {@code deletion} row of the
 * owner but the account's own. Joins the caller's transaction, which must exist; every module's rows that name these
 * are gone by then.
 */
public interface LibraryOwnerRows {

    /** Deletes them, keeping the deletion row {@code keepDeletionId}; answers how many rows went. */
    int deleteAll(UUID ownerId, UUID keepDeletionId);
}
