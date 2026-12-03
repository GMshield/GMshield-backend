package io.github.gmshield.audit.data;

import java.util.List;
import java.util.UUID;

/** The table {@code audit_entry}: rows are appended and read, never changed or removed. */
public interface AuditStore {

    void append(AuditRow row);

    /**
     * The rows with this action and this account concerned (null: any), newest first (by time, then id), from
     * {@code offset}, at most {@code limit}.
     */
    List<AuditRow> page(String action, UUID accountId, int offset, int limit);

    /** How many rows have this action and this account concerned (null: any). */
    long count(String action, UUID accountId);
}
