package io.github.gmshield.jobs.data;

import io.github.gmshield.shared.data.RollbackUndo;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * {@code index_count_source} in memory (Story 10.6 part A), for tests that run without PostgreSQL: a write is undone when
 * the caller's transaction rolls back, as the real store takes part in it.
 */
public class InMemoryIndexCountStore implements IndexCountStore {

    /** The rows, by job id then position. */
    public final Map<UUID, Map<Integer, IndexCountSourceRow>> rows = new ConcurrentHashMap<>();

    @Override
    public synchronized void insert(List<IndexCountSourceRow> inserted) {
        for (IndexCountSourceRow row : inserted) {
            Map<Integer, IndexCountSourceRow> ofJob = rows.computeIfAbsent(row.jobId(), id -> new ConcurrentHashMap<>());
            if (ofJob.containsKey(row.position())
                    || ofJob.values().stream().anyMatch(other -> other.sourceId().equals(row.sourceId()))) {
                throw new IllegalStateException("duplicate key");
            }
            ofJob.put(row.position(), row);
            RollbackUndo.onRollback(() -> ofJob.remove(row.position()));
        }
    }

    @Override
    public List<IndexCountSourceRow> of(UUID jobId, UUID owner) {
        return rows.getOrDefault(jobId, Map.of()).values().stream().filter(row -> row.ownerId().equals(owner))
                .sorted(Comparator.comparingInt(IndexCountSourceRow::position)).toList();
    }

    @Override
    public synchronized int deleteOf(UUID jobId, UUID owner) {
        Map<Integer, IndexCountSourceRow> ofJob = rows.getOrDefault(jobId, Map.of());
        List<IndexCountSourceRow> going = ofJob.values().stream().filter(row -> row.ownerId().equals(owner)).toList();
        going.forEach(row -> ofJob.remove(row.position()));
        RollbackUndo.onRollback(() -> going.forEach(row -> ofJob.put(row.position(), row)));
        return going.size();
    }

    /** Every row of every owner, by job then position. */
    public List<IndexCountSourceRow> all() {
        return rows.values().stream().flatMap(ofJob -> ofJob.values().stream())
                .sorted(Comparator.comparing(IndexCountSourceRow::jobId)
                        .thenComparingInt(IndexCountSourceRow::position)).toList();
    }
}
