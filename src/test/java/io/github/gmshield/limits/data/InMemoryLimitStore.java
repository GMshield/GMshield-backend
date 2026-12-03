package io.github.gmshield.limits.data;

import io.github.gmshield.shared.data.RollbackUndo;
import java.time.LocalDate;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * What the limits count, in memory, undone on rollback; the lock is nothing here (the races are integration tests).
 * Scanned into every unit context.
 */
@Component
@Primary
@Profile("unit")
public class InMemoryLimitStore implements LimitStore {

    /** An account's day. */
    public record AccountDay(UUID ownerId, LocalDate day) {
    }

    /** A version's counted pages. */
    public record CountedPages(UUID ownerId, LocalDate month, int pages) {
    }

    public final Map<AccountDay, Integer> questions = new ConcurrentHashMap<>();
    public final Map<UUID, CountedPages> pages = new ConcurrentHashMap<>();

    @Override
    public void lock(UUID ownerId) {
        // One request at a time in the unit tests.
    }

    @Override
    public int questions(UUID ownerId, LocalDate day) {
        return questions.getOrDefault(new AccountDay(ownerId, day), 0);
    }

    @Override
    public Map<UUID, Long> questions(Collection<UUID> ownerIds, LocalDate from, LocalDate before) {
        Map<UUID, Long> sums = new HashMap<>();
        questions.forEach((key, count) -> {
            if (ownerIds.contains(key.ownerId()) && !key.day().isBefore(from) && key.day().isBefore(before)) {
                sums.merge(key.ownerId(), (long) count, Long::sum);
            }
        });
        return sums;
    }

    @Override
    public void addQuestion(UUID ownerId, LocalDate day) {
        questions.merge(new AccountDay(ownerId, day), 1, Integer::sum);
        RollbackUndo.onRollback(() -> questions.merge(new AccountDay(ownerId, day), -1, Integer::sum));
    }

    @Override
    public long pages(UUID ownerId, LocalDate month) {
        return pages.values().stream().filter(row -> row.ownerId().equals(ownerId) && row.month().equals(month))
                .mapToLong(CountedPages::pages).sum();
    }

    @Override
    public boolean counted(UUID versionId) {
        return pages.containsKey(versionId);
    }

    @Override
    public void addPages(UUID versionId, UUID ownerId, LocalDate month, int count) {
        if (pages.putIfAbsent(versionId, new CountedPages(ownerId, month, count)) != null) {
            throw new IllegalStateException("unique key taken");
        }
        RollbackUndo.onRollback(() -> pages.remove(versionId));
    }

    @Override
    public int deleteOwner(UUID ownerId) {
        int before = pages.size() + questions.size();
        pages.values().removeIf(row -> row.ownerId().equals(ownerId));
        questions.keySet().removeIf(key -> key.ownerId().equals(ownerId));
        return before - pages.size() - questions.size();
    }
}
