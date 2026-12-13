package io.github.gmshield.knowledge.data;

import io.github.gmshield.shared.service.OwnedRows;
import jakarta.persistence.EntityManagerFactory;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Repository;

/**
 * {@link KnowledgeOwnerRows}: the module's entities by JPQL bulk statements that name the owner ({@link OwnedRows}),
 * each row's children first: a relation and a passage link before their record, an alias before its term, a record type
 * and a term before the proposal they came from, a
 * proposal's advice (V76) before it.
 */
@Repository
class JpaKnowledgeOwnerRows implements KnowledgeOwnerRows {

    private static final List<String> STATEMENTS = List.of(
            "delete from RecordRelation e where e.ownerId = :owner",
            "delete from RecordPassage e where e.ownerId = :owner",
            "delete from Record e where e.ownerId = :owner",
            "delete from TermAlias e where e.ownerId = :owner",
            "delete from Term e where e.ownerId = :owner",
            "delete from RecordType e where e.ownerId = :owner",
            "delete from ProposalAdvice e where e.ownerId = :owner",
            "delete from Proposal e where e.ownerId = :owner");

    private final OwnedRows rows;

    JpaKnowledgeOwnerRows(ObjectProvider<EntityManagerFactory> factory) {
        this.rows = new OwnedRows(factory);
    }

    @Override
    public int deleteAll(UUID ownerId) {
        return OwnedRows.total(rows.delete(ownerId, STATEMENTS));
    }
}
