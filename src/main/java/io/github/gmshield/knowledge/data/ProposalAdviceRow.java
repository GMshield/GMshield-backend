package io.github.gmshield.knowledge.data;

import java.time.Instant;
import java.util.Arrays;
import java.util.Objects;
import java.util.UUID;

/**
 * One row of {@code proposal_advice} as stored (V76): the advice asked for a pending proposal its system could not
 * approve as proposed, of the proposal's version when it was asked, and its job. {@code state} is {@value #PENDING}
 * until the job ends: {@value #READY} with an {@code action} ({@value #RENAME}, {@value #MERGE} or {@value #REJECT}),
 * its {@code reason} and, for a rename, the suggested {@code name} (both vault ciphertexts) or, for a merge, the
 * {@code targetId}; or {@value #FAILED} with a {@code code}. Equality compares the bytes; {@code toString} shows ids,
 * words and lengths only, never a stored value.
 */
public record ProposalAdviceRow(UUID id, UUID ownerId, UUID systemId, UUID proposalId, long proposalVersion, UUID jobId,
                                String state, String code, String action, byte[] name, UUID targetId, byte[] reason,
                                Instant createdAt) {

    public static final String PENDING = "pending";
    public static final String READY = "ready";
    public static final String FAILED = "failed";
    public static final String RENAME = "rename";
    public static final String MERGE = "merge";
    public static final String REJECT = "reject";

    public ProposalAdviceRow {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(ownerId, "ownerId");
        Objects.requireNonNull(systemId, "systemId");
        Objects.requireNonNull(proposalId, "proposalId");
        Objects.requireNonNull(jobId, "jobId");
        Objects.requireNonNull(state, "state");
        name = name == null ? null : name.clone();
        reason = reason == null ? null : reason.clone();
    }

    /** A new advice, pending. */
    public static ProposalAdviceRow pending(UUID id, UUID ownerId, UUID systemId, UUID proposalId, long proposalVersion,
                                            UUID jobId, Instant createdAt) {
        return new ProposalAdviceRow(id, ownerId, systemId, proposalId, proposalVersion, jobId, PENDING, null, null,
                null, null, null, createdAt);
    }

    @Override
    public byte[] name() {
        return name == null ? null : name.clone();
    }

    @Override
    public byte[] reason() {
        return reason == null ? null : reason.clone();
    }

    /** Whether its job has not ended yet. */
    public boolean pending() {
        return PENDING.equals(state);
    }

    /** Whether it holds a suggestion. */
    public boolean ready() {
        return READY.equals(state);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof ProposalAdviceRow that
                && id.equals(that.id) && ownerId.equals(that.ownerId) && systemId.equals(that.systemId)
                && proposalId.equals(that.proposalId) && proposalVersion == that.proposalVersion
                && jobId.equals(that.jobId) && state.equals(that.state) && Objects.equals(code, that.code)
                && Objects.equals(action, that.action) && Arrays.equals(name, that.name)
                && Objects.equals(targetId, that.targetId) && Arrays.equals(reason, that.reason)
                && Objects.equals(createdAt, that.createdAt);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, ownerId, systemId, proposalId, proposalVersion, jobId, state, code, action,
                Arrays.hashCode(name), targetId, Arrays.hashCode(reason), createdAt);
    }

    @Override
    public String toString() {
        return "ProposalAdviceRow[id=" + id + ", ownerId=" + ownerId + ", systemId=" + systemId + ", proposalId="
                + proposalId + ", proposalVersion=" + proposalVersion + ", jobId=" + jobId + ", state=" + state
                + ", code=" + code + ", action=" + action + ", targetId=" + targetId + ", reason="
                + (reason == null ? 0 : reason.length) + " bytes]";
    }
}
