package io.github.gmshield.conversations.data;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * One row of {@code rule_check_conflict} (Story 7.5 part A, V58): a conflict of a done check, numbered from 1. The
 * record the rule contradicts by value: its id, type key and tier, its name, fields and the model's sentence as vault
 * ciphertexts, and either an extracted record's place ({@code versionId}, {@code materialId}, {@code page},
 * {@code passageIds}, the material's name and the section path as ciphertexts) or an artifact's
 * {@code artifactVersion}. Equality compares the bytes; {@code toString} names ids, the number and the kind only.
 */
public record RuleCheckConflictRow(UUID checkId, UUID ownerId, int number, UUID recordId, String recordType,
                                   byte[] name, byte[] recordFields, byte[] disagreement, String tier, UUID versionId,
                                   UUID materialId, Integer page, List<UUID> passageIds, byte[] materialName,
                                   byte[] sectionPath, Integer artifactVersion, Instant createdAt) {

    public RuleCheckConflictRow {
        Objects.requireNonNull(checkId, "checkId");
        Objects.requireNonNull(ownerId, "ownerId");
        Objects.requireNonNull(recordId, "recordId");
        Objects.requireNonNull(recordType, "recordType");
        Objects.requireNonNull(tier, "tier");
        Objects.requireNonNull(createdAt, "createdAt");
        if (number < 1) {
            throw new IllegalArgumentException("conversations.conflict_number_invalid");
        }
        name = name.clone();
        recordFields = recordFields.clone();
        disagreement = disagreement.clone();
        passageIds = passageIds == null ? null : List.copyOf(passageIds);
        materialName = materialName == null ? null : materialName.clone();
        sectionPath = sectionPath == null ? null : sectionPath.clone();
    }

    /** Whether the conflicting record is an artifact (no place). */
    public boolean artifact() {
        return artifactVersion != null;
    }

    @Override
    public byte[] name() {
        return name.clone();
    }

    @Override
    public byte[] recordFields() {
        return recordFields.clone();
    }

    @Override
    public byte[] disagreement() {
        return disagreement.clone();
    }

    @Override
    public byte[] materialName() {
        return materialName == null ? null : materialName.clone();
    }

    @Override
    public byte[] sectionPath() {
        return sectionPath == null ? null : sectionPath.clone();
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof RuleCheckConflictRow that && checkId.equals(that.checkId)
                && ownerId.equals(that.ownerId) && number == that.number && recordId.equals(that.recordId)
                && recordType.equals(that.recordType) && Arrays.equals(name, that.name)
                && Arrays.equals(recordFields, that.recordFields) && Arrays.equals(disagreement, that.disagreement)
                && tier.equals(that.tier) && Objects.equals(versionId, that.versionId)
                && Objects.equals(materialId, that.materialId) && Objects.equals(page, that.page)
                && Objects.equals(passageIds, that.passageIds) && Arrays.equals(materialName, that.materialName)
                && Arrays.equals(sectionPath, that.sectionPath) && Objects.equals(artifactVersion, that.artifactVersion)
                && createdAt.equals(that.createdAt);
    }

    @Override
    public int hashCode() {
        return Objects.hash(checkId, ownerId, number, recordId, recordType, Arrays.hashCode(name),
                Arrays.hashCode(recordFields), Arrays.hashCode(disagreement), tier, versionId, materialId, page,
                passageIds, Arrays.hashCode(materialName), Arrays.hashCode(sectionPath), artifactVersion, createdAt);
    }

    @Override
    public String toString() {
        return "RuleCheckConflictRow[checkId=" + checkId + ", number=" + number + ", recordId=" + recordId
                + ", kind=" + (artifact() ? "artifact" : "record") + "]";
    }
}
