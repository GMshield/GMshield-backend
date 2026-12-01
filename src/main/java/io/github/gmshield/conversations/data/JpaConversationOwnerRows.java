package io.github.gmshield.conversations.data;

import io.github.gmshield.shared.service.OwnedRows;
import jakarta.persistence.EntityManagerFactory;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Repository;

/**
 * {@link ConversationOwnerRows}: the module's entities by JPQL bulk statements that name the owner ({@link OwnedRows}),
 * each row's children first: a check's parts before the check, a turn's before the turn, a turn before its
 * conversation, a search's results before the search.
 */
@Repository
class JpaConversationOwnerRows implements ConversationOwnerRows {

    private static final List<String> STATEMENTS = List.of(
            "delete from RuleCheckConflict e where e.ownerId = :owner",
            "delete from RuleCheck e where e.ownerId = :owner",
            "delete from BalanceCheckValue e where e.ownerId = :owner",
            "delete from BalanceCheckRecord e where e.ownerId = :owner",
            "delete from BalanceCheck e where e.ownerId = :owner",
            "delete from TurnMaterialOff e where e.ownerId = :owner",
            "delete from TurnReference e where e.ownerId = :owner",
            "delete from TurnEventBatch e where e.ownerId = :owner",
            "delete from Turn e where e.ownerId = :owner",
            "delete from SearchResult e where e.ownerId = :owner",
            "delete from Search e where e.ownerId = :owner",
            "delete from Conversation e where e.ownerId = :owner");

    private final OwnedRows rows;

    JpaConversationOwnerRows(ObjectProvider<EntityManagerFactory> factory) {
        this.rows = new OwnedRows(factory);
    }

    @Override
    public int deleteAll(UUID ownerId) {
        return OwnedRows.total(rows.delete(ownerId, STATEMENTS));
    }
}
