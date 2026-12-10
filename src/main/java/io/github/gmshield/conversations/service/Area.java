package io.github.gmshield.conversations.service;

import io.github.gmshield.conversations.data.ConversationRow;
import java.util.Arrays;
import java.util.Optional;

/**
 * The area of the sidebar a conversation belongs to (Story 3.10): {@code questions} (Consultas), {@code rules}
 * (Criação de Regras) or, from contract 1.93.0, one of the creation assistants: {@code stories} (Criação de
 * Histórias), {@code character-creation} (Criação de Personagens: characters, classes, abilities and skills; not
 * {@code characters}, which names the library's page of the campaign's characters in the interface), {@code monsters}
 * (Criação de Monstros) and {@code encounters} (Criação de Encontros). It is fixed when the conversation is made by its
 * first question. The areas differ in where the interface lists a conversation and in whether a draft may be written
 * there ({@link #drafts()}); a turn the worker decides on ({@link TurnKind#AUTO}) tells it the area ({@link TurnJobs}),
 * and an answer is searched the same way in all of them.
 */
public enum Area {
    QUESTIONS(ConversationRow.QUESTIONS),
    RULES(ConversationRow.RULES),
    STORIES(ConversationRow.STORIES),
    CHARACTER_CREATION(ConversationRow.CHARACTER_CREATION),
    MONSTERS(ConversationRow.MONSTERS),
    ENCOUNTERS(ConversationRow.ENCOUNTERS);

    private final String word;

    Area(String word) {
        this.word = word;
    }

    /** The word stored and sent for it. */
    public String word() {
        return word;
    }

    /**
     * Whether a draft (Story 5.3: content the agent writes for the GM to save) may be written in this area: in
     * Consultas and in every creation assistant but Criação de Regras, whose rules are checked against the rules in
     * play instead.
     */
    public boolean drafts() {
        return this != RULES;
    }

    /** The area this word names; empty for anything else (case matters). */
    public static Optional<Area> of(String word) {
        return Arrays.stream(values()).filter(area -> area.word.equals(word)).findFirst();
    }
}
