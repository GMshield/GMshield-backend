package io.github.gmshield.accounts.data;

import io.github.gmshield.shared.data.RollbackUndo;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** {@code account_confirmation} in memory, keyed by account; a take undoes itself when its transaction rolls back. */
public class InMemoryAccountConfirmationStore implements AccountConfirmationStore {

    public final Map<UUID, AccountConfirmation> rows = new ConcurrentHashMap<>();

    @Override
    public synchronized void replace(AccountConfirmation confirmation) {
        AccountConfirmation before = rows.put(confirmation.accountId(), confirmation);
        RollbackUndo.onRollback(() -> {
            if (before == null) {
                rows.remove(confirmation.accountId());
            } else {
                rows.put(confirmation.accountId(), before);
            }
        });
    }

    @Override
    public Optional<AccountConfirmation> find(byte[] tokenHash) {
        return rows.values().stream().filter(row -> Arrays.equals(row.tokenHash(), tokenHash)).findFirst();
    }

    @Override
    public synchronized Optional<AccountConfirmation> take(byte[] tokenHash) {
        Optional<AccountConfirmation> found = rows.values().stream()
                .filter(row -> Arrays.equals(row.tokenHash(), tokenHash)).findFirst();
        found.ifPresent(row -> {
            rows.remove(row.accountId());
            RollbackUndo.onRollback(() -> rows.put(row.accountId(), row));
        });
        return found;
    }

    @Override
    public synchronized void deleteByAccount(UUID accountId) {
        AccountConfirmation removed = rows.remove(accountId);
        if (removed != null) {
            RollbackUndo.onRollback(() -> rows.put(accountId, removed));
        }
    }
}
