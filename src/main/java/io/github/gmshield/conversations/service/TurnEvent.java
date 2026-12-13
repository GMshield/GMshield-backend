package io.github.gmshield.conversations.service;

import java.util.UUID;

/**
 * One event of a turn's answer as the GM's stream sends it (Story 2.4): its sequence (1, 2, … per turn) and its kind,
 * {@code delta} with its text, {@code citation} with a passage id (or, Story 4.3 part C, a record id) and an offset,
 * {@code tier} with a tier word and an
 * offset (Story 3.7: that tier's version of the answer starts there; Story 3.8: {@value #MODEL} starts a part from the
 * model's own knowledge; contract 1.98.0: {@value #OWN} starts a part that holds the GM's own content), {@code done}
 * ({@code stopped} when the GM stopped the answer, Story 2.6), or {@code error} with a code. {@code toString} never
 * names the text.
 */
public record TurnEvent(long sequence, String type, String text, UUID passageId, UUID recordId, Integer offset,
                        String code, boolean stopped, String tier) {

    public static final String DELTA = "delta";
    public static final String CITATION = "citation";
    public static final String TIER = "tier";
    public static final String DONE = "done";
    public static final String ERROR = "error";
    /** The tier word of a part from the model's own knowledge (Story 3.8): a turn-event tier, never a source's. */
    public static final String MODEL = "model";
    /**
     * The tier word of a part that holds the GM's own content (contract 1.98.0): what the GM stated or dictated, which
     * the worker wrote with no source. A turn-event tier, never a source's; a turn that stored one is not silent.
     */
    public static final String OWN = "own";

    /**
     * The word of a turn whose text holds dice the application rolled (contract 1.100.0): the worker drew them, not the
     * model, and they have no source. Its offset opens no part; a turn that stored one is not silent.
     */
    public static final String ROLL = "roll";

    /** Whether the answer ends with this event. */
    public boolean last() {
        return DONE.equals(type) || ERROR.equals(type);
    }

    TurnEvent at(long newSequence) {
        return new TurnEvent(newSequence, type, text, passageId, recordId, offset, code, stopped, tier);
    }

    @Override
    public String toString() {
        return "TurnEvent[sequence=" + sequence + ", type=" + type + "]";
    }
}
