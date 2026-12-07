package io.github.gmshield.library.service;

import java.util.UUID;

/**
 * The last step of an account's deletion (Story 8.7), which {@code accounts} implements so {@code library} depends on no
 * module that holds accounts: once every module removed its rows, the owner's files and its data key are gone, the
 * account's own row goes, in the caller's transaction (with the deletion row that recorded it).
 */
public interface AccountRemoval {

    /** Deletes the account {@code accountId}, if it is still there; safe to repeat. Joins the caller's transaction. */
    void removeAccount(UUID accountId);
}
