package io.github.gmshield.conversations.data;

import java.util.UUID;

/**
 * Every row of the conversations module of one owner (Story 8.7: its account is deleted): its conversations with
 * their turns, event batches, references and materials switched off, its searches with their results, and its rule and
 * balance checks with their conflicts, records and values. Joins the caller's transaction, which must exist.
 */
public interface ConversationOwnerRows {

    /** Deletes them; answers how many rows went. */
    int deleteAll(UUID ownerId);
}
