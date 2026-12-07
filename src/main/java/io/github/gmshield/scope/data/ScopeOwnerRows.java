package io.github.gmshield.scope.data;

import java.util.UUID;

/**
 * Every row of the scope module of one owner (Story 8.7: its account is deleted): its campaigns' stored settings and
 * materials switched off. Joins the caller's transaction, which must exist.
 */
public interface ScopeOwnerRows {

    /** Deletes them; answers how many rows went. */
    int deleteAll(UUID ownerId);
}
