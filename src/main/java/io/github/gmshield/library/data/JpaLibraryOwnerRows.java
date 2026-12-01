package io.github.gmshield.library.data;

import io.github.gmshield.shared.service.OwnedRows;
import jakarta.persistence.EntityManagerFactory;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Repository;

/**
 * {@link LibraryOwnerRows}: the library's entities by JPQL bulk statements that name the owner ({@link OwnedRows}), a
 * roll before its Shield, a Shield before its campaign, a campaign before its system; then the backfill's row and the
 * other deletion rows through their JDBC stores.
 */
@Repository
class JpaLibraryOwnerRows implements LibraryOwnerRows {

    private static final List<String> STATEMENTS = List.of(
            "delete from LibraryRoll e where e.ownerId = :owner",
            "delete from LibraryShield e where e.ownerId = :owner",
            "delete from LibraryCampaign e where e.ownerId = :owner",
            "delete from LibrarySystem e where e.ownerId = :owner");

    private final OwnedRows rows;
    private final FingerprintBackfill backfill;
    private final DeletionStore deletions;

    JpaLibraryOwnerRows(ObjectProvider<EntityManagerFactory> factory, FingerprintBackfill backfill,
                        DeletionStore deletions) {
        this.rows = new OwnedRows(factory);
        this.backfill = backfill;
        this.deletions = deletions;
    }

    @Override
    public int deleteAll(UUID ownerId, UUID keepDeletionId) {
        int deleted = OwnedRows.total(rows.delete(ownerId, STATEMENTS));
        backfill.done(ownerId);
        return deleted + deletions.deleteAllBut(ownerId, keepDeletionId);
    }
}
