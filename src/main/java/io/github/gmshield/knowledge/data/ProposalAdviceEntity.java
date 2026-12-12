package io.github.gmshield.knowledge.data;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import org.hibernate.annotations.TenantId;

/**
 * {@code proposal_advice} (V76): Hibernate fills {@code owner_id} from the owner of the work and filters every query by
 * it. Its state, code and suggestion change once, when its job ends.
 */
@Entity(name = "ProposalAdvice")
@Table(name = "proposal_advice")
class ProposalAdviceEntity {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @TenantId
    @Column(name = "owner_id", nullable = false, updatable = false)
    private UUID ownerId;

    @Column(name = "system_id", nullable = false, updatable = false)
    private UUID systemId;

    @Column(name = "proposal_id", nullable = false, updatable = false)
    private UUID proposalId;

    @Column(name = "proposal_version", nullable = false, updatable = false)
    private long proposalVersion;

    @Column(name = "job_id", nullable = false, updatable = false)
    private UUID jobId;

    @Column(name = "state", nullable = false, length = 16)
    private String state;

    @Column(name = "code", length = 64)
    private String code;

    @Column(name = "action", length = 16)
    private String action;

    @Column(name = "name")
    private byte[] name;

    @Column(name = "target_id")
    private UUID targetId;

    @Column(name = "reason")
    private byte[] reason;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    protected ProposalAdviceEntity() {
        // for Hibernate
    }

    ProposalAdviceEntity(ProposalAdviceRow row) {
        this.id = row.id();
        this.ownerId = row.ownerId();
        this.systemId = row.systemId();
        this.proposalId = row.proposalId();
        this.proposalVersion = row.proposalVersion();
        this.jobId = row.jobId();
        this.state = row.state();
        this.code = row.code();
        this.action = row.action();
        this.name = row.name();
        this.targetId = row.targetId();
        this.reason = row.reason();
        this.createdAt = row.createdAt();
    }

    void end(ProposalAdviceRow ended) {
        this.state = ended.state();
        this.code = ended.code();
        this.action = ended.action();
        this.name = ended.name();
        this.targetId = ended.targetId();
        this.reason = ended.reason();
    }

    ProposalAdviceRow row() {
        return new ProposalAdviceRow(id, ownerId, systemId, proposalId, proposalVersion, jobId, state, code, action,
                name, targetId, reason, createdAt);
    }
}
