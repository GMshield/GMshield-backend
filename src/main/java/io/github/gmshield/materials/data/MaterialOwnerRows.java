package io.github.gmshield.materials.data;

import java.util.UUID;

/**
 * Every row of the materials module of one owner (Story 8.7: its account is deleted): its materials with their
 * attachments and versions, and every row a version holds (page views, passages, outlines, page ranges, files, uploads,
 * steps, index changes) or that a removal left (index and record removals). Joins the caller's transaction, which must
 * exist; the rows of other modules that name them (records, proposals) are gone by then.
 */
public interface MaterialOwnerRows {

    /** Deletes them; answers how many rows went. */
    int deleteAll(UUID ownerId);
}
