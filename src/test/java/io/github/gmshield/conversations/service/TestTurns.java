package io.github.gmshield.conversations.service;

import io.github.gmshield.conversations.data.ConversationRow;
import io.github.gmshield.conversations.data.ConversationStore;
import io.github.gmshield.conversations.data.EventBatchRow;
import io.github.gmshield.conversations.data.TurnRow;
import io.github.gmshield.shared.service.Ids;
import io.github.gmshield.vault.service.Vault;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Conversations and answered turns stored straight into a {@link ConversationStore}, sealed as the module seals them,
 * for tests of whole histories (Story 8.6 part B: a conversation of 250 turns). The caller runs each call as the owner,
 * in a transaction.
 */
public final class TestTurns {

    private TestTurns() {
    }

    /** A conversation of the campaign in the area {@code area} ({@code questions} or {@code rules}), with no name. */
    public static UUID conversation(ConversationStore store, UUID owner, UUID campaignId, String area, Instant at) {
        UUID id = Ids.newId();
        store.insertConversation(ConversationRow.started(id, owner, campaignId, area, at));
        return id;
    }

    /** A turn asked at {@code at}, whose answer {@code answer} is done: one text piece, then its end. */
    public static UUID answered(ConversationStore store, Vault vault, UUID owner, UUID conversationId, String question,
                                String answer, Instant at) {
        UUID turnId = Ids.newId();
        store.insertTurn(new TurnRow(turnId, owner, conversationId, Ids.newId(),
                vault.encryptText(Conversations.question(turnId, owner), question), "pt-BR", true, true, true, false,
                Set.of(), at, null, null, null, TurnRow.QUESTION, null, null, null, null, null, null));
        UUID batchId = Ids.newId();
        List<TurnEvent> events = List.of(new TurnEvent(1, TurnEvent.DELTA, answer, null, null, null, null, false, null),
                new TurnEvent(2, TurnEvent.DONE, null, null, null, null, null, false, null));
        store.insertBatch(new EventBatchRow(batchId, owner, turnId, null, null, 1, 2,
                vault.encrypt(Conversations.payload(batchId, owner), TurnEvents.encode(events)), at));
        return turnId;
    }
}
