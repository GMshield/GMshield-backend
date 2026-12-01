package io.github.gmshield.vault.data;

import java.util.Optional;
import java.util.UUID;

/** Where wrapped data keys are kept: the table {@code vault_data_key}. */
public interface DataKeyStore {

    /** The owner's newest data key, if the owner has one. */
    Optional<WrappedDataKey> latest(UUID ownerId);

    Optional<WrappedDataKey> find(UUID ownerId, int version);

    /**
     * Stores the key unless that owner and version exist already (another request may have won). Commits in
     * its own transaction, whatever the caller's transaction does afterwards.
     */
    void insertIfAbsent(WrappedDataKey key);

    /**
     * Destroys every data key of the owner (Story 8.7: the last but one step of an account's deletion), in a
     * transaction of its own, so what the keys encrypted can never be read again; answers how many went.
     */
    int deleteAll(UUID ownerId);
}
