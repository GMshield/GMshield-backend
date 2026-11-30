package io.github.gmshield.accounts.data;

import java.time.Instant;
import java.util.Arrays;
import java.util.Objects;
import java.util.UUID;

/**
 * One row of {@code account} as stored: the Google id, the email address and the username are vault
 * ciphertexts, each beside its fingerprint. A password account (Story 8.1) has no Google id (both null) and
 * a password hash; a Google account has no password hash (null). Equality compares the bytes; {@code toString}
 * shows ids, tier, state and lengths only, never a stored value.
 */
public record AccountRow(
        UUID id, String tier, String state, boolean confirmed,
        byte[] googleId, byte[] googleIdFingerprint,
        byte[] email, byte[] emailFingerprint,
        byte[] username, byte[] usernameFingerprint, String passwordHash,
        String termsVersion, Instant termsAcceptedAt, int sealVersion, byte[] seal) {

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
                && sealVersion == that.sealVersion && Arrays.equals(seal, that.seal);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, tier, state, confirmed, Arrays.hashCode(googleId), Arrays.hashCode(googleIdFingerprint),
                Arrays.hashCode(email), Arrays.hashCode(emailFingerprint), Arrays.hashCode(username),
                Arrays.hashCode(usernameFingerprint), passwordHash, termsVersion, termsAcceptedAt, sealVersion, Arrays.hashCode(seal));
    }

    @Override
    public String toString() {
        return "AccountRow[id=" + id + ", tier=" + tier + ", state=" + state + ", confirmed=" + confirmed
                + ", sealVersion=" + sealVersion + ", googleId=" + length(googleId) + " bytes, email=" + length(email)
                + " bytes, username=" + length(username) + " bytes, password=" + (passwordHash != null) + "]";
    }

    /** A copy with another email address, its fingerprint, seal version and seal. */
    public AccountRow withEmail(byte[] newEmail, byte[] newEmailFingerprint, int newSealVersion, byte[] newSeal) {
        return new AccountRow(id, tier, state, confirmed, googleId, googleIdFingerprint, newEmail, newEmailFingerprint,
                username, usernameFingerprint, passwordHash, termsVersion, termsAcceptedAt, newSealVersion, newSeal);
    }

    /** A copy with another username, its fingerprint, password hash, seal version and seal. */
    public AccountRow withCredentials(byte[] newUsername, byte[] newUsernameFingerprint, String newPasswordHash,
                                      int newSealVersion, byte[] newSeal) {
        return new AccountRow(id, tier, state, confirmed, googleId, googleIdFingerprint, email, emailFingerprint,
                newUsername, newUsernameFingerprint, newPasswordHash, termsVersion, termsAcceptedAt, newSealVersion,
                newSeal);
    }

    /** A copy with another state, confirmed flag, seal version and seal. */
    public AccountRow withState(String newState, boolean newConfirmed, int newSealVersion, byte[] newSeal) {
        return new AccountRow(id, tier, newState, newConfirmed, googleId, googleIdFingerprint, email, emailFingerprint,
                username, usernameFingerprint, passwordHash, termsVersion, termsAcceptedAt, newSealVersion, newSeal);
    }

    /** A copy with another password hash, state, confirmed flag, seal version and seal (Story 8.3: a recovery). */
    public AccountRow withPassword(String newPasswordHash, String newState, boolean newConfirmed, int newSealVersion,
                                   byte[] newSeal) {
        return new AccountRow(id, tier, newState, newConfirmed, googleId, googleIdFingerprint, email, emailFingerprint,
                username, usernameFingerprint, newPasswordHash, termsVersion, termsAcceptedAt, newSealVersion, newSeal);
    }

    /**
     * A copy with a Google id and its fingerprint, another state, confirmed flag, password hash, seal version and seal
     * (Story 8.2 part B).
     */
    public AccountRow withGoogle(byte[] newGoogleId, byte[] newGoogleIdFingerprint, String newState, boolean newConfirmed,
                                 String newPasswordHash, int newSealVersion, byte[] newSeal) {
        return new AccountRow(id, tier, newState, newConfirmed, newGoogleId, newGoogleIdFingerprint, email, emailFingerprint,
                username, usernameFingerprint, newPasswordHash, termsVersion, termsAcceptedAt, newSealVersion, newSeal);
    }

    private static int length(byte[] bytes) {
        return bytes == null ? 0 : bytes.length;
    }
}
