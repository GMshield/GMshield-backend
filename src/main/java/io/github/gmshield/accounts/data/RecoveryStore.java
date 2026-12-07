package io.github.gmshield.accounts.data;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

/**
 * The password-recovery links (Story 8.3), each under {@code gmshield:recovery:<hex of the link's vault hash>} with a
 * time to live: only the account the link names and its seal version when the link was made, never an address, a
 * username or the link itself.
 */
public interface RecoveryStore {

    /** The account a link names, at the seal version it had when the link was made. */
    record Recovery(UUID accountId, int sealVersion) {
    }

    void save(byte[] linkHash, Recovery recovery, Duration timeToLive);

    /** The link, if it has not expired or been used; reading it leaves it as it was. */
    Optional<Recovery> find(byte[] linkHash);

    /** Removes and answers the link in one atomic step ({@code GETDEL}): of two calls at once, one only gets it. */
    Optional<Recovery> take(byte[] linkHash);
}
