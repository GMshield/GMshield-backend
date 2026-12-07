package io.github.gmshield.conversations.data;

import java.time.Instant;
import java.util.Arrays;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * One row of {@code balance_check_value} (Story 7.6 part A, V59): a value of a verdict, numbered from 1: its name and
 * the model's one-line explanation as vault ciphertexts, and its verdict ({@code within}, {@code above} or
 * {@code below}). Equality compares the bytes; {@code toString} names the check, the number and the verdict only.
 */
public record BalanceCheckValueRow(UUID checkId, UUID ownerId, int number, byte[] name, String verdict,
                                   byte[] explanation, Instant createdAt) {

    public static final String WITHIN = "within";
    public static final String ABOVE = "above";
    public static final String BELOW = "below";
    /** The verdicts a value can have. */
    public static final Set<String> VERDICTS = Set.of(WITHIN, ABOVE, BELOW);

    public BalanceCheckValueRow {
        Objects.requireNonNull(checkId, "checkId");
        Objects.requireNonNull(ownerId, "ownerId");
        Objects.requireNonNull(createdAt, "createdAt");
        if (number < 1) {
            throw new IllegalArgumentException("conversations.balance_value_number_invalid");
        }
        if (!VERDICTS.contains(verdict)) {
            throw new IllegalArgumentException("conversations.balance_verdict_invalid");
        }
        name = name.clone();
        explanation = explanation.clone();
    }

    @Override
    public byte[] name() {
        return name.clone();
    }

    @Override
    public byte[] explanation() {
        return explanation.clone();
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof BalanceCheckValueRow that && checkId.equals(that.checkId)
                && ownerId.equals(that.ownerId) && number == that.number && Arrays.equals(name, that.name)
                && verdict.equals(that.verdict) && Arrays.equals(explanation, that.explanation)
                && createdAt.equals(that.createdAt);
    }

    @Override
    public int hashCode() {
        return Objects.hash(checkId, ownerId, number, Arrays.hashCode(name), verdict, Arrays.hashCode(explanation),
                createdAt);
    }

    @Override
    public String toString() {
        return "BalanceCheckValueRow[checkId=" + checkId + ", number=" + number + ", verdict=" + verdict + "]";
    }
}
