package io.github.gmshield.conversations.data;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;
import java.io.Serializable;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.annotations.TenantId;
import org.hibernate.type.SqlTypes;

/**
 * {@code rule_check_conflict} (Story 7.5 part A, V58): written once. Hibernate fills {@code owner_id} from the owner of
 * the work and filters every query by it.
 */
@Entity(name = "RuleCheckConflict")
@Table(name = "rule_check_conflict")
@IdClass(RuleCheckConflictEntity.Key.class)
class RuleCheckConflictEntity {

    @Id
    @Column(name = "check_id", nullable = false, updatable = false)
    private UUID checkId;

    @Id
    @Column(name = "number", nullable = false, updatable = false)
    private int number;

    @TenantId
    @Column(name = "owner_id", nullable = false, updatable = false)
    private UUID ownerId;

    @Column(name = "record_id", nullable = false, updatable = false)
    private UUID recordId;

    @Column(name = "record_type", nullable = false, updatable = false, length = 32)
    private String recordType;

    @Column(name = "name", nullable = false, updatable = false)
    private byte[] name;

    @Column(name = "record_fields", nullable = false, updatable = false)
    private byte[] recordFields;

    @Column(name = "disagreement", nullable = false, updatable = false)
    private byte[] disagreement;

    @Column(name = "tier", nullable = false, updatable = false, length = 16)
    private String tier;

    @Column(name = "version_id", updatable = false)
    private UUID versionId;

    @Column(name = "material_id", updatable = false)
    private UUID materialId;

    @Column(name = "page", updatable = false)
    private Integer page;

    @JdbcTypeCode(SqlTypes.ARRAY)
    @Column(name = "passage_ids", updatable = false)
    private UUID[] passageIds;

    @Column(name = "material_name", updatable = false)
    private byte[] materialName;

    @Column(name = "section_path", updatable = false)
    private byte[] sectionPath;

    @Column(name = "artifact_version", updatable = false)
    private Integer artifactVersion;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    protected RuleCheckConflictEntity() {
        // for Hibernate
    }

    RuleCheckConflictEntity(RuleCheckConflictRow row) {
        this.checkId = row.checkId();
        this.number = row.number();
        this.ownerId = row.ownerId();
        this.recordId = row.recordId();
        this.recordType = row.recordType();
        this.name = row.name();
        this.recordFields = row.recordFields();
        this.disagreement = row.disagreement();
        this.tier = row.tier();
        this.versionId = row.versionId();
        this.materialId = row.materialId();
        this.page = row.page();
        this.passageIds = row.passageIds() == null ? null : row.passageIds().toArray(UUID[]::new);
        this.materialName = row.materialName();
        this.sectionPath = row.sectionPath();
        this.artifactVersion = row.artifactVersion();
        this.createdAt = row.createdAt();
    }

    RuleCheckConflictRow row() {
        return new RuleCheckConflictRow(checkId, ownerId, number, recordId, recordType, name, recordFields,
                disagreement, tier, versionId, materialId, page, passageIds == null ? null : List.of(passageIds),
                materialName, sectionPath, artifactVersion, createdAt);
    }

    /** The conflict's identity: its check and its number. */
    static final class Key implements Serializable {

        private static final long serialVersionUID = 1L;

        private UUID checkId;
        private int number;

        Key() {
            // for Hibernate
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Key that && Objects.equals(checkId, that.checkId) && number == that.number;
        }

        @Override
        public int hashCode() {
            return Objects.hash(checkId, number);
        }
    }
}
