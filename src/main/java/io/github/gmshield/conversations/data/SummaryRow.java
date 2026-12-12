package io.github.gmshield.conversations.data;

import java.time.Instant;
import java.util.UUID;

/**
 * A conversation's running summary as stored (V77): the summary (a vault ciphertext; null for none), the last turn it
 * covers ({@code throughTurnId} and that turn's {@code created_at}; both null with no summary), and the epoch every
 * change of the summary and every dismissal or restore of a turn of the conversation raises. {@code toString} names the
 * pointer and the epoch only.
 */
public record SummaryRow(byte[] summary, UUID throughTurnId, Instant throughAt, long epoch) {

    /** No summary, at this epoch. */
    public static SummaryRow none(long epoch) {
        return new SummaryRow(null, null, null, epoch);
    }

    public SummaryRow {
        summary = summary == null ? null : summary.clone();
    }

    @Override
    public byte[] summary() {
        return summary == null ? null : summary.clone();
    }

    /** Whether a summary is stored, with its pointer. */
    public boolean present() {
        return summary != null && throughTurnId != null && throughAt != null;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof SummaryRow that && epoch == that.epoch
                && java.util.Arrays.equals(summary, that.summary)
                && java.util.Objects.equals(throughTurnId, that.throughTurnId)
                && java.util.Objects.equals(throughAt, that.throughAt);
    }

    @Override
    public int hashCode() {
        return java.util.Objects.hash(java.util.Arrays.hashCode(summary), throughTurnId, throughAt, epoch);
    }

    @Override
    public String toString() {
        return "SummaryRow[through=" + throughTurnId + ", epoch=" + epoch + "]";
    }
}
