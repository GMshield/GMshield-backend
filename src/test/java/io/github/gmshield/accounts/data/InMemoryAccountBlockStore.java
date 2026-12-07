package io.github.gmshield.accounts.data;

import io.github.gmshield.shared.data.RollbackUndo;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** {@code account_block} in memory, undone on rollback. Scanned into every unit context. */
@Component
@Primary
@Profile("unit")
public class InMemoryAccountBlockStore implements AccountBlockStore {

    public final Map<UUID, AccountBlockRow> rows = new ConcurrentHashMap<>();
    /** When true, {@link #put} fails the way a lost database connection would. */
    public volatile boolean failing;

    @Override
    public void put(AccountBlockRow row) {
        if (failing) {
            throw new IllegalStateException("the block store is unavailable");
        }
        restoreOnRollback(row.accountId(), rows.put(row.accountId(), row));
    }

    @Override
    public List<AccountBlockRow> of(Collection<UUID> accountIds) {
        return accountIds.stream().map(rows::get).filter(java.util.Objects::nonNull).toList();
    }

    @Override
    public void delete(UUID accountId) {
        restoreOnRollback(accountId, rows.remove(accountId));
    }

    /** Every row past its end: the state and version of the account are the caller's to check here. */
    @Override
    public List<UUID> due(Instant now) {
        return rows.values().stream().filter(row -> !row.endsAt().isAfter(now)).map(AccountBlockRow::accountId).toList();
    }

    private void restoreOnRollback(UUID accountId, AccountBlockRow before) {
        RollbackUndo.onRollback(() -> {
            if (before == null) {
                rows.remove(accountId);
            } else {
                rows.put(accountId, before);
            }
        });
    }
}
