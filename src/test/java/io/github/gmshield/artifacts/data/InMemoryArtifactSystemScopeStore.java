package io.github.gmshield.artifacts.data;

import io.github.gmshield.shared.data.RollbackUndo;
import io.github.gmshield.shared.service.OwnerContext;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * {@code artifact_system_scope} in memory (contract 1.99.0), for tests that run without PostgreSQL. Like Hibernate's
 * {@code @TenantId}, it sees the rows of the {@link OwnerContext}'s owner only and refuses to work without one; like the
 * table (V78), its key is the artifact. A write undoes itself when its transaction rolls back. The cascade from the
 * artifact's row is PostgreSQL's alone ({@code ArtifactSystemScopeIntegrationTest}): a row whose artifact is gone stays
 * here, and every read of the service leaves it out.
 */
public class InMemoryArtifactSystemScopeStore implements ArtifactSystemScopeStore {

    /** The rows by their artifact's id. */
    public final Map<UUID, ArtifactSystemScopeRow> rows = new ConcurrentHashMap<>();

    @Override
    public synchronized void insert(ArtifactSystemScopeRow row) {
        UUID owner = OwnerContext.require();
        if (!row.ownerId().equals(owner) || rows.containsKey(row.artifactId())) {
            throw new IllegalStateException("key refused");
        }
        rows.put(row.artifactId(), row);
        RollbackUndo.onRollback(() -> rows.remove(row.artifactId()));
    }

    @Override
    public Set<UUID> all() {
        UUID owner = OwnerContext.require();
        return rows.values().stream().filter(row -> row.ownerId().equals(owner))
                .map(ArtifactSystemScopeRow::artifactId).collect(Collectors.toUnmodifiableSet());
    }

    @Override
    public Set<UUID> among(Collection<UUID> artifactIds) {
        return all().stream().filter(artifactIds::contains).collect(Collectors.toUnmodifiableSet());
    }

    @Override
    public synchronized int deleteOf(Collection<UUID> artifactIds) {
        List<ArtifactSystemScopeRow> found = among(artifactIds).stream().map(rows::get).toList();
        found.forEach(row -> {
            rows.remove(row.artifactId());
            RollbackUndo.onRollback(() -> rows.put(row.artifactId(), row));
        });
        return found.size();
    }
}
