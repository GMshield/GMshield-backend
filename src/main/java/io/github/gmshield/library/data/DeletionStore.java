package io.github.gmshield.library.data;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * {@code deletion} (Story 3.1 part B, V22). Not a library table (AD-7): it holds ids and times only, so it is read and
 * written through JDBC, without {@code @TenantId}. Every write and every read by id names the owner, and joins the
 * caller's transaction when there is one; {@link #due} alone reads across owners, for the removal sweep, which then
 * works as each owner.
 */
public interface DeletionStore {

    /** Records a deletion; joins the caller's transaction, which must exist. */
    void insert(DeletionRow row);

    /**
     * Records a deletion unless the owner has one of the same kind and target already, done or not (Story 3.4 part B:
     * a delete recorded idempotently); joins the caller's transaction, which must exist. Answers whether it was
     * recorded now.
     */
    boolean insertIfAbsent(DeletionRow row);

    /** The owner's deletion with this id, done or not; empty for an unknown id or another owner's. */
    Optional<DeletionRow> find(UUID ownerId, UUID id);

    /**
     * The owner's deletion of this kind and target, done or not (Story 3.4 part B); empty when there is none or it is
     * another owner's.
     */
    Optional<DeletionRow> findTarget(UUID ownerId, String kind, UUID targetId);

    /** Moves the owner's pending deletion's {@code notBefore} later; false when it is unknown, another's or done. */
    boolean postpone(UUID ownerId, UUID id, Instant notBefore);

    /** The owner's pending deletion is done at {@code at}; false when it is unknown, another's or done already. */
    boolean done(UUID ownerId, UUID id, Instant at);

    /** At most {@code limit} pending deletions of every owner whose removal may start at {@code now}, earliest first. */
    List<DeletionRow> due(Instant now, int limit);

    /**
     * The owner's done deletion {@code id} is pending again from {@code notBefore} (Story 8.7: an account the ledger
     * deletes again after a restore); false when it is unknown, another's or still pending.
     */
    boolean reopen(UUID ownerId, UUID id, Instant notBefore);

    /**
     * Every pending deletion of the owner but {@code exceptId} is done at {@code at} (Story 8.7: an account's deletion
     * takes over what they would remove, so no sweep runs them any more); answers how many.
     */
    int endPending(UUID ownerId, UUID exceptId, Instant at);

    /**
     * Deletes every deletion row of the owner but {@code exceptId} (Story 8.7: an account's deletion removes them with
     * the rest of the owner's rows); answers how many.
     */
    int deleteAllBut(UUID ownerId, UUID exceptId);

    /** Deletes the owner's deletion row {@code id}, done or not (Story 8.7: the last row of a deleted account). */
    boolean delete(UUID ownerId, UUID id);
}
