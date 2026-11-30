package io.github.gmshield.conversations.data;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * {@code balance_check}, {@code balance_check_record} and {@code balance_check_value} (Story 7.6 part A), always within
 * the owner of the work: every read sees that owner's rows only, and a write for another owner is refused. Writes join
 * the caller's transaction, which must exist.
 */
public interface BalanceCheckStore {

    void insertCheck(BalanceCheckRow row);

    /** The current owner's check with this id (part B); empty for an unknown check or another owner's. */
    Optional<BalanceCheckRow> checkById(UUID id);

    /**
     * Links the current owner's check {@code id} to the artifact {@code artifactId} at {@code version} (part B), only
     * when it is of the campaign {@code campaignId} and linked to no artifact yet, the row locked first; false (nothing
     * changes) otherwise, and for an unknown check or another owner's.
     */
    boolean link(UUID id, UUID campaignId, UUID artifactId, int version);

    /** The current owner's check run by this job. */
    Optional<BalanceCheckRow> checkOfJob(UUID jobId);

    /** The current owner's checks of this artifact, newest first (by creation, then id). */
    List<BalanceCheckRow> checksOf(UUID artifactId);

    /** The current owner's checks of these artifacts (their deletion cancels the checks' jobs). */
    List<BalanceCheckRow> checksOfArtifacts(Collection<UUID> artifactIds);

    /** The current owner's checks of these campaigns (a campaign's or a system's deletion). */
    List<BalanceCheckRow> checksOfCampaigns(Collection<UUID> campaignIds);

    /**
     * Ends the owner's check: its state, code, outcome and level ciphertext; false for an unknown check or another
     * owner's.
     */
    boolean endCheck(UUID id, String state, String code, String outcome, byte[] level);

    /** Records the comparable records of the current owner's check. */
    void insertRecords(List<BalanceCheckRecordRow> rows);

    /** Records the values of the current owner's check. */
    void insertValues(List<BalanceCheckValueRow> rows);

    /** The current owner's comparable records of a check, by number; empty for an unknown check or another owner's. */
    List<BalanceCheckRecordRow> records(UUID checkId);

    /** The current owner's values of a check, by number; empty for an unknown check or another owner's. */
    List<BalanceCheckValueRow> values(UUID checkId);

    /** Deletes the current owner's check with its records and values; false when there is no such check. */
    boolean deleteCheck(UUID id);
}
