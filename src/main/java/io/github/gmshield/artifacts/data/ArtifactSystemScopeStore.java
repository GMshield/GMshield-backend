package io.github.gmshield.artifacts.data;

import java.util.Collection;
import java.util.Set;
import java.util.UUID;

/**
 * {@code artifact_system_scope} (contract 1.99.0, V78): which artifacts are valid for their whole game system, always
 * within the owner of the work: every read sees that owner's rows only, and an insert for another owner is refused.
 * Writes join the caller's transaction, which must exist. The store checks nothing beyond the database's keys: which
 * campaigns a row reaches (the owner's other readable ones of the artifact's system) is the service's work, never the
 * store's. A row goes with its artifact's row (the database's cascade).
 */
public interface ArtifactSystemScopeStore {

    /** Stores the current owner's new row; a second one for the same artifact is refused. */
    void insert(ArtifactSystemScopeRow row);

    /** The ids of every artifact of the current owner whose scope is its system, in no set order. */
    Set<UUID> all();

    /** Which of these artifacts of the current owner have their system as their scope; none for no id. */
    Set<UUID> among(Collection<UUID> artifactIds);

    /** Deletes the current owner's rows of the artifacts with these ids; answers how many went. */
    int deleteOf(Collection<UUID> artifactIds);
}
