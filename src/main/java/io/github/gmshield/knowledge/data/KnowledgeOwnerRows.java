package io.github.gmshield.knowledge.data;

import java.util.UUID;

/**
 * Every row of the knowledge module of one owner (Story 8.7: its account is deleted): its records (extracted ones,
 * tombstones and artifacts alike) with their relations and passage links, its terms with their aliases, its record
 * types and its proposals. Joins the caller's transaction, which must exist; the rows of other modules that name a
 * record (artifact versions, shares and references; rule and balance checks) are gone by then.
 */
public interface KnowledgeOwnerRows {

    /** Deletes them; answers how many rows went. */
    int deleteAll(UUID ownerId);
}
