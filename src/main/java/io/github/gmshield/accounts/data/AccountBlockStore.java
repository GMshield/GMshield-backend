package io.github.gmshield.accounts.data;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

/** The table {@code account_block} (Story 9.8): the automatic block of an account, at most one. */
public interface AccountBlockStore {

    /** Stores the row, in place of an older one of the account. */
    void put(AccountBlockRow row);

    /** The rows of these accounts; an account without one is left out. */
    List<AccountBlockRow> of(Collection<UUID> accountIds);

    /** Deletes the account's row, if it has one. */
    void delete(UUID accountId);

    /** The accounts stored as blocked whose row, of their seal version, ends at or before {@code now}. */
    List<UUID> due(Instant now);
}
