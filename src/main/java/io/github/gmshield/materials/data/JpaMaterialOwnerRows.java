package io.github.gmshield.materials.data;

import io.github.gmshield.shared.service.OwnedRows;
import jakarta.persistence.EntityManagerFactory;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * {@link MaterialOwnerRows}: the module's entities by JPQL bulk statements that name the owner ({@link OwnedRows}),
 * each row's children first (a page view names its file, every part names its version, a version its material), with
 * the {@code upload} table, which is JDBC, before the versions.
 */
@Repository
class JpaMaterialOwnerRows implements MaterialOwnerRows {

    private static final List<String> PARTS = List.of(
            "delete from PageView e where e.ownerId = :owner",
            "delete from Passage e where e.ownerId = :owner",
            "delete from VersionOutline e where e.ownerId = :owner",
            "delete from PageLayer e where e.ownerId = :owner",
            "delete from PageOutcome e where e.ownerId = :owner",
            "delete from VersionFile e where e.ownerId = :owner",
            "delete from IngestionStep e where e.ownerId = :owner",
            "delete from IndexChange e where e.ownerId = :owner",
            "delete from IndexRemoval e where e.ownerId = :owner",
            "delete from RecordRemoval e where e.ownerId = :owner");
    private static final List<String> MATERIALS = List.of(
            "delete from MaterialVersion e where e.ownerId = :owner",
            "delete from MaterialSystem e where e.ownerId = :owner",
            "delete from Material e where e.ownerId = :owner");

    private final OwnedRows rows;
    private final ObjectProvider<JdbcClient> jdbc;

    JpaMaterialOwnerRows(ObjectProvider<EntityManagerFactory> factory, ObjectProvider<JdbcClient> jdbc) {
        this.rows = new OwnedRows(factory);
        this.jdbc = jdbc;
    }

    @Override
    public int deleteAll(UUID ownerId) {
        int deleted = OwnedRows.total(rows.delete(ownerId, PARTS));
        deleted += jdbc.getObject().sql("delete from upload where owner_id = :owner").param("owner", ownerId).update();
        return deleted + OwnedRows.total(rows.delete(ownerId, MATERIALS));
    }
}
