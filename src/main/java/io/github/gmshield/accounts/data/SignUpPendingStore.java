package io.github.gmshield.accounts.data;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

/**
 * The pending sign-ups (Story 8.1 part B), each under
 * {@code gmshield:sign-up:pending:<hex of the pending token's vault hash>} with a time to live: only the account the
 * sign-up's answer concerned and its seal version then, never an address, a username or a link.
 */
public interface SignUpPendingStore {

    /** The account a sign-up's answer concerned, at the seal version it had once answered. */
    record Pending(UUID accountId, int sealVersion) {
    }

    void save(byte[] pendingHash, Pending pending, Duration timeToLive);

    /** The pending sign-up, if it has not expired; reading it leaves its time to live as it was. */
    Optional<Pending> find(byte[] pendingHash);
}
