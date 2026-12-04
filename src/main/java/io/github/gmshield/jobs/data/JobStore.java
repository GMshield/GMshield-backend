package io.github.gmshield.jobs.data;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * The table {@code job}. A change is a {@link #replace} that succeeds only while the row is still exactly in the
 * state, attempt and claim it was read in, so two writers never both move a job. Times always come from the
 * caller: the database's own clock is never used.
 */
public interface JobStore {

    void insert(JobRow row);

    Optional<JobRow> find(UUID id);

    /** The row, locked until the end of the transaction ({@code for update}). */
    Optional<JobRow> findForUpdate(UUID id);

    /** Writes {@code next} if the stored row still has {@code expected}'s state, attempt and claim id. */
    boolean replace(JobRow expected, JobRow next);

    /** Up to {@code limit} {@code waiting} jobs of a lane, oldest first. */
    List<JobRow> waiting(String lane, int limit);

    /** For each owner with a {@code waiting} job in the lane, that owner's oldest one. */
    List<JobRow> oldestWaitingPerOwner(String lane);

    /** The owner of the job of the lane offered last, if any job of the lane was ever offered. */
    Optional<UUID> lastOfferedOwner(String lane);

    /** Those of {@code ids} that are jobs of {@code owner} now {@code offered} or {@code running} (Story 1.17). */
    List<UUID> inProgress(Collection<UUID> ids, UUID owner);

    /**
     * Those of {@code ids} that are jobs of {@code owner} that have not ended: {@code waiting}, {@code offered} or
     * {@code running} (Story 2.1).
     */
    List<UUID> unended(Collection<UUID> ids, UUID owner);

    /**
     * Whether one of {@code ids} is a job of {@code owner} that ended ({@code done}, {@code failed} or
     * {@code cancelled}) after {@code since} (Story 10.6 part A): an ended job never changes again, so its last change is
     * when it ended.
     */
    boolean endedSince(Collection<UUID> ids, UUID owner, Instant since);

    /** Those of {@code ids} that are jobs of {@code owner} that ended {@code failed} (indexing at worker start). */
    List<UUID> failed(Collection<UUID> ids, UUID owner);

    /** The ids of {@code owner}'s jobs of {@code kind} that ended {@code failed} (the index retry sweep). */
    List<UUID> failedOfKind(String kind, UUID owner);

    /**
     * The owners with a job of {@code kind} that ended {@code failed}, of every owner: ids only, for a sweep that then
     * visits each owner as that owner (indexing at worker start).
     */
    List<UUID> ownersWithFailed(String kind);

    /**
     * The ids of {@code owner}'s jobs that have not ended ({@code waiting}, {@code offered} or {@code running}), but
     * those of {@code exceptKind} (Story 8.7: an account's deletion cancels every job of the owner).
     */
    List<UUID> unendedOfOwner(UUID owner, String exceptKind);

    /** Every job of {@code owner} of {@code kind}, in any state, oldest first (Story 8.7). */
    List<JobRow> ofKind(UUID owner, String kind);

    /**
     * Deletes every job of {@code owner} but those of {@code exceptKind}, with their outputs' rows (Story 8.7: an
     * account's deletion; the files go with the owner's folder); answers how many jobs went.
     */
    int deleteOfOwner(UUID owner, String exceptKind);

    /** Deletes every job of {@code owner} of {@code kind}, with their outputs' rows (Story 8.7); answers how many. */
    int deleteOfKind(UUID owner, String kind);

    /** How many jobs of the lane are in one of {@code states} (Story 9.5: the counts administrators read). */
    long count(String lane, Collection<String> states);

    /** How many jobs of the lane ended {@code failed} at or after {@code since} (Story 9.5). */
    long failedSince(String lane, Instant since);

    /** Whether a job of the lane is {@code offered} or {@code running}. */
    boolean busy(String lane);

    /** Up to {@code limit} {@code running} jobs whose claim lapsed at or before {@code now}. */
    List<JobRow> lapsed(Instant now, int limit);

    /** Up to {@code limit} {@code offered} jobs offered at or before {@code offeredBefore}, never claimed since. */
    List<JobRow> unclaimed(Instant offeredBefore, int limit);

    /** Holds the lane's lock until the end of the transaction: one offer decision of the lane at a time. */
    void lockLane(String lane);

    // --- job_output (Story 1.15)

    void insertOutput(JobOutputRow row);

    Optional<JobOutputRow> findOutput(UUID id);

    /** A {@code writing} output becomes {@code stored} with its size and piece count; false when it is not writing. */
    boolean finishOutput(UUID id, long sizeBytes, int pieceCount, Instant now);

    /** The bytes of the {@code stored} outputs of one claim of a job. */
    long claimOutputBytes(UUID jobId, UUID claimId);

    /** Deletes an output's row whatever its state; false when there is none. */
    boolean deleteOutput(UUID id);

    /** Deletes a {@code stored} output of the job (its adoption); false when there is no such row. */
    boolean adoptOutput(UUID id, UUID jobId);

    /**
     * Up to {@code limit} outputs whose job has ended ({@code done}, {@code failed} or {@code cancelled}): every
     * {@code stored} one, and a {@code writing} one once its job ended at or before {@code writingEndedBefore}.
     */
    List<JobOutputRow> orphanOutputs(Instant writingEndedBefore, int limit);
}
