package io.github.gmshield.conversations.data;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import org.hibernate.annotations.TenantId;

/**
 * {@code rule_check} (Story 7.5 part A, V58): its state and code change once, when its job ends; from part B, a check
 * of a rule not saved yet is linked once, by the save that names it. Hibernate fills
 * {@code owner_id} from the owner of the work and filters every query by it.
 */
@Entity(name = "RuleCheck")
@Table(name = "rule_check")
class RuleCheckEntity {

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

    @Column(name = "job_id", nullable = false, updatable = false)
    private UUID jobId;

    @Column(name = "content", nullable = false, updatable = false)
    private byte[] content;

    @Column(name = "state", nullable = false, length = 16)
    private String state;

    @Column(name = "code", length = 64)
    private String code;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    protected RuleCheckEntity() {
        // for Hibernate
    }

    RuleCheckEntity(RuleCheckRow row) {
        this.id = row.id();
        this.ownerId = row.ownerId();
        this.campaignId = row.campaignId();
        this.artifactId = row.artifactId();
        this.artifactVersion = row.artifactVersion();
        this.jobId = row.jobId();
        this.content = row.content();
        this.state = row.state();
        this.code = row.code();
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

    void end(String newState, String newCode) {
        this.state = newState;
        this.code = newCode;
    }

    RuleCheckRow row() {
        return new RuleCheckRow(id, ownerId, campaignId, artifactId, artifactVersion, jobId, content, state, code,
                createdAt);
    }
}
