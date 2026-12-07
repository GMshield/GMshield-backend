package io.github.gmshield.vault.data;

import java.util.List;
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

    /**
     * Up to {@code limit} stored keys of every owner that come after {@code (afterOwner, afterVersion)} in the order of
     * the primary key (owner, then version): the master-key re-wrap (F6) walks the whole table in pages with it. The first
     * page starts after {@link #START}.
     */
    List<WrappedDataKey> page(UUID afterOwner, int afterVersion, int limit);

    /** Below every stored owner: {@code page(START, 0, n)} is the first page. */
    UUID START = new UUID(0L, 0L);

    /**
     * Compare-and-set (F6): replaces the wrap of {@code read}'s owner and version with {@code wrapped} only if the row
     * still holds {@code read}'s wrap, in a transaction of its own. Answers whether it did: false when the row is gone
     * (the account was deleted meanwhile) or holds another wrap (another backend re-wrapped it first).
     */
    boolean replaceWrapped(WrappedDataKey read, byte[] wrapped);
}
