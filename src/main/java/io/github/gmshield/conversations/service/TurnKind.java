package io.github.gmshield.conversations.service;

import io.github.gmshield.conversations.data.TurnRow;
import java.util.Arrays;
import java.util.Optional;

/**
 * What the GM asked for in a turn (Story 5.3 part A, public contract 1.46.0): a question, answered by a
 * {@link AnswerJobs} job, or a draft, written by a {@link DraftJobs} job from the same sources. A draft is written only
 * in an area that takes drafts ({@link Area#drafts()}).
 *
 * <p>From contract 1.93.0 a turn may also be asked as {@link #AUTO}: the GM chose neither, and the worker decides which
 * of the two the request is ({@link TurnJobs}). {@code auto} is a way of asking, never a stored kind: such a turn is
 * stored as a question ({@link #stored()}) and becomes a draft when the worker says so.
 */
public enum TurnKind {
    QUESTION(TurnRow.QUESTION, AnswerJobs.KIND),
    DRAFT(TurnRow.DRAFT, DraftJobs.KIND),
    AUTO("auto", TurnJobs.KIND);

    private final String word;
    private final String jobKind;

    TurnKind(String word, String jobKind) {
        this.word = word;
        this.jobKind = jobKind;
    }

    /** Its word, as the API has it. */
    public String word() {
        return word;
    }

    /** The word {@code turn.kind} takes when a turn is asked this way: {@link #AUTO} starts as a question. */
    public String stored() {
        return this == AUTO ? TurnRow.QUESTION : word;
    }

    /** The kind of the job that answers a turn of this kind. */
    String jobKind() {
        return jobKind;
    }

    /** The kind with this word; empty for any other. */
    public static Optional<TurnKind> of(String word) {
        return Arrays.stream(values()).filter(kind -> kind.word.equals(word)).findFirst();
    }

    /** The kind a stored turn has: a question unless it is a draft (a row never holds {@code auto}). */
    public static TurnKind ofStored(String word) {
        return TurnRow.DRAFT.equals(word) ? DRAFT : QUESTION;
    }
}
