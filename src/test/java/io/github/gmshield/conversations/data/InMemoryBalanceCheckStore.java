package io.github.gmshield.conversations.data;

import io.github.gmshield.shared.data.RollbackUndo;
import io.github.gmshield.shared.service.OwnerContext;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * {@code balance_check}, {@code balance_check_record} and {@code balance_check_value} in memory (Story 7.6 part A), for
 * tests that run without PostgreSQL. Like Hibernate's {@code @TenantId}, it sees the rows of the {@link OwnerContext}'s
 * owner only; like the tables, a (check, number) and a (check, record) are unique, a failed check has a code, a done one
 * an outcome, and a level is set exactly when the outcome is not {@code no_level}. A write undoes itself when its
 * transaction rolls back.
 */
public class InMemoryBalanceCheckStore implements BalanceCheckStore {

    private static final Set<String> STATES = Set.of(BalanceCheckRow.PENDING, BalanceCheckRow.DONE,
            BalanceCheckRow.FAILED);
    private static final Set<String> OUTCOMES = Set.of(BalanceCheckRow.VERDICT, BalanceCheckRow.TOO_FEW,
            BalanceCheckRow.NO_LEVEL);

    public final Map<UUID, BalanceCheckRow> checks = new ConcurrentHashMap<>();
    public final Map<String, BalanceCheckRecordRow> records = new ConcurrentHashMap<>();
    public final Map<String, BalanceCheckValueRow> values = new ConcurrentHashMap<>();

    @Override
    public synchronized void insertCheck(BalanceCheckRow row) {
        ownerFor(row.ownerId());
        if (!checked(row.state(), row.code(), row.outcome(), row.level())
                || (row.artifactId() == null) != (row.artifactVersion() == null)
                || checks.values().stream().anyMatch(other ->
                other.ownerId().equals(row.ownerId()) && other.jobId().equals(row.jobId()))
                || checks.putIfAbsent(row.id(), row) != null) {
            throw new IllegalStateException("key or check refused");
        }
        RollbackUndo.onRollback(() -> checks.remove(row.id()));
    }

    @Override
    public Optional<BalanceCheckRow> checkById(UUID id) {
        return owned(checks).filter(row -> row.id().equals(id)).findFirst();
    }

    @Override
    public synchronized boolean link(UUID id, UUID campaignId, UUID artifactId, int version) {
        Optional<BalanceCheckRow> found = owned(checks).filter(row -> row.id().equals(id) && row.unlinked()
                && row.campaignId().equals(campaignId)).findFirst();
        found.ifPresent(before -> {
            ownerFor(before.ownerId());
            checks.put(id, before.linked(artifactId, version));
            RollbackUndo.onRollback(() -> checks.put(id, before));
        });
        return found.isPresent();
    }

    @Override
    public Optional<BalanceCheckRow> checkOfJob(UUID jobId) {
        return owned(checks).filter(row -> row.jobId().equals(jobId)).findFirst();
    }

    @Override
    public List<BalanceCheckRow> checksOf(UUID artifactId) {
        return owned(checks).filter(row -> artifactId.equals(row.artifactId()))
                .sorted(Comparator.comparing(BalanceCheckRow::createdAt).thenComparing(BalanceCheckRow::id).reversed())
                .toList();
    }

    @Override
    public List<BalanceCheckRow> checksOfArtifacts(Collection<UUID> artifactIds) {
        return owned(checks).filter(row -> row.artifactId() != null && artifactIds.contains(row.artifactId()))
                .toList();
    }

    @Override
    public List<BalanceCheckRow> checksOfCampaigns(Collection<UUID> campaignIds) {
        return owned(checks).filter(row -> campaignIds.contains(row.campaignId())).toList();
    }

    @Override
    public synchronized boolean endCheck(UUID id, String state, String code, String outcome, byte[] level) {
        Optional<BalanceCheckRow> found = owned(checks).filter(row -> row.id().equals(id)).findFirst();
        found.ifPresent(before -> {
            ownerFor(before.ownerId());
            if (!checked(state, code, outcome, level)) {
                throw new IllegalStateException("check refused");
            }
            checks.put(id, before.ended(state, code, outcome, level));
            RollbackUndo.onRollback(() -> checks.put(id, before));
        });
        return found.isPresent();
    }

