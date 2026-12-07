package io.github.gmshield.accounts.data;

import io.github.gmshield.shared.data.RollbackUndo;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * {@code incident_notice} in memory (Story 10.3), with the one-shown rule of the table and undone on rollback. Scanned
 * into every unit context.
 */
@Component
@Primary
@Profile("unit")
public class InMemoryIncidentNoticeStore implements IncidentNoticeStore {

    public final Map<UUID, IncidentNoticeRow> rows = new ConcurrentHashMap<>();

    @Override
    public synchronized Optional<IncidentNoticeRow> shown() {
        return rows.values().stream().filter(IncidentNoticeRow::shown).findFirst();
    }

    @Override
    public synchronized Optional<IncidentNoticeRow> latest() {
        return rows.values().stream().max(Comparator.comparing(IncidentNoticeRow::publishedAt)
                .thenComparing(IncidentNoticeRow::id));
    }

    @Override
    public synchronized Optional<IncidentNoticeRow> lock(UUID id) {
        return Optional.ofNullable(rows.get(id));
    }

    @Override
    public synchronized boolean insert(IncidentNoticeRow row) {
        if (rows.containsKey(row.id()) || (row.shown() && shown().isPresent())) {
            return false;
        }
        rows.put(row.id(), row);
        RollbackUndo.onRollback(() -> rows.remove(row.id()));
        return true;
    }

    @Override
    public synchronized void update(IncidentNoticeRow row) {
        IncidentNoticeRow before = rows.get(row.id());
        if (before == null) {
            return;
        }
        rows.put(row.id(), row);
        RollbackUndo.onRollback(() -> rows.put(row.id(), before));
    }

    @Override
    public synchronized List<UUID> sending() {
        return rows.values().stream().filter(row -> row.shown() && IncidentNoticeRow.MAIL_SENDING.equals(row.mailState()))
                .map(IncidentNoticeRow::id).toList();
    }
}
