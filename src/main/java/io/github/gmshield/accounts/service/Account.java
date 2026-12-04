package io.github.gmshield.accounts.service;

import io.github.gmshield.accounts.data.AccountRow;
import java.util.List;
import java.util.UUID;

/**
 * An account as loaded, after its seal was checked, with its encrypted fields decrypted; a password account
 * (Story 8.1) has no Google id (null) until Google reaches it (Story 8.2 part B), and {@code hasPassword} says whether
 * it has a password hash. {@code language} and {@code theme} (Story 8.4) are the interface language and theme the account
 * chose, null until chosen, and not sealed. {@code termsVersion} (Story 10.2) is the version of the terms it accepted,
 * not sealed. {@code firstRun} (Story 10.5) is the first-run guidance's state: {@value #FIRST_RUN_OPEN},
 * {@value #FIRST_RUN_SKIPPED} or {@value #FIRST_RUN_DONE}, a preference that is not sealed either. Its {@code toString}
 * shows ids, tier and state only, never the username, the email address or the Google id.
 */
public record Account(UUID id, String tier, String state, boolean confirmed, String googleId, String email,
                      String username, int sealVersion, boolean hasPassword, String language, String theme,
                      String termsVersion, String firstRun) {

    /** The first-run guidance is shown on the conversation screens (Story 10.5): a new account's state. */
    public static final String FIRST_RUN_OPEN = AccountRow.FIRST_RUN_OPEN;
    /** The guidance was skipped, or the sample library opened from it. */
    public static final String FIRST_RUN_SKIPPED = AccountRow.FIRST_RUN_SKIPPED;
    /** The user pressed "Fazer a primeira pergunta", or the account existed before Story 10.5. */
    public static final String FIRST_RUN_DONE = AccountRow.FIRST_RUN_DONE;
    /** Every first-run state, in the order the guidance goes through them. */
    public static final List<String> FIRST_RUN_STATES = List.of(FIRST_RUN_OPEN, FIRST_RUN_SKIPPED, FIRST_RUN_DONE);

    public static final String TIER_ORDINARY = "ordinary";
    /** On the allowlist (Story 9.1): an administrator. */
    public static final String TIER_ALLOWLISTED = "allowlisted";
    /**
     * The sample library's reserved account (Story 10.4): no Google id, no password and never an administrator; no
     * sign-in, recovery, sign-up or Google link reaches it, no list or mailing names it, and it is never blocked or
     * deleted. Setup alone creates it.
     */
    public static final String TIER_RESERVED = "reserved";
    public static final String STATE_ACTIVE = "active";
    /** A password account whose address is not confirmed yet (Story 8.1): it cannot sign in. */
    public static final String STATE_UNCONFIRMED = "unconfirmed";
    /** An account an administrator blocked (Epic 9 sets it): it cannot sign in, and is told so (Story 8.2). */
    public static final String STATE_BLOCKED = "blocked";
    /** An account being deleted (Story 8.7 sets it): it cannot sign in, and a sign-in says nothing about it. */
    public static final String STATE_DELETING = "deleting";

    /** An account with its preferences and terms, its first run {@value #FIRST_RUN_DONE}. */
    public Account(UUID id, String tier, String state, boolean confirmed, String googleId, String email, String username,
                   int sealVersion, boolean hasPassword, String language, String theme, String termsVersion) {
        this(id, tier, state, confirmed, googleId, email, username, sealVersion, hasPassword, language, theme, termsVersion,
                FIRST_RUN_DONE);
    }

    /** An account without a chosen language or theme, or its terms. */
    public Account(UUID id, String tier, String state, boolean confirmed, String googleId, String email, String username,
                   int sealVersion, boolean hasPassword) {
        this(id, tier, state, confirmed, googleId, email, username, sealVersion, hasPassword, null, null, null);
    }

    /** An account that has a password exactly when it has no Google id (any account before Story 8.2 part B). */
    public Account(UUID id, String tier, String state, boolean confirmed, String googleId, String email, String username,
                   int sealVersion) {
        this(id, tier, state, confirmed, googleId, email, username, sealVersion, googleId == null);
    }

    /** Whether the account administers the installation: on the allowlist and active (Story 9.1). */
    public boolean administrator() {
        return TIER_ALLOWLISTED.equals(tier) && active();
    }

    /** Whether it is the sample library's reserved account (Story 10.4). */
    public boolean reserved() {
        return TIER_RESERVED.equals(tier);
    }

    public boolean active() {
        return STATE_ACTIVE.equals(state);
    }

    /** Whether it accepted the current terms of use and privacy notice (Story 10.2). */
    public boolean termsAccepted() {
        return SignIn.TERMS_VERSION.equals(termsVersion);
    }

    @Override
    public String toString() {
        return "Account[id=" + id + ", tier=" + tier + ", state=" + state + ", confirmed=" + confirmed
                + ", sealVersion=" + sealVersion + "]";
    }
}
