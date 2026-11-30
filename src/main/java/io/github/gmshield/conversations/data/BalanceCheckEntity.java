package io.github.gmshield.conversations.data;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import org.hibernate.annotations.DynamicUpdate;
import org.hibernate.annotations.TenantId;

/**
 * {@code balance_check} (Story 7.6 part A, V59): its state, code, outcome and level change once, when its job ends;
 * from part B, a check of content not saved yet is linked once, by the save that names it. Each update writes only the
 * columns it changed ({@code @DynamicUpdate}), so a link and a job's end never write back each other's columns.
 * Hibernate fills {@code owner_id} from the owner of the work and filters every query by it.
 */
@Entity(name = "BalanceCheck")
@DynamicUpdate
@Table(name = "balance_check")
class BalanceCheckEntity {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @TenantId
    @Column(name = "owner_id", nullable = false, updatable = false)
    private UUID ownerId;

    @Column(name = "campaign_id", nullable = false, updatable = false)
    private UUID campaignId;

    @Column(name = "artifact_id")
    private UUID artifactId;

    @Column(name = "artifact_version")
    private Integer artifactVersion;

    @Column(name = "record_type", nullable = false, updatable = false, length = 32)
    private String recordType;

    @Column(name = "job_id", nullable = false, updatable = false)
    private UUID jobId;

    @Column(name = "content", nullable = false, updatable = false)
    private byte[] content;

    @Column(name = "state", nullable = false, length = 16)
    private String state;

    @Column(name = "code", length = 64)
    private String code;

    @Column(name = "outcome", length = 16)
    private String outcome;

    @Column(name = "level")
    private byte[] level;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    protected BalanceCheckEntity() {
        // for Hibernate
    }

    BalanceCheckEntity(BalanceCheckRow row) {
        this.id = row.id();
        this.ownerId = row.ownerId();
        this.campaignId = row.campaignId();
        this.artifactId = row.artifactId();
        this.artifactVersion = row.artifactVersion();
        this.recordType = row.recordType();
        this.jobId = row.jobId();
        this.content = row.content();
        this.state = row.state();
        this.code = row.code();
        this.outcome = row.outcome();
        this.level = row.level();
        this.createdAt = row.createdAt();
    }

    /** Whether the check is of the campaign {@code campaign} and linked to no artifact. */
    boolean unlinkedOf(UUID campaign) {
        return artifactId == null && campaignId.equals(campaign);
    }

    void link(UUID newArtifactId, int version) {
        this.artifactId = newArtifactId;
        this.artifactVersion = version;
    }

    void end(String newState, String newCode, String newOutcome, byte[] newLevel) {
        this.state = newState;
        this.code = newCode;
        this.outcome = newOutcome;
        this.level = newLevel == null ? null : newLevel.clone();
    }

    BalanceCheckRow row() {
        return new BalanceCheckRow(id, ownerId, campaignId, artifactId, artifactVersion, recordType, jobId, content,
                state, code, outcome, level, createdAt);
    }
}
