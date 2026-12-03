package io.github.gmshield.limits.data;

import java.time.LocalDate;
import java.util.Collection;
import java.util.Map;
import java.util.UUID;

/**
 * {@code model_call_usage} (Story 2.4) and the monthly totals of its cost (Story 9.2). Writes join the caller's
 * transaction.
 */
public interface UsageStore {

    /** Writes the row unless one with its call id exists; whether it was written. */
    boolean insertOnce(UsageRow row);

    /** Adds the cost to the owner's and the installation's total of the month (its first day). */
    void addCost(UUID ownerId, LocalDate month, long costNanos);

    /** The cost of each of these owners in the month (Story 9.5); an owner without any is left out. */
    Map<UUID, Long> costs(Collection<UUID> ownerIds, LocalDate month);

    /** The installation's cost in the month (Story 9.5). */
    long installationCost(LocalDate month);

    /** Deletes every usage row of the owner (Story 8.7: its account is deleted); answers how many went. */
    int deleteOwner(UUID ownerId);

    /** Deletes the owner's totals (Story 9.2) and keeps the installation's; answers how many went. */
    int deleteTotals(UUID ownerId);
}
