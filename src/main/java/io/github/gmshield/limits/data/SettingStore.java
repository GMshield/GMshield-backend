package io.github.gmshield.limits.data;

import java.util.List;

/** The settings an administrator changed (Story 9.9), of which nothing is cached. */
public interface SettingStore {

    /** Every changed setting, in one reading. */
    List<SettingRow> all();

    /**
     * Stores the value as the version after {@code version} (0: the first), if the setting is still at that version;
     * whether it was.
     */
    boolean put(String name, Long value, long version);
}
