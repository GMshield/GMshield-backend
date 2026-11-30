package io.github.gmshield.conversations.data;

import java.time.Instant;
import java.util.Arrays;
import java.util.Objects;
import java.util.UUID;

/**
 * One row of {@code balance_check} (Story 7.6 part A, V59): a check of an artifact at one of its versions (part B: both
 * null for a check of content not saved yet), the type that version had, its job, the content as it was checked (one
 * vault ciphertext of its name and text), its state ({@code pending}, {@code done} or {@code failed}), when failed its
 * code, and when done its outcome ({@code verdict}, {@code too_few} or {@code no_level}) and the level's ciphertext
 * (null for {@code no_level}). {@code toString} names ids, the version and words only.
 */
public record BalanceCheckRow(UUID id, UUID ownerId, UUID campaignId, UUID artifactId, Integer artifactVersion,
                              String recordType, UUID jobId, byte[] content, String state, String code,
                              String outcome, byte[] level, Instant createdAt) {

    public static final String PENDING = "pending";
    public static final String DONE = "done";
    public static final String FAILED = "failed";
    public static final String VERDICT = "verdict";
    public static final String TOO_FEW = "too_few";
    public static final String NO_LEVEL = "no_level";

    public BalanceCheckRow {
        Objects.requireNonNull(recordType, "recordType");
        content = content.clone();
        level = level == null ? null : level.clone();
    }

    @Override
    public byte[] content() {
        return content.clone();
    }

    @Override
    public byte[] level() {
        return level == null ? null : level.clone();
    }

    /** Whether the check is of content not saved yet, linked to no artifact (part B). */
    public boolean unlinked() {
        return artifactId == null;
    }

    /** The row linked to the artifact {@code newArtifactId} at its version {@code version} (part B). */
    public BalanceCheckRow linked(UUID newArtifactId, int version) {
        return new BalanceCheckRow(id, ownerId, campaignId, newArtifactId, version, recordType, jobId, content, state,
                code, outcome, level, createdAt);
    }

    /** The row ended in this state, with this code, outcome and level ciphertext. */
    public BalanceCheckRow ended(String newState, String newCode, String newOutcome, byte[] newLevel) {
        return new BalanceCheckRow(id, ownerId, campaignId, artifactId, artifactVersion, recordType, jobId, content,
                newState, newCode, newOutcome, newLevel, createdAt);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof BalanceCheckRow that && Objects.equals(id, that.id)
                && Objects.equals(ownerId, that.ownerId) && Objects.equals(campaignId, that.campaignId)
                && Objects.equals(artifactId, that.artifactId)
                && Objects.equals(artifactVersion, that.artifactVersion) && recordType.equals(that.recordType)
                && Objects.equals(jobId, that.jobId) && Arrays.equals(content, that.content)
                && Objects.equals(state, that.state) && Objects.equals(code, that.code)
                && Objects.equals(outcome, that.outcome) && Arrays.equals(level, that.level)
                && Objects.equals(createdAt, that.createdAt);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, ownerId, campaignId, artifactId, artifactVersion, recordType, jobId,
                Arrays.hashCode(content), state, code, outcome, Arrays.hashCode(level), createdAt);
    }

    @Override
    public String toString() {
        return "BalanceCheckRow[id=" + id + ", artifactId=" + artifactId + ", artifactVersion=" + artifactVersion
                + ", jobId=" + jobId + ", state=" + state + ", code=" + code + ", outcome=" + outcome + "]";
    }
}
