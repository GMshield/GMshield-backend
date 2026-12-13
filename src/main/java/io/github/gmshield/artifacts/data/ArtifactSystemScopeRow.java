package io.github.gmshield.artifacts.data;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * One row of {@code artifact_system_scope} as stored (contract 1.99.0, V78): an artifact whose scope is its whole game
 * system, its owner and when it was given that scope. It holds no stored value, so the generated {@code toString} names
 * ids and a time only.
 */
public record ArtifactSystemScopeRow(UUID artifactId, UUID ownerId, Instant createdAt) {

    public ArtifactSystemScopeRow {
        Objects.requireNonNull(artifactId, "artifactId");
        Objects.requireNonNull(ownerId, "ownerId");
        Objects.requireNonNull(createdAt, "createdAt");
    }
}
