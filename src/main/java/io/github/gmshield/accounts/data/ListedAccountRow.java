package io.github.gmshield.accounts.data;

import java.time.Instant;

/** An account row and when it was created (Story 9.5: the list administrators read). */
public record ListedAccountRow(AccountRow row, Instant createdAt) {
}
