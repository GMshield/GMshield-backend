package io.github.gmshield.conversations.data;

import java.time.Instant;
import java.util.Arrays;
import java.util.Objects;
import java.util.UUID;

/**
 * One row of {@code rule_check} (Story 7.5 part A, V58): a check of a rule artifact at one of its versions, its job, the
 * rule as it was checked (one vault ciphertext of its name and text), its state ({@code pending}, {@code done} or
 * {@code failed}) and, when failed, its code. {@code toString} names ids, the version and words only.
 */
public record RuleCheckRow(UUID id, UUID ownerId, UUID campaignId, UUID artifactId, int artifactVersion, UUID jobId,
                           byte[] content, String state, String code, Instant createdAt) {

    public static final String PENDING = "pending";
    public static final String DONE = "done";
    public static final String FAILED = "failed";

    public RuleCheckRow {
        content = content.clone();
    }

    @Override
    public byte[] content() {
        return content.clone();
    }

    /** The row with this state and code. */
    public RuleCheckRow ended(String newState, String newCode) {
        return new RuleCheckRow(id, ownerId, campaignId, artifactId, artifactVersion, jobId, content, newState, newCode,
                createdAt);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof RuleCheckRow that && Objects.equals(id, that.id) && Objects.equals(ownerId, that.ownerId)
                && Objects.equals(campaignId, that.campaignId) && Objects.equals(artifactId, that.artifactId)
                && artifactVersion == that.artifactVersion && Objects.equals(jobId, that.jobId)
                && Arrays.equals(content, that.content) && Objects.equals(state, that.state)
                && Objects.equals(code, that.code) && Objects.equals(createdAt, that.createdAt);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, ownerId, campaignId, artifactId, artifactVersion, jobId, Arrays.hashCode(content), state,
                code, createdAt);
    }

    @Override
    public String toString() {
        return "RuleCheckRow[id=" + id + ", artifactId=" + artifactId + ", artifactVersion=" + artifactVersion
                + ", jobId=" + jobId + ", state=" + state + ", code=" + code + "]";
    }
}
