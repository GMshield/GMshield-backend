package io.github.gmshield.accounts.data;

import java.time.Instant;
import java.util.Arrays;
import java.util.Objects;
import java.util.UUID;

/** One row of {@code account_block} as stored (Story 9.8); its seal is checked by the service. */
public record AccountBlockRow(UUID accountId, String kind, long count, String events, Instant startedAt, Instant endsAt,
                              int sealVersion, byte[] seal) {

    @Override
    public boolean equals(Object other) {
        return other instanceof AccountBlockRow that && Objects.equals(accountId, that.accountId)
                && Objects.equals(kind, that.kind) && count == that.count && Objects.equals(events, that.events)
                && Objects.equals(startedAt, that.startedAt) && Objects.equals(endsAt, that.endsAt)
                && sealVersion == that.sealVersion && Arrays.equals(seal, that.seal);
    }

    @Override
    public int hashCode() {
        return Objects.hash(accountId, kind, count, events, startedAt, endsAt, sealVersion, Arrays.hashCode(seal));
    }

    @Override
    public String toString() {
        return "AccountBlockRow[accountId=" + accountId + ", kind=" + kind + ", count=" + count + ", endsAt=" + endsAt
                + ", sealVersion=" + sealVersion + "]";
    }
}
