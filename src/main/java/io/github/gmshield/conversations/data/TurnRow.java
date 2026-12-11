package io.github.gmshield.conversations.data;

import java.time.Instant;
import java.util.Arrays;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * One row of {@code turn}: a question (a vault ciphertext), its language ({@code pt-BR}, {@code en} or null), the scope
 * settings frozen with it, the job that answers it, and when the GM stopped its answer (Story 2.6; null when never).
 * From Story 3.5 the frozen settings include the other tier's switch and the ids of the materials switched off
 * ({@code turn_material_off}). From Story 3.11, when the GM dismissed it ({@code dismissed_at}; null while shown).
 * From Story 3.12, when the GM bookmarked its answer ({@code bookmarked_at}; null while not saved).
 * From Story 5.3 part A, its kind ({@code kind}, V47): {@value #QUESTION}, answered by a {@code question.answer} job,
 * or {@value #DRAFT}, drafted by a {@code content.draft} job; null reads as {@value #QUESTION}. From contract 1.93.0 a
 * turn asked as {@code auto} is stored as {@value #QUESTION} and becomes {@value #DRAFT} when its
 * {@code conversation.turn} job says the worker wrote a draft ({@code ConversationStore#markDraft}).
 * From Story 5.3 part B (V48), a finished draft's proposal: its suggested name ({@code proposal_name}, a vault
 * ciphertext) and record type key ({@code proposal_type}, plain), both null when it has none; the type is set only with
 * a name.
 * From Story 5.4 part A (V49), a draft's save state: the artifact it was saved as ({@code saved_record_id}; null when
 * never saved, or once that artifact is gone) and when its save card was closed ({@code save_declined_at}: by "Agora
 * não", or by a save; null while it is offered).
 * From Story 7.1 (V57), the campaign's party size and level frozen when it was asked ({@code party_size},
 * {@code party_level}), each a vault ciphertext of its decimal text, null when not set (and on a turn from before V57).
 * {@code toString} names ids only.
 */
public record TurnRow(UUID id, UUID ownerId, UUID conversationId, UUID jobId, byte[] question, String language,
                      boolean campaignTier, boolean systemTier, boolean otherTier, boolean modelKnowledge,
                      Set<UUID> materialsOff, Instant createdAt, Instant stoppedAt, Instant dismissedAt,
                      Instant bookmarkedAt, String kind, byte[] proposalName, String proposalType,
                      UUID savedRecordId, Instant saveDeclinedAt, byte[] partySize, byte[] partyLevel) {

    /** The kind of a turn the GM asked as a question (Story 5.3 part A): the default. */
    public static final String QUESTION = "question";
    /** The kind of a turn the GM asked as a draft in the questions area (Story 5.3 part A). */
    public static final String DRAFT = "draft";

    public TurnRow {
        question = question.clone();
        proposalName = proposalName == null ? null : proposalName.clone();
        partySize = partySize == null ? null : partySize.clone();
        partyLevel = partyLevel == null ? null : partyLevel.clone();
        proposalType = proposalName == null ? null : proposalType;
        kind = kind == null ? QUESTION : kind;
        materialsOff = materialsOff == null ? Set.of() : Set.copyOf(materialsOff);
    }

    @Override
    public byte[] question() {
        return question.clone();
    }

    /** The proposal's name, a vault ciphertext; null when the turn has no proposal (Story 5.3 part B). */
    @Override
    public byte[] proposalName() {
        return proposalName == null ? null : proposalName.clone();
    }

    /** The frozen party size, a vault ciphertext; null when not set (Story 7.1). */
    @Override
    public byte[] partySize() {
        return partySize == null ? null : partySize.clone();
    }

    /** The frozen party level, a vault ciphertext; null when not set (Story 7.1). */
    @Override
    public byte[] partyLevel() {
        return partyLevel == null ? null : partyLevel.clone();
    }

    /** Whether the turn has a proposal (Story 5.3 part B). */
    public boolean proposed() {
        return proposalName != null;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof TurnRow that && campaignTier == that.campaignTier && systemTier == that.systemTier
                && otherTier == that.otherTier && modelKnowledge == that.modelKnowledge
                && materialsOff.equals(that.materialsOff) && Objects.equals(id, that.id)
                && Objects.equals(ownerId, that.ownerId) && Objects.equals(conversationId, that.conversationId)
                && Objects.equals(jobId, that.jobId) && Arrays.equals(question, that.question)
                && Objects.equals(language, that.language) && Objects.equals(createdAt, that.createdAt)
                && Objects.equals(stoppedAt, that.stoppedAt) && Objects.equals(dismissedAt, that.dismissedAt)
                && Objects.equals(bookmarkedAt, that.bookmarkedAt) && Objects.equals(kind, that.kind)
                && Arrays.equals(proposalName, that.proposalName) && Objects.equals(proposalType, that.proposalType)
                && Objects.equals(savedRecordId, that.savedRecordId)
                && Objects.equals(saveDeclinedAt, that.saveDeclinedAt) && Arrays.equals(partySize, that.partySize)
                && Arrays.equals(partyLevel, that.partyLevel);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, ownerId, conversationId, jobId, Arrays.hashCode(question), language, campaignTier,
                systemTier, otherTier, modelKnowledge, materialsOff, createdAt, stoppedAt, dismissedAt, bookmarkedAt,
                kind, Arrays.hashCode(proposalName), proposalType, savedRecordId, saveDeclinedAt,
                Arrays.hashCode(partySize), Arrays.hashCode(partyLevel));
    }

    /** This row, stopped at {@code at}. */
    public TurnRow stopped(Instant at) {
        return new TurnRow(id, ownerId, conversationId, jobId, question, language, campaignTier, systemTier,
                otherTier, modelKnowledge, materialsOff, createdAt, at, dismissedAt, bookmarkedAt, kind,
                proposalName, proposalType, savedRecordId, saveDeclinedAt, partySize, partyLevel);
    }

    /** This row, dismissed at {@code at} (Story 3.11; null: shown again). */
    public TurnRow dismissed(Instant at) {
        return new TurnRow(id, ownerId, conversationId, jobId, question, language, campaignTier, systemTier,
                otherTier, modelKnowledge, materialsOff, createdAt, stoppedAt, at, bookmarkedAt, kind,
                proposalName, proposalType, savedRecordId, saveDeclinedAt, partySize, partyLevel);
    }

    /** This row, bookmarked at {@code at} (Story 3.12; null: not saved). */
    public TurnRow bookmarked(Instant at) {
        return new TurnRow(id, ownerId, conversationId, jobId, question, language, campaignTier, systemTier,
                otherTier, modelKnowledge, materialsOff, createdAt, stoppedAt, dismissedAt, at, kind,
                proposalName, proposalType, savedRecordId, saveDeclinedAt, partySize, partyLevel);
    }

    /** This row as a draft (contract 1.93.0: a turn asked as {@code auto} that the worker decided is one). */
    public TurnRow drafted() {
        return new TurnRow(id, ownerId, conversationId, jobId, question, language, campaignTier, systemTier,
                otherTier, modelKnowledge, materialsOff, createdAt, stoppedAt, dismissedAt, bookmarkedAt, DRAFT,
                proposalName, proposalType, savedRecordId, saveDeclinedAt, partySize, partyLevel);
    }

    /**
     * This row with a proposal (Story 5.3 part B): {@code name} a vault ciphertext, {@code type} a record type key or
     * null.
     */
    public TurnRow proposed(byte[] name, String type) {
        return new TurnRow(id, ownerId, conversationId, jobId, question, language, campaignTier, systemTier,
                otherTier, modelKnowledge, materialsOff, createdAt, stoppedAt, dismissedAt, bookmarkedAt, kind, name,
                type, savedRecordId, saveDeclinedAt, partySize, partyLevel);
    }

    /**
     * This row with its save state (Story 5.4 part A): the artifact it was saved as (null for none) and when its card
     * was closed (null while offered).
     */
    public TurnRow saving(UUID savedRecord, Instant declinedAt) {
        return new TurnRow(id, ownerId, conversationId, jobId, question, language, campaignTier, systemTier,
                otherTier, modelKnowledge, materialsOff, createdAt, stoppedAt, dismissedAt, bookmarkedAt, kind,
                proposalName, proposalType, savedRecord, declinedAt, partySize, partyLevel);
    }

    @Override
    public String toString() {
        return "TurnRow[id=" + id + ", jobId=" + jobId + "]";
    }
}
