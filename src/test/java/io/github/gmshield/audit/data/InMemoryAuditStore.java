package io.github.gmshield.audit.data;

import io.github.gmshield.shared.data.RollbackUndo;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;

/** {@code audit_entry} in memory, for tests that run without PostgreSQL; it can be told to fail. */
public class InMemoryAuditStore implements AuditStore {

    public final List<AuditRow> rows = new CopyOnWriteArrayList<>();
    /** When true, every append fails the way a lost database connection would. */
    public volatile boolean failing;

    @Override
    public void append(AuditRow row) {
        if (failing) {
            throw new IllegalStateException("the audit store is unavailable");
        }
        rows.add(row);
        RollbackUndo.onRollback(() -> rows.remove(row));
    }

    @Override
    public List<AuditRow> page(String action, UUID accountId, int offset, int limit) {
        return matching(action, accountId)
                .sorted(Comparator.comparing(AuditRow::at).thenComparing(row -> row.id().toString()).reversed())
                .skip(offset).limit(limit).toList();
    }

    @Override
    public long count(String action, UUID accountId) {
        return matching(action, accountId).count();
    }

    private Stream<AuditRow> matching(String action, UUID accountId) {
        return rows.stream().filter(row -> (action == null || action.equals(row.action()))
                && (accountId == null || accountId.equals(row.accountId())));
    }
}
