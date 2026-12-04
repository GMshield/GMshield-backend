package io.github.gmshield.accounts.data;

import java.time.Instant;
import java.util.Arrays;
import java.util.Objects;
import java.util.UUID;

/**
 * One row of {@code account} as stored: the Google id, the email address and the username are vault
 * ciphertexts, each beside its fingerprint. A password account (Story 8.1) has no Google id (both null) and
 * a password hash; a Google account has no password hash (null). Equality compares the bytes; {@code toString}
 * shows ids, tier, state and lengths only, never a stored value. {@code language} and {@code theme} (Story 8.4) are the
 * account's chosen interface language and theme, null until chosen; they are not sealed. {@code firstRun} (Story 10.5)
 * is the first-run guidance's state ({@value #FIRST_RUN_OPEN}, {@value #FIRST_RUN_SKIPPED} or {@value #FIRST_RUN_DONE}),
 * a preference that is not sealed either.
 */
public record AccountRow(
        UUID id, String tier, String state, boolean confirmed,
        byte[] googleId, byte[] googleIdFingerprint,
        byte[] email, byte[] emailFingerprint,
        byte[] username, byte[] usernameFingerprint, String passwordHash,
        String termsVersion, Instant termsAcceptedAt, int sealVersion, byte[] seal, String language, String theme,
        String firstRun) {

    /** The first-run guidance is shown (Story 10.5): a new account's state. */
    public static final String FIRST_RUN_OPEN = "open";
    /** The guidance was skipped, or the sample library opened from it. */
    public static final String FIRST_RUN_SKIPPED = "skipped";
    /** The user pressed "Fazer a primeira pergunta", or the account existed before Story 10.5 (V72's default). */
    public static final String FIRST_RUN_DONE = "done";

    /** A row without a first-run state: {@value #FIRST_RUN_DONE}, as V72 stores for one written without it. */
    public AccountRow(UUID id, String tier, String state, boolean confirmed, byte[] googleId, byte[] googleIdFingerprint,
                      byte[] email, byte[] emailFingerprint, byte[] username, byte[] usernameFingerprint,
                      String passwordHash, String termsVersion, Instant termsAcceptedAt, int sealVersion, byte[] seal,
                      String language, String theme) {
        this(id, tier, state, confirmed, googleId, googleIdFingerprint, email, emailFingerprint, username,
                usernameFingerprint, passwordHash, termsVersion, termsAcceptedAt, sealVersion, seal, language, theme,
                FIRST_RUN_DONE);
    }

    /** A row without a chosen language or theme, its first run {@value #FIRST_RUN_DONE}. */
    public AccountRow(UUID id, String tier, String state, boolean confirmed, byte[] googleId, byte[] googleIdFingerprint,
                      byte[] email, byte[] emailFingerprint, byte[] username, byte[] usernameFingerprint,
                      String passwordHash, String termsVersion, Instant termsAcceptedAt, int sealVersion, byte[] seal) {
        this(id, tier, state, confirmed, googleId, googleIdFingerprint, email, emailFingerprint, username,
                usernameFingerprint, passwordHash, termsVersion, termsAcceptedAt, sealVersion, seal, null, null);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof AccountRow that
                && Objects.equals(id, that.id) && Objects.equals(tier, that.tier) && Objects.equals(state, that.state)
                && confirmed == that.confirmed
                && Arrays.equals(googleId, that.googleId) && Arrays.equals(googleIdFingerprint, that.googleIdFingerprint)
                && Arrays.equals(email, that.email) && Arrays.equals(emailFingerprint, that.emailFingerprint)
                && Arrays.equals(username, that.username) && Arrays.equals(usernameFingerprint, that.usernameFingerprint)
                && Objects.equals(passwordHash, that.passwordHash)
                && Objects.equals(termsVersion, that.termsVersion) && Objects.equals(termsAcceptedAt, that.termsAcceptedAt)
                && sealVersion == that.sealVersion && Arrays.equals(seal, that.seal)
                && Objects.equals(language, that.language) && Objects.equals(theme, that.theme)
                && Objects.equals(firstRun, that.firstRun);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, tier, state, confirmed, Arrays.hashCode(googleId), Arrays.hashCode(googleIdFingerprint),
                Arrays.hashCode(email), Arrays.hashCode(emailFingerprint), Arrays.hashCode(username),
                Arrays.hashCode(usernameFingerprint), passwordHash, termsVersion, termsAcceptedAt, sealVersion, Arrays.hashCode(seal),
                language, theme, firstRun);
    }

    @Override
    public String toString() {
        return "AccountRow[id=" + id + ", tier=" + tier + ", state=" + state + ", confirmed=" + confirmed
                + ", sealVersion=" + sealVersion + ", googleId=" + length(googleId) + " bytes, email=" + length(email)
                + " bytes, username=" + length(username) + " bytes, password=" + (passwordHash != null) + ", language="
                + language + ", theme=" + theme + ", firstRun=" + firstRun + "]";
    }

    /** A copy with another email address, its fingerprint, seal version and seal. */
    public AccountRow withEmail(byte[] newEmail, byte[] newEmailFingerprint, int newSealVersion, byte[] newSeal) {
        return new AccountRow(id, tier, state, confirmed, googleId, googleIdFingerprint, newEmail, newEmailFingerprint,
                username, usernameFingerprint, passwordHash, termsVersion, termsAcceptedAt, newSealVersion, newSeal,
                language, theme, firstRun);
    }

    /** A copy with another username, its fingerprint, password hash, accepted terms, seal version and seal. */
    public AccountRow withCredentials(byte[] newUsername, byte[] newUsernameFingerprint, String newPasswordHash,
                                      String newTermsVersion, Instant newTermsAcceptedAt, int newSealVersion,
                                      byte[] newSeal) {
        return new AccountRow(id, tier, state, confirmed, googleId, googleIdFingerprint, email, emailFingerprint,
                newUsername, newUsernameFingerprint, newPasswordHash, newTermsVersion, newTermsAcceptedAt, newSealVersion,
                newSeal, language, theme, firstRun);
    }

    /** A copy with another state, confirmed flag, seal version and seal. */
    public AccountRow withState(String newState, boolean newConfirmed, int newSealVersion, byte[] newSeal) {
        return new AccountRow(id, tier, newState, newConfirmed, googleId, googleIdFingerprint, email, emailFingerprint,
                username, usernameFingerprint, passwordHash, termsVersion, termsAcceptedAt, newSealVersion, newSeal,
                language, theme, firstRun);
    }

    /** A copy with another tier, seal version and seal (Story 9.1). */
    public AccountRow withTier(String newTier, int newSealVersion, byte[] newSeal) {
        return new AccountRow(id, newTier, state, confirmed, googleId, googleIdFingerprint, email, emailFingerprint,
                username, usernameFingerprint, passwordHash, termsVersion, termsAcceptedAt, newSealVersion, newSeal,
                language, theme, firstRun);
    }

    /** A copy with another password hash, state, confirmed flag, seal version and seal (Story 8.3: a recovery). */
    public AccountRow withPassword(String newPasswordHash, String newState, boolean newConfirmed, int newSealVersion,
                                   byte[] newSeal) {
        return new AccountRow(id, tier, newState, newConfirmed, googleId, googleIdFingerprint, email, emailFingerprint,
                username, usernameFingerprint, newPasswordHash, termsVersion, termsAcceptedAt, newSealVersion, newSeal,
                language, theme, firstRun);
    }

    /**
     * A copy with a Google id and its fingerprint, another state, confirmed flag, password hash, seal version and seal
     * (Story 8.2 part B).
     */
    public AccountRow withGoogle(byte[] newGoogleId, byte[] newGoogleIdFingerprint, String newState, boolean newConfirmed,
                                 String newPasswordHash, int newSealVersion, byte[] newSeal) {
        return new AccountRow(id, tier, newState, newConfirmed, newGoogleId, newGoogleIdFingerprint, email, emailFingerprint,
                username, usernameFingerprint, newPasswordHash, termsVersion, termsAcceptedAt, newSealVersion, newSeal,
                language, theme, firstRun);
    }

    /**
     * A copy being deleted (Story 8.7): state {@code deleting}, and the Google-id (when it has one), username and email
     * fingerprints replaced by {@code freed}, at another seal version and seal.
     */
    public AccountRow deleting(String deletingState, byte[] freed, int newSealVersion, byte[] newSeal) {
        return new AccountRow(id, tier, deletingState, confirmed, googleId, googleIdFingerprint == null ? null : freed,
                email, freed, username, freed, passwordHash, termsVersion, termsAcceptedAt, newSealVersion, newSeal,
                language, theme, firstRun);
    }

    /** A copy with another language and theme (Story 8.4): not sealed, so the seal and its version stay. */
    public AccountRow withPreferences(String newLanguage, String newTheme) {
        return new AccountRow(id, tier, state, confirmed, googleId, googleIdFingerprint, email, emailFingerprint,
                username, usernameFingerprint, passwordHash, termsVersion, termsAcceptedAt, sealVersion, seal, newLanguage,
                newTheme, firstRun);
    }

    /** A copy with another first-run state (Story 10.5): not sealed, so the seal and its version stay. */
    public AccountRow withFirstRun(String newFirstRun) {
        return new AccountRow(id, tier, state, confirmed, googleId, googleIdFingerprint, email, emailFingerprint,
                username, usernameFingerprint, passwordHash, termsVersion, termsAcceptedAt, sealVersion, seal, language,
                theme, newFirstRun);
    }

    /** A copy with other accepted terms (Story 10.2): not sealed, so the seal and its version stay. */
    public AccountRow withTerms(String newTermsVersion, Instant newTermsAcceptedAt) {
        return new AccountRow(id, tier, state, confirmed, googleId, googleIdFingerprint, email, emailFingerprint,
                username, usernameFingerprint, passwordHash, newTermsVersion, newTermsAcceptedAt, sealVersion, seal,
                language, theme, firstRun);
    }

    private static int length(byte[] bytes) {
        return bytes == null ? 0 : bytes.length;
    }
}
