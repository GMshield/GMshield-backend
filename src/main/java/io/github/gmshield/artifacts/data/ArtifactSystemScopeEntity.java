package io.github.gmshield.artifacts.data;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import org.hibernate.annotations.TenantId;

/**
 * {@code artifact_system_scope} (contract 1.99.0, V78): written once, deleted whole. Hibernate fills {@code owner_id}
 * from the owner of the work and filters every query by it. The artifact is a plain id: the database's key on
 * (owner, record) keeps it within the same owner and removes the row with it.
 */
@Entity(name = "ArtifactSystemScope")
@Table(name = "artifact_system_scope")
class ArtifactSystemScopeEntity {

    @Id
    @Column(name = "artifact_id", nullable = false, updatable = false)
    private UUID artifactId;

    @TenantId
    @Column(name = "owner_id", nullable = false, updatable = false)
    private UUID ownerId;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    protected ArtifactSystemScopeEntity() {
        // for Hibernate
    }

    ArtifactSystemScopeEntity(ArtifactSystemScopeRow row) {
        this.artifactId = row.artifactId();
        this.ownerId = row.ownerId();
        this.createdAt = row.createdAt();
    }
}
