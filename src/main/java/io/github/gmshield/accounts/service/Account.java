package io.github.gmshield.accounts.service;

import java.util.UUID;

/**
 * An account as loaded, after its seal was checked, with its encrypted fields decrypted; a password account
 * (Story 8.1) has no Google id (null). Its
 * {@code toString} shows ids, tier and state only, never the username, the email address or the Google id.
 */
public record Account(UUID id, String tier, String state, boolean confirmed, String googleId, String email,
                      String username, int sealVersion) {

    public static final String TIER_ORDINARY = "ordinary";
    public static final String STATE_ACTIVE = "active";
    /** A password account whose address is not confirmed yet (Story 8.1): it cannot sign in. */
    public static final String STATE_UNCONFIRMED = "unconfirmed";
    /** An account an administrator blocked (Epic 9 sets it): it cannot sign in, and is told so (Story 8.2). */
    public static final String STATE_BLOCKED = "blocked";
    /** An account being deleted (Story 8.7 sets it): it cannot sign in, and a sign-in says nothing about it. */
    public static final String STATE_DELETING = "deleting";

    public boolean active() {
        return STATE_ACTIVE.equals(state);
    }

    @Override
    public String toString() {
        return "Account[id=" + id + ", tier=" + tier + ", state=" + state + ", confirmed=" + confirmed
                + ", sealVersion=" + sealVersion + "]";
    }
}
