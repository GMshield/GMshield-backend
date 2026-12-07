package io.github.gmshield.accounts.data;

import java.time.Instant;
import java.util.Arrays;
import java.util.Objects;
import java.util.UUID;

/**
 * The live confirmation link of an unconfirmed account (Story 8.1): only the link's keyed hash is stored. Its
 * {@code toString} never shows the hash.
 */
public record AccountConfirmation(UUID accountId, byte[] tokenHash, Instant expiresAt) {

    @Override
    public boolean equals(Object other) {
        return other instanceof AccountConfirmation that && Objects.equals(accountId, that.accountId)
                && Arrays.equals(tokenHash, that.tokenHash) && Objects.equals(expiresAt, that.expiresAt);
    }

    @Override
    public int hashCode() {
        return Objects.hash(accountId, Arrays.hashCode(tokenHash), expiresAt);
    }

    @Override
    public String toString() {
        return "AccountConfirmation[accountId=" + accountId + ", expiresAt=" + expiresAt + "]";
    }
}
