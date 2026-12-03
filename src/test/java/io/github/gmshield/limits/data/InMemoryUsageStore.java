package io.github.gmshield.limits.data;

import io.github.gmshield.shared.data.RollbackUndo;
import java.time.LocalDate;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * {@code model_call_usage} and the monthly totals in memory, for tests that run without PostgreSQL: one row per call id,
 * undone on rollback. The installation's cost can be told to fail.
 */
public class InMemoryUsageStore implements UsageStore {

    /** An account's month. */
    public record AccountMonth(UUID ownerId, LocalDate month) {
    }

    public final Map<UUID, UsageRow> rows = new ConcurrentHashMap<>();
    public final Map<AccountMonth, Long> accountCosts = new ConcurrentHashMap<>();
    public final Map<LocalDate, Long> installationCosts = new ConcurrentHashMap<>();

    /** When true, every reading of the installation's cost fails the way a lost database connection would. */
    public volatile boolean failing;

    @Override
    public boolean insertOnce(UsageRow row) {
        if (rows.putIfAbsent(row.callId(), row) != null) {
            return false;
        }
        RollbackUndo.onRollback(() -> rows.remove(row.callId()));
        return true;
    }

    @Override
    public void addCost(UUID ownerId, LocalDate month, long costNanos) {
        AccountMonth account = new AccountMonth(ownerId, month);
        accountCosts.merge(account, costNanos, Math::addExact);
        installationCosts.merge(month, costNanos, Math::addExact);
        RollbackUndo.onRollback(() -> {
            accountCosts.computeIfPresent(account, (key, total) -> total - costNanos);
            installationCosts.computeIfPresent(month, (key, total) -> total - costNanos);
        });
    }

    @Override
    public Map<UUID, Long> costs(Collection<UUID> ownerIds, LocalDate month) {
        Map<UUID, Long> costs = new HashMap<>();
        accountCosts.forEach((key, cost) -> {
            if (ownerIds.contains(key.ownerId()) && key.month().equals(month)) {
                costs.put(key.ownerId(), cost);
            }
        });
        return costs;
    }

    @Override
    public long installationCost(LocalDate month) {
        if (failing) {
            throw new IllegalStateException("the costs are unavailable");
        }
        return installationCosts.getOrDefault(month, 0L);
    }

    @Override
    public int deleteOwner(UUID ownerId) {
        List<UsageRow> gone = rows.values().stream().filter(row -> row.ownerId().equals(ownerId)).toList();
        gone.forEach(row -> rows.remove(row.callId()));
        RollbackUndo.onRollback(() -> gone.forEach(row -> rows.put(row.callId(), row)));
        return gone.size();
    }

    @Override
    public int deleteTotals(UUID ownerId) {
        Map<AccountMonth, Long> gone = new ConcurrentHashMap<>(accountCosts);
        gone.keySet().removeIf(key -> !key.ownerId().equals(ownerId));
        accountCosts.keySet().removeAll(gone.keySet());
        RollbackUndo.onRollback(() -> accountCosts.putAll(gone));
        return gone.size();
    }
}
