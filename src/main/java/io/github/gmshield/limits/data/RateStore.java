package io.github.gmshield.limits.data;

import java.time.Duration;
import java.util.Optional;

/** The counters of the request rates (Story 9.4), shared by every backend process. */
public interface RateStore {

    /** Who a counter belongs to: the key's last part is the account's id, or the keyed hash of an address. */
    enum Kind { ACCOUNT, ADDRESS }

    /**
     * Counts one request of {@code subject}, allowed {@code perMinute} of them, in one atomic step. Empty when the
     * request is under the rate; otherwise nothing is counted, and the answer is how long to wait.
     */
    Optional<Duration> take(Kind kind, String subject, int perMinute);
}