    @Override
    public synchronized void insertRecords(List<BalanceCheckRecordRow> rows) {
        for (BalanceCheckRecordRow row : rows) {
            ownerFor(row.ownerId());
            BalanceCheckRow check = checks.get(row.checkId());
            boolean repeated = records.values().stream().anyMatch(other -> other.checkId().equals(row.checkId())
                    && other.recordId().equals(row.recordId()));
            String key = row.checkId() + ":" + row.number();
            if (check == null || !check.ownerId().equals(row.ownerId()) || repeated
                    || records.putIfAbsent(key, row) != null) {
                throw new IllegalStateException("key, reference or check refused");
            }
            RollbackUndo.onRollback(() -> records.remove(key));
        }
    }

    @Override
    public synchronized void insertValues(List<BalanceCheckValueRow> rows) {
        for (BalanceCheckValueRow row : rows) {
            ownerFor(row.ownerId());
            BalanceCheckRow check = checks.get(row.checkId());
            String key = row.checkId() + ":" + row.number();
            if (check == null || !check.ownerId().equals(row.ownerId()) || values.putIfAbsent(key, row) != null) {
                throw new IllegalStateException("key or check refused");
            }
            RollbackUndo.onRollback(() -> values.remove(key));
        }
    }

    @Override
    public List<BalanceCheckRecordRow> records(UUID checkId) {
        return owned(records).filter(row -> row.checkId().equals(checkId))
                .sorted(Comparator.comparingInt(BalanceCheckRecordRow::number)).toList();
    }

    @Override
    public List<BalanceCheckValueRow> values(UUID checkId) {
        return owned(values).filter(row -> row.checkId().equals(checkId))
                .sorted(Comparator.comparingInt(BalanceCheckValueRow::number)).toList();
    }

    @Override
    public synchronized boolean deleteCheck(UUID id) {
        Optional<BalanceCheckRow> found = owned(checks).filter(row -> row.id().equals(id)).findFirst();
        found.ifPresent(check -> {
            ownerFor(check.ownerId());
            for (BalanceCheckRecordRow row : records(id)) {
                String key = row.checkId() + ":" + row.number();
                records.remove(key);
                RollbackUndo.onRollback(() -> records.put(key, row));
            }
            for (BalanceCheckValueRow row : values(id)) {
                String key = row.checkId() + ":" + row.number();
                values.remove(key);
                RollbackUndo.onRollback(() -> values.put(key, row));
            }
            checks.remove(id);
            RollbackUndo.onRollback(() -> checks.put(id, check));
        });
        return found.isPresent();
    }

    /** Every owner's check run by this job (tests). */
    public Optional<BalanceCheckRow> anyCheckOfJob(UUID jobId) {
        return checks.values().stream().filter(row -> row.jobId().equals(jobId)).findFirst();
    }

    /** Every owner's checks of this artifact, newest first (tests). */
    public List<BalanceCheckRow> anyChecksOf(UUID artifactId) {
        return checks.values().stream().filter(row -> artifactId.equals(row.artifactId()))
                .sorted(Comparator.comparing(BalanceCheckRow::createdAt).thenComparing(BalanceCheckRow::id).reversed())
                .toList();
    }

    private static boolean checked(String state, String code, String outcome, byte[] level) {
        return STATES.contains(state) && (BalanceCheckRow.FAILED.equals(state) == (code != null))
                && (BalanceCheckRow.DONE.equals(state) == (outcome != null))
                && (outcome == null || OUTCOMES.contains(outcome))
                && ((level != null) == (outcome != null && !BalanceCheckRow.NO_LEVEL.equals(outcome)));
    }

    private static <T> Stream<T> owned(Map<?, T> rows) {
        UUID owner = OwnerContext.require();
        return rows.values().stream().filter(row -> owner.equals(ownerOf(row)));
    }

    private static UUID ownerOf(Object row) {
        return switch (row) {
            case BalanceCheckRow check -> check.ownerId();
            case BalanceCheckRecordRow record -> record.ownerId();
            case BalanceCheckValueRow value -> value.ownerId();
            default -> throw new IllegalArgumentException("row");
        };
    }

    /** The current owner, who must be the row's; a write outside a transaction is refused, as JPA refuses it. */
    private static void ownerFor(UUID rowOwner) {
        if (!OwnerContext.require().equals(rowOwner)) {
            throw new IllegalStateException("another owner's row");
        }
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("no transaction");
        }
    }
}
