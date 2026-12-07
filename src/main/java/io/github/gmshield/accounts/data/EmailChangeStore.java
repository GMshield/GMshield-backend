package io.github.gmshield.accounts.data;

import java.time.Duration;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * The email-change links (Story 8.4 part B), each under {@code gmshield:email-change:<hex of the link's vault hash>}
 * with a time to live: the account the link names, its seal version when the link was made and the new address as a
 * vault ciphertext bound to the account, never the address in the clear or the link itself. An account has at most one
 * live link: {@code gmshield:email-change:account:<account id>} names the newest, and a link it does not name is no
 * link.
 */
public interface EmailChangeStore {

    /** The account a link names, its seal version when the link was made, and the new address encrypted for it. */
    record EmailChange(UUID accountId, int sealVersion, byte[] email) {

        public EmailChange {
            Objects.requireNonNull(accountId, "accountId");
            Objects.requireNonNull(email, "email");
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof EmailChange that && accountId.equals(that.accountId)
                    && sealVersion == that.sealVersion && Arrays.equals(email, that.email);
        }

        @Override
        public int hashCode() {
            return Objects.hash(accountId, sealVersion, Arrays.hashCode(email));
        }

        @Override
        public String toString() {
            return "EmailChange[accountId=" + accountId + ", sealVersion=" + sealVersion + ", email=" + email.length
                    + " bytes]";
        }
    }

    /** Keeps the link as the account's newest: any earlier link of the account stops working. */
    void save(byte[] linkHash, EmailChange change, Duration timeToLive);

    /** The link, if it has not expired or been used and is still its account's newest; reading it leaves it as it was. */
    Optional<EmailChange> find(byte[] linkHash);

    /**
     * Removes and answers the link in one atomic step ({@code GETDEL}): of two calls at once, one only gets it. Empty
     * also when it is no longer its account's newest.
     */
    Optional<EmailChange> take(byte[] linkHash);
}
