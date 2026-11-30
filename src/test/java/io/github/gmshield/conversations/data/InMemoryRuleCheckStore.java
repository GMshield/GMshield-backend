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
 * {@code rule_check} and {@code rule_check_conflict} in memory (Story 7.5 part A), for tests that run without
 * PostgreSQL. Like Hibernate's {@code @TenantId}, it sees the rows of the {@link OwnerContext}'s owner only; like the
 * tables, a (check, number) and a (check, record) are unique and a failed check has a code. A write undoes itself when
 * its transaction rolls back.
 */
public class InMemoryRuleCheckStore implements RuleCheckStore {

    private static final Set<String> STATES = Set.of(RuleCheckRow.PENDING, RuleCheckRow.DONE, RuleCheckRow.FAILED);

    public final Map<UUID, RuleCheckRow> checks = new ConcurrentHashMap<>();
    public final Map<String, RuleCheckConflictRow> conflicts = new ConcurrentHashMap<>();

    @Override
    public synchronized void insertCheck(RuleCheckRow row) {
        ownerFor(row.ownerId());
        if (!checked(row.state(), row.code()) || (row.artifactId() == null) != (row.artifactVersion() == null)
                || checks.values().stream().anyMatch(other ->
                other.ownerId().equals(row.ownerId()) && other.jobId().equals(row.jobId()))
                || checks.putIfAbsent(row.id(), row) != null) {
            throw new IllegalStateException("key or check refused");
        }
        RollbackUndo.onRollback(() -> checks.remove(row.id()));
    }

    @Override
    public Optional<RuleCheckRow> checkById(UUID id) {
        return owned(checks).filter(row -> row.id().equals(id)).findFirst();
    }

    @Override
    public synchronized boolean link(UUID id, UUID campaignId, UUID artifactId, int version) {
        Optional<RuleCheckRow> found = owned(checks).filter(row -> row.id().equals(id) && row.unlinked()
                && row.campaignId().equals(campaignId)).findFirst();
        found.ifPresent(before -> {
            ownerFor(before.ownerId());
            checks.put(id, before.linked(artifactId, version));
            RollbackUndo.onRollback(() -> checks.put(id, before));
        });
        return found.isPresent();
    }

    @Override
    public Optional<RuleCheckRow> checkOfJob(UUID jobId) {
        return owned(checks).filter(row -> row.jobId().equals(jobId)).findFirst();
    }

    @Override
    public List<RuleCheckRow> checksOf(UUID artifactId) {
        return owned(checks).filter(row -> artifactId.equals(row.artifactId()))
                .sorted(Comparator.comparing(RuleCheckRow::createdAt).thenComparing(RuleCheckRow::id).reversed())
                .toList();
    }

    @Override
    public List<RuleCheckRow> checksOfArtifacts(Collection<UUID> artifactIds) {
        return owned(checks).filter(row -> row.artifactId() != null && artifactIds.contains(row.artifactId()))
                .toList();
    }

    @Override
    public List<RuleCheckRow> checksOfCampaigns(Collection<UUID> campaignIds) {
        return owned(checks).filter(row -> campaignIds.contains(row.campaignId())).toList();
    }

    @Override
    public synchronized boolean endCheck(UUID id, String state, String code) {
        Optional<RuleCheckRow> found = owned(checks).filter(row -> row.id().equals(id)).findFirst();
        found.ifPresent(before -> {
            ownerFor(before.ownerId());
            if (!checked(state, code)) {
                throw new IllegalStateException("check refused");
            }
            checks.put(id, before.ended(state, code));
            RollbackUndo.onRollback(() -> checks.put(id, before));
        });
        return found.isPresent();
    }

    @Override
    public synchronized void insertConflicts(List<RuleCheckConflictRow> rows) {
        for (RuleCheckConflictRow row : rows) {
            ownerFor(row.ownerId());
            RuleCheckRow check = checks.get(row.checkId());
            boolean repeated = conflicts.values().stream().anyMatch(other -> other.checkId().equals(row.checkId())
                    && other.recordId().equals(row.recordId()));
            String key = row.checkId() + ":" + row.number();
            if (check == null || !check.ownerId().equals(row.ownerId()) || repeated
                    || conflicts.putIfAbsent(key, row) != null) {
                throw new IllegalStateException("key, reference or check refused");
            }
            RollbackUndo.onRollback(() -> conflicts.remove(key));
        }
    }

    @Override
    public List<RuleCheckConflictRow> conflicts(UUID checkId) {
        return owned(conflicts).filter(row -> row.checkId().equals(checkId))
                .sorted(Comparator.comparingInt(RuleCheckConflictRow::number)).toList();
    }

    @Override
    public synchronized boolean deleteCheck(UUID id) {
        Optional<RuleCheckRow> found = owned(checks).filter(row -> row.id().equals(id)).findFirst();
        found.ifPresent(check -> {
            ownerFor(check.ownerId());
            for (RuleCheckConflictRow row : conflicts(id)) {
                String key = row.checkId() + ":" + row.number();
                conflicts.remove(key);
                RollbackUndo.onRollback(() -> conflicts.put(key, row));
            }
            checks.remove(id);
            RollbackUndo.onRollback(() -> checks.put(id, check));
        });
        return found.isPresent();
    }

    /** Every owner's check run by this job (tests). */
    public Optional<RuleCheckRow> anyCheckOfJob(UUID jobId) {
        return checks.values().stream().filter(row -> row.jobId().equals(jobId)).findFirst();
    }

    /** Every owner's checks of this artifact, newest first (tests). */
    public List<RuleCheckRow> anyChecksOf(UUID artifactId) {
        return checks.values().stream().filter(row -> artifactId.equals(row.artifactId()))
                .sorted(Comparator.comparing(RuleCheckRow::createdAt).thenComparing(RuleCheckRow::id).reversed())
                .toList();
    }

    private static boolean checked(String state, String code) {
        return STATES.contains(state) && (RuleCheckRow.FAILED.equals(state) == (code != null));
    }

    private static <T> Stream<T> owned(Map<?, T> rows) {
        UUID owner = OwnerContext.require();
        return rows.values().stream().filter(row -> owner.equals(ownerOf(row)));
    }

    private static UUID ownerOf(Object row) {
        return switch (row) {
            case RuleCheckRow check -> check.ownerId();
            case RuleCheckConflictRow conflict -> conflict.ownerId();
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
