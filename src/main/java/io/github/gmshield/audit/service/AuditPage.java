package io.github.gmshield.audit.service;

import java.util.List;

/** One page of the audit log, newest first, and how many entries match in all (Story 9.1). */
public record AuditPage(List<AuditEntry> entries, long total) {

    public AuditPage {
        entries = List.copyOf(entries);
    }
}
