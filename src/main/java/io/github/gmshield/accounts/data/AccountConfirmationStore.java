package io.github.gmshield.accounts.data;

import java.util.Optional;
import java.util.UUID;

/** The table {@code account_confirmation}: one live link per account, found by its keyed hash only. */
public interface AccountConfirmationStore {

    /** Stores the account's link, replacing the one it had: an older link stops working at once. */
    void replace(AccountConfirmation confirmation);

    /** The link with this hash, expired or not, without removing it. */
    Optional<AccountConfirmation> find(byte[] tokenHash);

    /**
     * Removes and answers the link with this hash, expired or not, in the caller's transaction: a link is used once.
     * Empty when no link has it.
     */
    Optional<AccountConfirmation> take(byte[] tokenHash);

    /** Removes the account's link, if it has one, in the caller's transaction (Story 8.2 part B). */
    void deleteByAccount(UUID accountId);
}
