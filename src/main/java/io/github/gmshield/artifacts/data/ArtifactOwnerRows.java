package io.github.gmshield.artifacts.data;

import java.util.UUID;

/**
 * Every row of the artifacts module of one owner (Story 8.7: its account is deleted): its artifacts' index rows and
 * index removals, copied references, shares and versions. The artifacts' identities are {@code knowledge}'s records,
 * which go after. Joins the caller's transaction, which must exist.
 */
public interface ArtifactOwnerRows {

    /** Deletes them; answers how many rows went. */
    int deleteAll(UUID ownerId);
}
