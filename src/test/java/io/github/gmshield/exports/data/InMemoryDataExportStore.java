package io.github.gmshield.exports.data;

import io.github.gmshield.shared.data.RollbackUndo;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

/**
 * {@code data_export} in memory (Story 8.6 part B), for tests that run without PostgreSQL: like the table, at most one
 * row per owner, and every change names the owner. A write undoes itself when its transaction rolls back.
 */
public class InMemoryDataExportStore implements DataExportStore {

    public final Map<UUID, DataExportRow> rows = new ConcurrentHashMap<>();

    @Override
    public Optional<DataExportRow> find(UUID ownerId) {
        return rows.values().stream().filter(row -> row.ownerId().equals(ownerId)).findFirst();
    }

    @Override
    public synchronized boolean insert(DataExportRow row) {
        if (find(row.ownerId()).isPresent() || rows.putIfAbsent(row.id(), row) != null) {
            return false;
        }
        RollbackUndo.onRollback(() -> rows.remove(row.id()));
        return true;
    }

    @Override
    public synchronized boolean delete(UUID ownerId, UUID id) {
        DataExportRow found = rows.get(id);
        if (found == null || !found.ownerId().equals(ownerId)) {
            return false;
        }
        rows.remove(id);
        RollbackUndo.onRollback(() -> rows.put(id, found));
        return true;
    }

    @Override
    public synchronized boolean startFile(UUID ownerId, UUID id, UUID fileId) {
        return change(ownerId, id, row -> DataExportRow.PREPARING.equals(row.state()), row -> new DataExportRow(
                row.id(), row.ownerId(), row.state(), row.language(), fileId, row.sizeBytes(), row.pieceCount(),
                row.requestedAt(), row.readyAt(), row.expiresAt()));
    }

    @Override
    public synchronized boolean ready(UUID ownerId, UUID id, UUID fileId, long sizeBytes, int pieceCount, Instant at) {
        return change(ownerId, id, row -> DataExportRow.PREPARING.equals(row.state()) && fileId.equals(row.fileId()),
                row -> new DataExportRow(row.id(), row.ownerId(), DataExportRow.READY, row.language(), fileId,
                        sizeBytes, pieceCount, row.requestedAt(), at, row.expiresAt()));
    }

    @Override
    public synchronized boolean failed(UUID ownerId, UUID id) {
        return change(ownerId, id, row -> DataExportRow.PREPARING.equals(row.state()), row -> new DataExportRow(
                row.id(), row.ownerId(), DataExportRow.FAILED, row.language(), null, row.sizeBytes(),
                row.pieceCount(), row.requestedAt(), row.readyAt(), row.expiresAt()));
    }

    @Override
    public List<DataExportRow> preparing(int limit) {
        return rows.values().stream().filter(row -> DataExportRow.PREPARING.equals(row.state()))
                .sorted(Comparator.comparing(DataExportRow::requestedAt).thenComparing(DataExportRow::id))
                .limit(limit).toList();
    }

    @Override
    public List<DataExportRow> expired(Instant now, int limit) {
        return rows.values().stream().filter(row -> !row.expiresAt().isAfter(now))
                .sorted(Comparator.comparing(DataExportRow::expiresAt).thenComparing(DataExportRow::id))
                .limit(limit).toList();
    }

    private boolean change(UUID ownerId, UUID id, Predicate<DataExportRow> when, UnaryOperator<DataExportRow> to) {
        DataExportRow found = rows.get(id);
        if (found == null || !found.ownerId().equals(ownerId) || !when.test(found)) {
            return false;
        }
        rows.put(id, to.apply(found));
        RollbackUndo.onRollback(() -> rows.put(id, found));
        return true;
    }
}
