package io.github.gmshield.limits.data;

/** {@code model_call_usage} (Story 2.4). Writes join the caller's transaction. */
public interface UsageStore {

    /** Writes the row unless one with its call id exists; whether it was written. */
    boolean insertOnce(UsageRow row);

    /** Deletes every row of the owner (Story 8.7: its account is deleted); answers how many went. */
    int deleteOwner(java.util.UUID ownerId);
}
