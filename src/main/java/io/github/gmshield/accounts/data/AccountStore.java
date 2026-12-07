package io.github.gmshield.accounts.data;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** The table {@code account}. Lookups are exact, by id or by fingerprint: there is no text search. */
public interface AccountStore {

    /**
     * What an insert met: the row was stored, its username was taken, its id or Google id exists already, or (a
     * password account, Story 8.1) another password account has its email address.
     */
    enum Insert { INSERTED, USERNAME_TAKEN, IDENTITY_EXISTS, EMAIL_TAKEN }

    /** What a compare-and-set of the credentials met: done, the username held by another row, or a stale seal version. */
    enum Update { UPDATED, USERNAME_TAKEN, STALE }

    /** What a compare-and-set of the Google id met (Story 8.2): done, a stale seal version, or the Google id held by a row. */
    enum GoogleUpdate { UPDATED, STALE, GOOGLE_ID_TAKEN }

    /**
     * Stores a new row unless a unique key (id, Google id, username fingerprint, a password account's email
     * fingerprint) is taken; never throws for that.
     */
    Insert insert(AccountRow row);

    Optional<AccountRow> findById(UUID id);

    Optional<AccountRow> findByGoogleIdFingerprint(byte[] fingerprint);

    /** The rows with this email fingerprint: at most one password account, and any Google accounts. */
    List<AccountRow> findByEmailFingerprint(byte[] fingerprint);

    /** The row with this username fingerprint (unique), if one exists (Story 8.2). */
    Optional<AccountRow> findByUsernameFingerprint(byte[] usernameFingerprint);

    /** Whether an account has this username fingerprint. */
    boolean usernameTaken(byte[] usernameFingerprint);

    /**
     * Replaces the state, the confirmed flag and the seal of the row whose seal version is still
     * {@code expectedSealVersion}. False when another change came first.
     */
    boolean updateState(AccountRow row, int expectedSealVersion);

    /**
     * Replaces the username, its fingerprint, the password hash, the accepted terms and the seal of the row whose seal
     * version is still {@code expectedSealVersion} (Story 8.1). {@code USERNAME_TAKEN} when another row holds the username fingerprint:
     * on PostgreSQL a unique violation met at the same time leaves the transaction failed, so the caller ends it.
     */
    Update updateCredentials(AccountRow row, int expectedSealVersion);

    /**
     * Replaces the password hash, the state, the confirmed flag and the seal of the row whose seal version is still
     * {@code expectedSealVersion} (Story 8.3: a recovery). False when another change came first.
     */
    boolean updatePassword(AccountRow row, int expectedSealVersion);

    /**
     * Replaces the email address, its fingerprint and the seal of the row whose seal version is still
     * {@code expectedSealVersion}. False when another change came first, or (an account without a Google id, Story 8.4
     * part B) when another password account holds the address's fingerprint: on PostgreSQL that unique violation leaves
     * the transaction failed, so the caller ends it.
     */
    boolean updateEmail(AccountRow row, int expectedSealVersion);

    /**
     * Replaces the Google id, its fingerprint, the state, the confirmed flag, the password hash and the seal of the row
     * whose seal version is still {@code expectedSealVersion} (Story 8.2 part B: Google reaches a password account).
     * {@code GOOGLE_ID_TAKEN} when another row holds the Google id fingerprint: on PostgreSQL a unique violation met at
     * the same time leaves the transaction failed, so the caller ends it.
     */
    GoogleUpdate updateGoogle(AccountRow row, int expectedSealVersion);

    /**
     * Replaces the language, the theme and the first-run state of the row {@code id} (Stories 8.4 and 10.5), by id only:
     * they are not sealed, so no seal version is compared or raised. A null keeps the stored value, so two changes at
     * once (one of each) both land. False when the row is gone.
     */
    boolean updatePreferences(UUID id, String language, String theme, String firstRun);

    /** {@link #updatePreferences(UUID, String, String, String)} that keeps the first-run state. */
    default boolean updatePreferences(UUID id, String language, String theme) {
        return updatePreferences(id, language, theme, null);
    }

    /**
     * Records the accepted terms and when, by id only: they are not sealed. False when the row has this version already,
     * whose time stays, or is gone.
     */
    boolean updateTerms(UUID id, String termsVersion, Instant acceptedAt);

    /**
     * Replaces the state, the Google-id, username and email fingerprints, the seal version and the seal of the row whose
     * seal version is still {@code expectedSealVersion} (Story 8.7: the account becomes {@code deleting}, its names
     * free). False when another change came first.
     */
    boolean updateDeleting(AccountRow row, int expectedSealVersion);

    /** The rows with these ids; an id without a row is left out (Story 9.1). */
    List<AccountRow> findByIds(Collection<UUID> ids);

    /** The rows whose tier column says this, as stored: the caller checks each seal (Story 9.1). */
    List<AccountRow> findByTier(String tier);

    /**
     * Holds back every other caller of this method until the transaction ends (Story 9.1), so that of two grants of the
     * first administrator the second sees the first one's.
     */
    void lockTiers();

    /**
     * Replaces the tier and the seal of the row whose seal version is still {@code expectedSealVersion} (Story 9.1).
     * False when another change came first.
     */
    boolean updateTier(AccountRow row, int expectedSealVersion);

    /**
     * Every account, newest first by creation then id (Story 9.5), with this id, tier and state as stored (null: any);
     * the caller checks each seal.
     */
    List<ListedAccountRow> page(UUID id, String tier, String state, int offset, int limit);

    /** How many accounts {@link #page} has in all. */
    long count(UUID id, String tier, String state);

    /** The highest account id now (Story 10.3: ids are UUID version 7 and sort by creation); empty without accounts. */
    Optional<UUID> highestId();

    /**
     * How many confirmed accounts, {@code active} or {@code blocked} as stored, have an id up to {@code upTo} (Story 10.3:
     * the recipients of an incident notice); the caller checks each seal when it mails.
     */
    long countRecipients(UUID upTo);

    /**
     * The confirmed accounts, {@code active} or {@code blocked} as stored, with an id after {@code after} (null: from the
     * first) and up to {@code upTo}, by id, at most {@code limit} (Story 10.3); the caller checks each seal.
     */
    List<AccountRow> recipientsAfter(UUID after, UUID upTo, int limit);

    /** Deletes the row {@code id} (Story 8.7: the end of its deletion; its confirmation link goes with it). */
    boolean delete(UUID id);
}
