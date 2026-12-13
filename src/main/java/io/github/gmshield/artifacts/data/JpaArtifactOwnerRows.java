package io.github.gmshield.artifacts.data;

import io.github.gmshield.shared.service.OwnedRows;
import jakarta.persistence.EntityManagerFactory;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Repository;

/**
 * {@link ArtifactOwnerRows}: the module's entities by JPQL bulk statements that name the owner ({@link OwnedRows}), an
 * index row before the version it names.
 */
@Repository
class JpaArtifactOwnerRows implements ArtifactOwnerRows {

    private static final List<String> STATEMENTS = List.of(
            "delete from ArtifactIndex e where e.ownerId = :owner",
            "delete from ArtifactIndexRemoval e where e.ownerId = :owner",
            "delete from ArtifactReference e where e.ownerId = :owner",
            "delete from ArtifactShare e where e.ownerId = :owner",
            "delete from ArtifactSystemScope e where e.ownerId = :owner",
            "delete from RecordVersion e where e.ownerId = :owner");

    private final OwnedRows rows;

    JpaArtifactOwnerRows(ObjectProvider<EntityManagerFactory> factory) {
        this.rows = new OwnedRows(factory);
    }

    @Override
    public int deleteAll(UUID ownerId) {
        return OwnedRows.total(rows.delete(ownerId, STATEMENTS));
    }
}
