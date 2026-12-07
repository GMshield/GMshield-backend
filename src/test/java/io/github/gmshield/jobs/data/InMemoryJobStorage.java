package io.github.gmshield.jobs.data;

import io.github.gmshield.shared.data.RollbackUndo;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * {@code job} in memory, for tests that run without PostgreSQL. {@link #joined()} undoes its writes when the
 * caller's transaction rolls back (as the real store takes part in it); {@link #separately} runs alone and undoes
 * everything it wrote when its work throws, as its own transaction would.
 */
public class InMemoryJobStorage implements JobStorage {

    public final Map<UUID, JobRow> rows = new ConcurrentHashMap<>();
    /** {@code job_output} (Story 1.15). */
    public final Map<UUID, JobOutputRow> outputs = new ConcurrentHashMap<>();
    /** Runs once before the next locked read: what another transaction commits while the caller waits for the lock. */
    public volatile Runnable beforeNextLockedRead;
    private final Store joined = new Store(true);
    private final Store separate = new Store(false);

    @Override
    public JobStore joined() {
        return joined;
    }

    @Override
    public synchronized <T> T separately(Function<JobStore, T> work) {
        Map<UUID, JobRow> before = new HashMap<>(rows);
        Map<UUID, JobOutputRow> outputsBefore = new HashMap<>(outputs);
        try {
            return work.apply(separate);
        } catch (RuntimeException failure) {
            rows.clear();
            rows.putAll(before);
            outputs.clear();
            outputs.putAll(outputsBefore);
            throw failure;
        }
    }

    public JobRow row(UUID id) {
        return rows.get(id);
    }

    private final class Store implements JobStore {

        private final boolean undoOnRollback;

        Store(boolean undoOnRollback) {
            this.undoOnRollback = undoOnRollback;
        }

        @Override
        public void insert(JobRow row) {
            synchronized (InMemoryJobStorage.this) {
                if (rows.putIfAbsent(row.id(), row) != null) {
                    throw new IllegalStateException("duplicate key");
                }
            }
            if (undoOnRollback) {
                RollbackUndo.onRollback(() -> rows.remove(row.id()));
            }
        }

        @Override
        public Optional<JobRow> find(UUID id) {
            return Optional.ofNullable(rows.get(id));
        }

        @Override
        public Optional<JobRow> findForUpdate(UUID id) {
            Runnable before = beforeNextLockedRead;
            if (before != null) {
                beforeNextLockedRead = null;
                before.run();
            }
            return find(id);
        }

        @Override
        public boolean replace(JobRow expected, JobRow next) {
            JobRow previous;
            synchronized (InMemoryJobStorage.this) {
                previous = rows.get(expected.id());
                if (previous == null || !previous.state().equals(expected.state()) || previous.attempt() != expected.attempt()
                        || !Objects.equals(previous.claimId(), expected.claimId())) {
                    return false;
                }
                rows.put(next.id(), next);
            }
            if (undoOnRollback) {
                JobRow undo = previous;
                RollbackUndo.onRollback(() -> rows.put(undo.id(), undo));
            }
            return true;
        }

        @Override
        public List<JobRow> waiting(String lane, int limit) {
            return rows.values().stream().filter(row -> row.state().equals("waiting") && row.lane().equals(lane))
                    .sorted(Comparator.comparing(JobRow::createdAt).thenComparing(JobRow::id)).limit(limit).toList();
        }

        @Override
        public List<JobRow> oldestWaitingPerOwner(String lane) {
            return new ArrayList<>(rows.values().stream()
                    .filter(row -> row.state().equals("waiting") && row.lane().equals(lane))
                    .collect(Collectors.toMap(JobRow::ownerId, row -> row, (a, b) ->
                            Comparator.comparing(JobRow::createdAt).thenComparing(JobRow::id).compare(a, b) <= 0 ? a : b))
                    .values());
        }

        @Override
        public Optional<UUID> lastOfferedOwner(String lane) {
            return rows.values().stream().filter(row -> row.lane().equals(lane) && row.offeredAt() != null)
                    .max(Comparator.comparing(JobRow::offeredAt).thenComparing(JobRow::id)).map(JobRow::ownerId);
        }

        @Override
        public List<UUID> inProgress(Collection<UUID> ids, UUID owner) {
            return ids.stream().map(rows::get).filter(Objects::nonNull).filter(row -> row.ownerId().equals(owner)
                    && (row.state().equals("offered") || row.state().equals("running"))).map(JobRow::id).toList();
        }

        @Override
        public List<UUID> unended(Collection<UUID> ids, UUID owner) {
            return ids.stream().map(rows::get).filter(Objects::nonNull).filter(row -> row.ownerId().equals(owner)
                    && (row.state().equals("waiting") || row.state().equals("offered")
                    || row.state().equals("running"))).map(JobRow::id).toList();
        }

        @Override
        public boolean endedSince(Collection<UUID> ids, UUID owner, Instant since) {
            return ids.stream().map(rows::get).filter(Objects::nonNull).anyMatch(row -> row.ownerId().equals(owner)
                    && (row.state().equals("done") || row.state().equals("failed")
                    || row.state().equals("cancelled")) && row.updatedAt().isAfter(since));
        }

        @Override
        public List<UUID> failed(Collection<UUID> ids, UUID owner) {
            return ids.stream().map(rows::get).filter(Objects::nonNull).filter(row -> row.ownerId().equals(owner)
                    && row.state().equals("failed")).map(JobRow::id).toList();
        }

        @Override
        public List<UUID> failedOfKind(String kind, UUID owner) {
            return rows.values().stream().filter(row -> row.ownerId().equals(owner) && row.kind().equals(kind)
                    && row.state().equals("failed")).map(JobRow::id).toList();
        }

        @Override
        public List<UUID> unendedOfOwner(UUID owner, String exceptKind) {
            return rows.values().stream().filter(row -> row.ownerId().equals(owner) && !row.kind().equals(exceptKind)
                    && (row.state().equals("waiting") || row.state().equals("offered")
                    || row.state().equals("running"))).map(JobRow::id).sorted().toList();
        }

        @Override
        public List<JobRow> ofKind(UUID owner, String kind) {
            return rows.values().stream().filter(row -> row.ownerId().equals(owner) && row.kind().equals(kind))
                    .sorted(Comparator.comparing(JobRow::createdAt).thenComparing(JobRow::id)).toList();
        }

        @Override
        public int deleteOfOwner(UUID owner, String exceptKind) {
            return deleteWhere(row -> row.ownerId().equals(owner) && !row.kind().equals(exceptKind));
        }

        @Override
        public int deleteOfKind(UUID owner, String kind) {
            return deleteWhere(row -> row.ownerId().equals(owner) && row.kind().equals(kind));
        }

        private int deleteWhere(java.util.function.Predicate<JobRow> which) {
            List<JobRow> gone;
            List<JobOutputRow> goneOutputs;
            synchronized (InMemoryJobStorage.this) {
                gone = rows.values().stream().filter(which).toList();
                java.util.Set<UUID> ids = gone.stream().map(JobRow::id).collect(Collectors.toSet());
                goneOutputs = outputs.values().stream().filter(output -> ids.contains(output.jobId())).toList();
                goneOutputs.forEach(output -> outputs.remove(output.id()));
                gone.forEach(row -> rows.remove(row.id()));
            }
            if (undoOnRollback) {
                RollbackUndo.onRollback(() -> {
                    gone.forEach(row -> rows.put(row.id(), row));
                    goneOutputs.forEach(output -> outputs.put(output.id(), output));
                });
            }
            return gone.size();
        }

        @Override
        public List<UUID> ownersWithFailed(String kind) {
            return rows.values().stream().filter(row -> row.kind().equals(kind) && row.state().equals("failed"))
                    .map(JobRow::ownerId).distinct().sorted().toList();
        }

        @Override
        public long count(String lane, Collection<String> states) {
            return rows.values().stream().filter(row -> row.lane().equals(lane) && states.contains(row.state())).count();
        }

        @Override
        public long failedSince(String lane, Instant since) {
            return rows.values().stream().filter(row -> row.lane().equals(lane) && row.state().equals("failed")
                    && !row.updatedAt().isBefore(since)).count();
        }

        @Override
        public boolean busy(String lane) {
            return rows.values().stream().anyMatch(row -> row.lane().equals(lane)
                    && (row.state().equals("offered") || row.state().equals("running")));
        }

        @Override
        public List<JobRow> lapsed(Instant now, int limit) {
            return rows.values().stream().filter(row -> row.state().equals("running") && !row.claimLapsesAt().isAfter(now))
                    .sorted(Comparator.comparing(JobRow::claimLapsesAt)).limit(limit).toList();
        }

        @Override
        public List<JobRow> unclaimed(Instant offeredBefore, int limit) {
            return rows.values().stream().filter(row -> row.state().equals("offered") && !row.offeredAt().isAfter(offeredBefore))
                    .sorted(Comparator.comparing(JobRow::offeredAt)).limit(limit).toList();
        }

        @Override
        public void lockLane(String lane) {
            // separately() already runs one piece of work at a time
        }

        @Override
        public void insertOutput(JobOutputRow row) {
            synchronized (InMemoryJobStorage.this) {
                if (!rows.containsKey(row.jobId()) || outputs.putIfAbsent(row.id(), row) != null) {
                    throw new IllegalStateException("key or reference refused");
                }
            }
            if (undoOnRollback) {
                RollbackUndo.onRollback(() -> outputs.remove(row.id()));
            }
        }

        @Override
        public Optional<JobOutputRow> findOutput(UUID id) {
            return Optional.ofNullable(outputs.get(id));
        }

        @Override
        public boolean finishOutput(UUID id, long sizeBytes, int pieceCount, Instant now) {
            synchronized (InMemoryJobStorage.this) {
                JobOutputRow row = outputs.get(id);
                if (row == null || !row.state().equals(JobOutputRow.WRITING)) {
                    return false;
                }
                outputs.put(id, new JobOutputRow(id, row.jobId(), row.ownerId(), row.claimId(), JobOutputRow.STORED,
                        sizeBytes, pieceCount, row.createdAt(), now));
                if (undoOnRollback) {
                    RollbackUndo.onRollback(() -> outputs.put(id, row));
                }
                return true;
            }
        }

        @Override
        public long claimOutputBytes(UUID jobId, UUID claimId) {
            return outputs.values().stream().filter(row -> row.jobId().equals(jobId) && row.claimId().equals(claimId)
                    && row.state().equals(JobOutputRow.STORED)).mapToLong(JobOutputRow::sizeBytes).sum();
        }

        @Override
        public boolean deleteOutput(UUID id) {
            return remove(id, row -> true);
        }

        @Override
        public boolean adoptOutput(UUID id, UUID jobId) {
            return remove(id, row -> row.jobId().equals(jobId) && row.state().equals(JobOutputRow.STORED));
        }

        private boolean remove(UUID id, java.util.function.Predicate<JobOutputRow> when) {
            synchronized (InMemoryJobStorage.this) {
                JobOutputRow row = outputs.get(id);
                if (row == null || !when.test(row)) {
                    return false;
                }
                outputs.remove(id);
                if (undoOnRollback) {
                    RollbackUndo.onRollback(() -> outputs.put(id, row));
                }
                return true;
            }
        }

        @Override
        public List<JobOutputRow> orphanOutputs(Instant writingEndedBefore, int limit) {
            return outputs.values().stream().filter(output -> {
                JobRow job = rows.get(output.jobId());
                return job != null && List.of("done", "failed", "cancelled").contains(job.state())
                        && (output.state().equals(JobOutputRow.STORED) || !job.updatedAt().isAfter(writingEndedBefore));
            }).sorted(Comparator.comparing(JobOutputRow::createdAt).thenComparing(JobOutputRow::id)).limit(limit).toList();
        }
    }
}
