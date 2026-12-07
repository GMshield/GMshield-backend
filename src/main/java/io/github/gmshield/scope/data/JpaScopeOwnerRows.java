package io.github.gmshield.scope.data;

import io.github.gmshield.shared.service.OwnedRows;
import jakarta.persistence.EntityManagerFactory;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Repository;

/**
 * {@link ScopeOwnerRows}: the module's entities by JPQL bulk statements that name the owner ({@link OwnedRows}).
 */
@Repository
class JpaScopeOwnerRows implements ScopeOwnerRows {

    private static final List<String> STATEMENTS = List.of(
            "delete from ScopeMaterialOff e where e.ownerId = :owner",
            "delete from ScopeSetting e where e.ownerId = :owner");

    private final OwnedRows rows;

    JpaScopeOwnerRows(ObjectProvider<EntityManagerFactory> factory) {
        this.rows = new OwnedRows(factory);
    }

    @Override
    public int deleteAll(UUID ownerId) {
        return OwnedRows.total(rows.delete(ownerId, STATEMENTS));
    }
}
