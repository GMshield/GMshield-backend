package io.github.gmshield.limits.data;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** The counted events of each account (Story 9.8), shared by every backend process. */
public interface AbuseEventStore {

    /** What is counted, each kind on its own. */
    enum Kind { LIMIT, UPLOAD, RATE }

    /** When an event happened and, for {@link Kind#LIMIT}, which limit refused it (else null). */
    record Event(Instant at, String limit) {
    }

    /** Whether the event was new, how many are in the window now, and the last of them, oldest first. */
    record Count(boolean added, long total, List<Event> last) {

        public Count {
            last = List.copyOf(last);
        }
    }

    /** Whether the subject is counted already. */
    boolean counted(Kind kind, UUID accountId, String subject);

    /**
     * Counts an event of {@code subject} (a file, a minute) at {@code now}, unless one of the same subject is in the
     * window already, in one atomic step; events older than {@code window} are forgotten.
     */
    Count count(Kind kind, UUID accountId, String subject, String limit, Instant now, Duration window, int last);

    /** Forgets every event of the account. */
    void clear(UUID accountId);
}
