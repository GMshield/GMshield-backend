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
 * first question. The areas differ only in where the interface lists a conversation and in what the worker is told: a
 * turn it decides on ({@link TurnKind#AUTO}) carries the area ({@link TurnJobs}). An answer is searched the same way
 * in all of them, and a draft (Story 5.3: content the agent writes for the GM to save) may be written in every one.
 *
 * <p>Until contract 1.97.0 {@code rules} took no draft: a draft asked there was refused and {@code auto} was a plain
 * question, so a rule the GM dictated was answered from the sources and never offered for saving. A rule is now
 * drafted there as content is anywhere, and it is checked against the rules in play when it is saved as an artifact
 * of type {@code rule} (Story 7.5: the check of a rule not saved yet, linked by the save).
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

    /** The area this word names; empty for anything else (case matters). */
    public static Optional<Area> of(String word) {
        return Arrays.stream(values()).filter(area -> area.word.equals(word)).findFirst();
    }
}
