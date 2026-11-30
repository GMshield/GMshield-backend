package io.github.gmshield.conversations.data;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * {@code rule_check} and {@code rule_check_conflict} (Story 7.5 part A), always within the owner of the work: every
 * read sees that owner's rows only, and a write for another owner is refused. Writes join the caller's transaction,
 * which must exist.
 */
public interface RuleCheckStore {

    void insertCheck(RuleCheckRow row);

    /** The current owner's check with this id (Story 7.5 part B); empty for an unknown check or another owner's. */
    Optional<RuleCheckRow> checkById(UUID id);

    /**
     * Links the current owner's check {@code id} to the artifact {@code artifactId} at {@code version} (Story 7.5 part
     * B), only when it is of the campaign {@code campaignId} and linked to no artifact yet, the row locked first; false
     * (nothing changes) otherwise, and for an unknown check or another owner's.
     */
    boolean link(UUID id, UUID campaignId, UUID artifactId, int version);

    /** The current owner's check run by this job. */
    Optional<RuleCheckRow> checkOfJob(UUID jobId);

    /** The current owner's checks of this artifact, newest first (by creation, then id). */
    List<RuleCheckRow> checksOf(UUID artifactId);

    /** The current owner's checks of these artifacts (Story 7.5 part A: their deletion cancels the checks' jobs). */
    List<RuleCheckRow> checksOfArtifacts(Collection<UUID> artifactIds);

    /** The current owner's checks of these campaigns' artifacts (a campaign's or a system's deletion). */
    List<RuleCheckRow> checksOfCampaigns(Collection<UUID> campaignIds);

    /** Sets the owner's check's state and code; false for an unknown check or another owner's. */
    boolean endCheck(UUID id, String state, String code);

    /** Records the conflicts of the current owner's check. */
    void insertConflicts(List<RuleCheckConflictRow> rows);

    /** The current owner's conflicts of a check, by number; empty for an unknown check or another owner's. */
    List<RuleCheckConflictRow> conflicts(UUID checkId);

    /** Deletes the current owner's check with its conflicts; false when there is no such check. */
    boolean deleteCheck(UUID id);
}
