package io.github.gmshield.limits.data;

import io.github.gmshield.shared.data.RollbackUndo;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** {@code setting} in memory, undone on rollback; it can be told to fail. Scanned into every unit context. */
@Component
@Primary
@Profile("unit")
public class InMemorySettingStore implements SettingStore {

    public final Map<String, SettingRow> rows = new ConcurrentHashMap<>();
    /** When true, every reading fails the way a lost database connection would. */
    public volatile boolean failing;
    /** How many times the settings were read. */
    public volatile int readings;

    @Override
    public List<SettingRow> all() {
        readings++;
        if (failing) {
            throw new IllegalStateException("the settings are unavailable");
        }
        return List.copyOf(rows.values());
    }

    @Override
    public boolean put(String name, Long value, long version) {
        SettingRow before = rows.get(name);
        if ((before == null ? 0 : before.version()) != version) {
            return false;
        }
        rows.put(name, new SettingRow(name, value, version + 1));
        RollbackUndo.onRollback(() -> {
            if (before == null) {
                rows.remove(name);
            } else {
                rows.put(name, before);
            }
        });
        return true;
    }

    /** Stores a value as a first change would. */
    public void set(String name, Long value) {
        rows.put(name, new SettingRow(name, value, 1));
    }
}
