package io.github.gmshield.limits.data;

import java.time.LocalDate;
import java.util.Collection;
import java.util.Map;
import java.util.UUID;

/**
 * What the limits count (Story 9.3): {@code account_day_questions} and {@code version_pages}, and the lock row of an
 * account ({@code account_usage_lock}). Writes join the caller's transaction.
 */
public interface LimitStore {

    /** Locks the account's use until the caller's transaction ends: another request for the account waits here. */
    void lock(UUID ownerId);

    /** The questions the owner asked on this day. */
    int questions(UUID ownerId, LocalDate day);

    /**
     * The questions of each of these owners from {@code from} to the day before {@code before}
     * (Story 9.5). An owner without any is left out.
     */
    Map<UUID, Long> questions(Collection<UUID> ownerIds, LocalDate from, LocalDate before);

    /** Counts one more question of the owner on this day. */
    void addQuestion(UUID ownerId, LocalDate day);

    /** The pages counted for the owner in the month (its first day). */
    long pages(UUID ownerId, LocalDate month);

    /** Whether the version's pages were counted before, perhaps as 0. */
    boolean counted(UUID versionId);

    /** Counts the version's pages in the month. */
    void addPages(UUID versionId, UUID ownerId, LocalDate month, int pages);

    /** Deletes every row of the owner (its account is deleted); answers how many went. */
    int deleteOwner(UUID ownerId);
}
