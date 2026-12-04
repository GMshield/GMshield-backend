package io.github.gmshield.accounts.service;

import io.github.gmshield.accounts.data.AccountRow;
import io.github.gmshield.accounts.data.AccountStore;
import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.vault.service.Binding;
import io.github.gmshield.vault.service.IntegrityException;
import io.github.gmshield.vault.service.Vault;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Creates, loads and changes accounts (AD-19, AD-20). The username, the email address and the Google id
 * are encrypted for the account itself ({@code Binding("account", field, id, id)}), each beside a
 * fingerprint. The seal covers the id, tier, state, the Google-id, username and email fingerprints, the
 * confirmed flag and the seal version, and is checked on every load: a mismatch is
 * {@code integrity.failed} and grants nothing. A password account (Story 8.1) has no Google id, sealed as an
 * empty fingerprint, and its password hash is appended to the sealed values; a Google account has none, so its
 * seal is the one it always had.
 */
@Service
public class Accounts {

    static final String ENTITY = "account";
    static final String FIELD_GOOGLE_ID = "google_id";
    static final String FIELD_EMAIL = "email";
    static final String FIELD_USERNAME = "username";
    /** The new address an email-change link carries (Story 8.4 part B), bound to the account under its own field. */
    static final String FIELD_EMAIL_CHANGE = "email_change";
    private static final Logger log = LoggerFactory.getLogger(Accounts.class);

    private final AccountStore store;
    private final Vault vault;
    /**
     * The hash an unknown login is checked against (Story 8.2), made once at start from a random password, so a login
     * without a password account costs one Argon2 verify like any other.
     */
    private final String dummyHash;

    Accounts(AccountStore store, Vault vault) {
        this.store = store;
        this.vault = vault;
        this.dummyHash = vault.hashPassword(Tokens.newToken());
    }

    /** The account of a Google identity, if one exists; its seal checked. */
    public Optional<Account> byGoogleId(String googleId) {
        return store.findByGoogleIdFingerprint(googleIdFingerprint(googleId)).map(this::open);
    }

    /** The accounts with this email address, whatever its case, each with its seal checked. */
    public List<Account> byEmail(String email) {
        return store.findByEmailFingerprint(emailFingerprint(email)).stream().map(this::open).toList();
    }

    /** The account with this username, whatever its case, if one exists; its seal checked (Story 8.2). */
    public Optional<Account> byUsername(String username) {
        return store.findByUsernameFingerprint(usernameFingerprint(username)).map(this::open);
    }

    /**
     * The password account a login names, when {@code password} is the one its hash was made from (Story 8.2), its seal
     * checked; in any state, which the caller judges. The login is stripped; one with "@" is an address, compared
     * without case; any other is a username, compared without case. Only an account with a password hash can match.
     * Exactly one Argon2 verify runs whatever the login, before the seal is checked or anything decrypted: a login that
     * names no password account is checked against a fixed dummy hash, so its answer takes as long as a wrong password's,
     * and a wrong password never reaches the seal. Empty for an unknown login or a wrong password.
     */
    Optional<Account> withPassword(String login, String password) {
        Optional<AccountRow> found = passwordRow(login.strip());
        if (found.isEmpty()) {
            vault.passwordMatches(password, dummyHash);
            return Optional.empty();
        }
        if (!vault.passwordMatches(password, found.get().passwordHash())) {
            return Optional.empty();
        }
        return Optional.of(open(found.get()));
    }

    /** The row with a password hash a stripped login names: an address when it holds "@", else a username. */
    private Optional<AccountRow> passwordRow(String stripped) {
        return stripped.indexOf('@') >= 0
                ? store.findByEmailFingerprint(emailFingerprint(stripped)).stream()
                        .filter(row -> row.passwordHash() != null).findFirst()
                : store.findByUsernameFingerprint(usernameFingerprint(stripped)).filter(row -> row.passwordHash() != null);
    }

    /**
     * The password account at an address Google verified (Story 8.2 part B), its seal checked, in any state, which the
     * caller judges: among the rows at the address's fingerprint, the one with a password hash and no Google id whose
     * decrypted address equals {@code email} ignoring case. Empty when there is none (no account, or only accounts with
     * a Google id).
     */
    Optional<Account> passwordAccountAt(String email) {
        String wanted = email.toLowerCase(Locale.ROOT);
        return store.findByEmailFingerprint(emailFingerprint(email)).stream()
                .filter(row -> row.passwordHash() != null && row.googleIdFingerprint() == null)
                .map(this::open)
                .filter(account -> account.email().toLowerCase(Locale.ROOT).equals(wanted))
                .findFirst();
    }

    /**
     * Links a Google identity to the password account {@code passwordAccount} (Story 8.2 part B), if that account is
     * still at its seal version, still has a password hash and no Google id, and is {@code active} or
     * {@code unconfirmed}. The account gets the Google id and its fingerprint at the next seal version, so its other
     * sessions end. An active account keeps its state and password; an unconfirmed one becomes {@code active} and
     * confirmed and loses its password hash and its accepted terms (Google wins over whoever signed the address up, so its
     * owner is asked for the terms), and the caller removes its link. Empty when another change came first or another account holds the Google id; the caller's transaction must
     * then end (on PostgreSQL a unique violation leaves it failed).
     */
    Optional<Account> linkGoogle(Account passwordAccount, GoogleIdentity identity) {
        Optional<AccountRow> found = store.findById(passwordAccount.id());
        if (found.isEmpty()) {
            return Optional.empty();
        }
        AccountRow current = found.get();
        Account checked = open(current);
        boolean unconfirmed = Account.STATE_UNCONFIRMED.equals(checked.state());
        if (checked.sealVersion() != passwordAccount.sealVersion() || current.googleIdFingerprint() != null
                || current.passwordHash() == null || !(unconfirmed || checked.active())) {
            log.atInfo().addKeyValue("accountId", current.id()).addKeyValue("reason", "account_changed")
                    .log("account.google_link_refused");
            return Optional.empty();
        }
        int sealVersion = checked.sealVersion() + 1;
        boolean confirmed = unconfirmed || current.confirmed();
        String passwordHash = unconfirmed ? null : current.passwordHash();
        byte[] googleIdFingerprint = googleIdFingerprint(identity.subject());
        AccountRow changed = current.withGoogle(encryptGoogleId(current.id(), identity.subject()), googleIdFingerprint,
                Account.STATE_ACTIVE, confirmed, passwordHash, sealVersion,
                seal(current.id(), current.tier(), Account.STATE_ACTIVE, googleIdFingerprint, current.usernameFingerprint(),
                        current.emailFingerprint(), confirmed, sealVersion, passwordHash));
        AccountStore.GoogleUpdate outcome = store.updateGoogle(changed, checked.sealVersion());
        if (outcome != AccountStore.GoogleUpdate.UPDATED) {
            log.atInfo().addKeyValue("accountId", current.id())
                    .addKeyValue("reason", outcome == AccountStore.GoogleUpdate.STALE ? "account_changed" : "google_id_taken")
                    .log("account.google_link_refused");
            return Optional.empty();
        }
        log.atInfo().addKeyValue("accountId", current.id()).addKeyValue("sealVersion", sealVersion)
                .addKeyValue("outcome", unconfirmed ? "unconfirmed_taken" : "linked").log("account.google_linked");
        return Optional.of(open(unconfirmed ? withoutTerms(changed) : changed));
    }

    /**
     * Records that nobody accepted the terms for an unconfirmed account its owner takes over (Story 10.2); the time stays.
     * Not for an active account: an acceptance committed since the row was read would be lost.
     */
    private AccountRow withoutTerms(AccountRow taken) {
        store.updateTerms(taken.id(), SignIn.NO_TERMS_VERSION, taken.termsAcceptedAt());
        return taken.withTerms(SignIn.NO_TERMS_VERSION, taken.termsAcceptedAt());
    }

    /** Whether the username is taken, whatever its case. */
    boolean usernameTaken(String username) {
        return store.usernameTaken(usernameFingerprint(username));
    }

    /** Whether two usernames are the same whatever their case (the same unique form). */
    static boolean sameUsername(String one, String other) {
        return Usernames.uniqueForm(one).equals(Usernames.uniqueForm(other));
    }

    /**
     * The stored state of the account {@code id}, if one exists, its seal not checked (Story 10.6 part B: the restore check
     * asks only whether the ledger's replay left it {@code deleting}; a row it could not open, its seal broken, still
     * shows its state). Nothing is granted from this read.
     */
    public Optional<String> storedState(UUID id) {
        return store.findById(id).map(AccountRow::state);
    }

    /** The account with this id, if one exists; its seal checked. */
    public Optional<Account> byId(UUID id) {
        return store.findById(id).map(this::open);
    }

    /**
     * The tier of the account {@code id} (Story 9.2: it picks the model), its seal checked. Empty when the account is gone
     * or cannot be read (its seal or a field fails): no tier may be assumed then.
     */
    public Optional<String> sealedTier(UUID id) {
        return sealed(id).map(Account::tier);
    }

    /** The account {@code id}, its seal checked; empty when it is gone or cannot be read, as in {@link #sealedTier}. */
    public Optional<Account> sealed(UUID id) {
        try {
            return byId(id);
        } catch (IntegrityException unreadable) {
            log.atWarn().addKeyValue("accountId", id).log("account.tier_unreadable");
            return Optional.empty();
        }
    }

    /**
     * The current usernames of these accounts, for display (Story 9.1: the audit log). An account that is gone or being
     * deleted (its names are free already) is left out. Nothing is granted from this read, so the seals are not checked:
     * one row changed by hand must not hide the audit log. A username that cannot be decrypted is left out and logged by
     * the vault.
     */
    public Map<UUID, String> usernames(Collection<UUID> ids) {
        Map<UUID, String> usernames = new HashMap<>();
        for (AccountRow row : store.findByIds(ids)) {
            if (Account.STATE_DELETING.equals(row.state())) {
                continue;
            }
            try {
                usernames.put(row.id(), vault.decryptText(binding(FIELD_USERNAME, row.id()), row.username()));
            } catch (IntegrityException unreadable) {
                log.atWarn().addKeyValue("accountId", row.id()).log("account.username_unreadable");
            }
        }
        return usernames;
    }

    /** The id of the account with this username, whatever its case (Story 9.1); nothing else is read, so no seal either. */
    public Optional<UUID> idOfUsername(String username) {
        if (!Usernames.valid(username)) {
            return Optional.empty();
        }
        return store.findByUsernameFingerprint(usernameFingerprint(username)).map(AccountRow::id);
    }

    /** The highest account id now (Story 10.3: the last recipient of an incident notice); empty without accounts. */
    Optional<UUID> highestId() {
        return store.highestId();
    }

    /** How many accounts up to {@code upTo} are confirmed and active or blocked, as stored (Story 10.3). */
    long countRecipients(UUID upTo) {
        return store.countRecipients(upTo);
    }

    /** The rows of the next recipients after {@code after}, up to {@code upTo}, by id, as stored (Story 10.3). */
    List<AccountRow> recipientsAfter(UUID after, UUID upTo, int limit) {
        return store.recipientsAfter(after, upTo, limit);
    }

    /**
     * The account of a recipient's row (Story 10.3), its seal checked: empty unless it is confirmed and active or
     * blocked. A row whose seal fails is logged and left out.
     */
    Optional<Account> recipient(AccountRow row) {
        try {
            Account account = open(row);
            boolean reached = account.confirmed()
                    && (account.active() || Account.STATE_BLOCKED.equals(account.state()));
            return reached ? Optional.of(account) : Optional.empty();
        } catch (IntegrityException unreadable) {
            log.atWarn().addKeyValue("accountId", row.id()).log("account.recipient_unreadable");
            return Optional.empty();
        }
    }

    /** Holds back every other change of who is on the allowlist until the transaction ends (Story 9.1). */
    void lockAllowlist() {
        store.lockTiers();
    }

    /**
     * The accounts on the allowlist, each with its seal checked (Story 9.1). A row whose seal fails (a tier edited by
     * hand) is logged and never counts, nor does an account being deleted.
     */
    List<Account> allowlisted() {
        List<Account> found = new ArrayList<>();
        for (AccountRow row : store.findByTier(Account.TIER_ALLOWLISTED)) {
            try {
                Account account = open(row);
                if (!Account.STATE_DELETING.equals(account.state())) {
                    found.add(account);
                }
            } catch (IntegrityException tampered) {
                log.atWarn().addKeyValue("accountId", row.id()).log("account.allowlisted_not_counted");
            }
        }
        return found;
    }

    /**
     * Puts the account {@code id} on the allowlist (Story 9.1) if it is still at {@code expectedSealVersion}, ordinary,
     * {@code active} and confirmed: it is sealed again at the next seal version, so every session must renew. Empty when
     * it is not, or another change came first. The caller audits it in the same transaction.
     */
    Optional<Account> allowlist(UUID id, int expectedSealVersion) {
        Optional<AccountRow> found = store.findById(id);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        AccountRow current = found.get();
        Account checked = open(current);
        if (checked.sealVersion() != expectedSealVersion || !Account.TIER_ORDINARY.equals(checked.tier())
                || !checked.active() || !checked.confirmed()) {
            return Optional.empty();
        }
        return changeTier(current, checked, Account.TIER_ALLOWLISTED, "account.allowlisted");
    }

    /**
     * Takes the account {@code id} off the allowlist (Story 9.6) if it is still at {@code expectedSealVersion},
     * allowlisted and not being deleted; its state stays. Otherwise as {@link #allowlist}.
     */
    Optional<Account> removeFromAllowlist(UUID id, int expectedSealVersion) {
        Optional<AccountRow> found = store.findById(id);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        AccountRow current = found.get();
        Account checked = open(current);
        if (checked.sealVersion() != expectedSealVersion || !Account.TIER_ALLOWLISTED.equals(checked.tier())
                || Account.STATE_DELETING.equals(checked.state())) {
            return Optional.empty();
        }
        return changeTier(current, checked, Account.TIER_ORDINARY, "account.allowlist_removed");
    }

    private Optional<Account> changeTier(AccountRow current, Account checked, String tier, String event) {
        int sealVersion = checked.sealVersion() + 1;
        AccountRow changed = current.withTier(tier, sealVersion,
                seal(current.id(), tier, current.state(), current.googleIdFingerprint(), current.usernameFingerprint(),
                        current.emailFingerprint(), current.confirmed(), sealVersion, current.passwordHash()));
        if (!store.updateTier(changed, checked.sealVersion())) {
            return Optional.empty();
        }
        log.atInfo().addKeyValue("accountId", current.id()).addKeyValue("sealVersion", sealVersion).log(event);
        return Optional.of(open(changed));
    }

    /**
     * Blocks the account {@code id} (Story 9.7) if it is still at {@code expectedSealVersion} and {@code active}: sealed
     * again at the next seal version. Empty when it is not, or another change came first. The caller audits it in the same
     * transaction.
     */
    Optional<Account> block(UUID id, int expectedSealVersion) {
        return changeState(id, expectedSealVersion, Account.STATE_ACTIVE, Account.STATE_BLOCKED, "account.blocked");
    }

    /** The blocked account {@code id} becomes {@code active} (Story 9.7). Otherwise as {@link #block}. */
    Optional<Account> unblock(UUID id, int expectedSealVersion) {
        return changeState(id, expectedSealVersion, Account.STATE_BLOCKED, Account.STATE_ACTIVE, "account.unblocked");
    }

    /** The blocked account {@code id} stays blocked, at the next seal version (Story 9.8). Otherwise as {@link #block}. */
    Optional<Account> keepBlocked(UUID id, int expectedSealVersion) {
        return changeState(id, expectedSealVersion, Account.STATE_BLOCKED, Account.STATE_BLOCKED, "account.block_kept");
    }

    private Optional<Account> changeState(UUID id, int expectedSealVersion, String from, String to, String event) {
        Optional<AccountRow> found = store.findById(id);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        AccountRow current = found.get();
        Account checked = open(current);
        // Story 10.4: the reserved account is never blocked.
        if (checked.sealVersion() != expectedSealVersion || !from.equals(checked.state()) || checked.reserved()) {
            return Optional.empty();
        }
        int sealVersion = checked.sealVersion() + 1;
        AccountRow changed = current.withState(to, current.confirmed(), sealVersion,
                seal(id, current.tier(), to, current.googleIdFingerprint(), current.usernameFingerprint(),
                        current.emailFingerprint(), current.confirmed(), sealVersion, current.passwordHash()));
        if (!store.updateState(changed, checked.sealVersion())) {
            return Optional.empty();
        }
        log.atInfo().addKeyValue("accountId", id).addKeyValue("sealVersion", sealVersion).log(event);
        return Optional.of(open(changed));
    }

    /** The Google id and the email address encrypted for an account that does not exist yet. */
    byte[] encryptGoogleId(UUID accountId, String googleId) {
        return vault.encryptText(binding(FIELD_GOOGLE_ID, accountId), googleId);
    }

    byte[] encryptEmail(UUID accountId, String email) {
        return vault.encryptText(binding(FIELD_EMAIL, accountId), email);
    }

    /**
     * Creates an ordinary, active, confirmed account from an identity already encrypted for {@code id}, its first-run
     * guidance {@value Account#FIRST_RUN_OPEN} (Story 10.5).
     * Throws {@code request.username_taken} when the username is taken whatever its case, and
     * {@code request.sign_in_expired} when the id or the Google identity has an account already.
     */
    Account create(UUID id, byte[] encryptedGoogleId, byte[] encryptedEmail, String username, String termsVersion,
                   Instant termsAcceptedAt) {
        String googleId = vault.decryptText(binding(FIELD_GOOGLE_ID, id), encryptedGoogleId);
        String email = vault.decryptText(binding(FIELD_EMAIL, id), encryptedEmail);
        byte[] googleIdFingerprint = googleIdFingerprint(googleId);
        byte[] emailFingerprint = emailFingerprint(email);
        byte[] usernameFingerprint = usernameFingerprint(username);
        int sealVersion = 1;
        AccountRow row = new AccountRow(id, Account.TIER_ORDINARY, Account.STATE_ACTIVE, true,
                encryptedGoogleId, googleIdFingerprint, encryptedEmail, emailFingerprint,
                vault.encryptText(binding(FIELD_USERNAME, id), username), usernameFingerprint, null,
                termsVersion, termsAcceptedAt, sealVersion,
                seal(id, Account.TIER_ORDINARY, Account.STATE_ACTIVE, googleIdFingerprint, usernameFingerprint,
                        emailFingerprint, true, sealVersion, null), null, null, Account.FIRST_RUN_OPEN);
        switch (store.insert(row)) {
            case INSERTED -> {
                log.atInfo().addKeyValue("accountId", id).log("account.created");
                return new Account(id, row.tier(), row.state(), true, googleId, email, username, sealVersion, false, null, null,
                        termsVersion, row.firstRun());
            }
            case USERNAME_TAKEN -> throw new ApiException(AccountProblems.USERNAME_TAKEN);
            default -> {
                log.atInfo().addKeyValue("accountId", id).log("account.exists");
                throw new ApiException(AccountProblems.SIGN_IN_EXPIRED);
            }
        }
    }

    /**
     * The sample library's reserved account (Story 10.4), its seal checked; empty while none exists. Never an
     * administrator, and found by no look-up by address or username.
     */
    Optional<Account> reserved() {
        return store.findByTier(Account.TIER_RESERVED).stream().findFirst().map(this::open);
    }

    /**
     * Creates the sample library's reserved account {@code id} (Story 10.4): tier {@value Account#TIER_RESERVED},
     * {@code active} and confirmed, with no Google id and no password, its username and address the given ones (an
     * address under {@code .invalid}, which nobody receives), its first run {@value Account#FIRST_RUN_DONE} (Story 10.5:
     * nobody signs in as it). Empty when the insert met a key (another reserved account, or the username or address
     * taken): the caller reads the reserved account again or tries other names.
     */
    Optional<Account> createReserved(UUID id, String username, String email, String termsVersion, Instant now) {
        byte[] emailFingerprint = emailFingerprint(email);
        byte[] usernameFingerprint = usernameFingerprint(username);
        int sealVersion = 1;
        AccountRow row = new AccountRow(id, Account.TIER_RESERVED, Account.STATE_ACTIVE, true, null, null,
                encryptEmail(id, email), emailFingerprint, vault.encryptText(binding(FIELD_USERNAME, id), username),
                usernameFingerprint, null, termsVersion, now, sealVersion,
                seal(id, Account.TIER_RESERVED, Account.STATE_ACTIVE, null, usernameFingerprint, emailFingerprint, true,
                        sealVersion, null));
        if (store.insert(row) != AccountStore.Insert.INSERTED) {
            return Optional.empty();
        }
        log.atInfo().addKeyValue("accountId", id).log("account.reserved_created");
        return Optional.of(open(row));
    }

    /**
     * Creates an ordinary, unconfirmed password account (Story 8.1) with a password hash made by the vault, its first-run
     * guidance {@value Account#FIRST_RUN_OPEN} (Story 10.5). Throws
     * {@code request.username_taken} when the username is taken whatever its case; empty when another password
     * account has the address (a sign-up of the same address came first).
     */
    Optional<Account> createPassword(UUID id, String email, String username, String passwordHash, String termsVersion,
                                     Instant termsAcceptedAt) {
        byte[] emailFingerprint = emailFingerprint(email);
        byte[] usernameFingerprint = usernameFingerprint(username);
        int sealVersion = 1;
        AccountRow row = new AccountRow(id, Account.TIER_ORDINARY, Account.STATE_UNCONFIRMED, false, null, null,
                encryptEmail(id, email), emailFingerprint, vault.encryptText(binding(FIELD_USERNAME, id), username),
                usernameFingerprint, passwordHash, termsVersion, termsAcceptedAt, sealVersion,
                seal(id, Account.TIER_ORDINARY, Account.STATE_UNCONFIRMED, null, usernameFingerprint, emailFingerprint,
                        false, sealVersion, passwordHash), null, null, Account.FIRST_RUN_OPEN);
        switch (store.insert(row)) {
            case INSERTED -> {
                log.atInfo().addKeyValue("accountId", id).log("account.created");
                return Optional.of(new Account(id, row.tier(), row.state(), false, null, email, username, sealVersion, true,
                        null, null, termsVersion, row.firstRun()));
            }
            case USERNAME_TAKEN -> throw new ApiException(AccountProblems.USERNAME_TAKEN);
            case EMAIL_TAKEN -> {
                return Optional.empty();
            }
            default -> throw new IllegalStateException("a new account id exists already");
        }
    }

    /**
     * The unconfirmed account {@code id} when {@code password} is the one its hash was made from (Story 8.1), its seal
     * checked. Empty when the account is gone, is not unconfirmed, or the password is another.
     */
    Optional<Account> unconfirmedWithPassword(UUID id, String password) {
        Optional<AccountRow> found = store.findById(id);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        Account checked = open(found.get());
        if (!Account.STATE_UNCONFIRMED.equals(checked.state())
                || !vault.passwordMatches(password, found.get().passwordHash())) {
            return Optional.empty();
        }
        return Optional.of(checked);
    }

    /**
     * Confirms an unconfirmed account (Story 8.1) that is still at {@code expectedSealVersion}: it becomes active and
     * confirmed, and its seal version rises. Empty when the account is gone, is not unconfirmed, or another change
     * came first.
     */
    Optional<Account> confirm(UUID id, int expectedSealVersion) {
        Optional<AccountRow> found = store.findById(id);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        AccountRow current = found.get();
        Account checked = open(current);
        if (!Account.STATE_UNCONFIRMED.equals(checked.state()) || checked.sealVersion() != expectedSealVersion) {
            return Optional.empty();
        }
        int sealVersion = checked.sealVersion() + 1;
        AccountRow changed = current.withState(Account.STATE_ACTIVE, true, sealVersion,
                seal(current.id(), current.tier(), Account.STATE_ACTIVE, current.googleIdFingerprint(),
                        current.usernameFingerprint(), current.emailFingerprint(), true, sealVersion,
                        current.passwordHash()));
        if (!store.updateState(changed, checked.sealVersion())) {
            return Optional.empty();
        }
        log.atInfo().addKeyValue("accountId", id).addKeyValue("sealVersion", sealVersion).log("account.confirmed");
        return Optional.of(open(changed));
    }

    /**
     * Replaces the password hash of the account {@code id} (Story 8.3: a recovery) if it is still at
     * {@code expectedSealVersion}, still has a password hash and is {@code active} or {@code unconfirmed}. It is sealed
     * again at the next seal version, so every older recovery link stops working; an unconfirmed account also becomes
     * {@code active} and confirmed (the link proved the address) and loses its accepted terms, so its owner is asked for
     * them, and the caller removes its confirmation link. Empty when the account is gone, in another state, without a password, or another change came first.
     *
     * @return the account after the change, and whether it was unconfirmed before it
     */
    Optional<PasswordReset> resetPassword(UUID id, int expectedSealVersion, String passwordHash) {
        Optional<AccountRow> found = store.findById(id);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        AccountRow current = found.get();
        Account checked = open(current);
        boolean unconfirmed = Account.STATE_UNCONFIRMED.equals(checked.state());
        if (checked.sealVersion() != expectedSealVersion || current.passwordHash() == null
                || !(unconfirmed || checked.active())) {
            return Optional.empty();
        }
        int sealVersion = checked.sealVersion() + 1;
        boolean confirmed = unconfirmed || current.confirmed();
        AccountRow changed = current.withPassword(passwordHash, Account.STATE_ACTIVE, confirmed, sealVersion,
                seal(current.id(), current.tier(), Account.STATE_ACTIVE, current.googleIdFingerprint(),
                        current.usernameFingerprint(), current.emailFingerprint(), confirmed, sealVersion, passwordHash));
        if (!store.updatePassword(changed, checked.sealVersion())) {
            return Optional.empty();
        }
        log.atInfo().addKeyValue("accountId", id).addKeyValue("sealVersion", sealVersion)
                .addKeyValue("outcome", unconfirmed ? "confirmed" : "replaced").log("account.password_reset");
        return Optional.of(new PasswordReset(open(unconfirmed ? withoutTerms(changed) : changed), unconfirmed));
    }

    /**
     * Whether {@code password} is the one the hash of the account {@code id} was made from (Story 8.4: the current
     * password before a change). Exactly one Argon2 verify runs whatever the case: an account that is gone or has no
     * password hash is checked against the fixed dummy hash, as an unknown login is at sign-in, and answers false.
     */
    boolean currentPasswordMatches(UUID id, String password) {
        String hash = store.findById(id).map(AccountRow::passwordHash).orElse(null);
        if (hash == null) {
            vault.passwordMatches(password, dummyHash);
            return false;
        }
        return vault.passwordMatches(password, hash);
    }

    /**
     * Replaces the password hash of the account {@code id} (Story 8.4: a change while signed in) if it is still at
     * {@code expectedSealVersion}, still has a password hash and is {@code active}; its state and confirmed flag stay.
     * It is sealed again at the next seal version, so every session must renew and every older recovery link stops
     * working. Empty when the account is gone, in another state, without a password, or another change came first.
     */
    Optional<Account> changePassword(UUID id, int expectedSealVersion, String passwordHash) {
        Optional<AccountRow> found = store.findById(id);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        AccountRow current = found.get();
        Account checked = open(current);
        if (checked.sealVersion() != expectedSealVersion || current.passwordHash() == null || !checked.active()) {
            return Optional.empty();
        }
        int sealVersion = checked.sealVersion() + 1;
        AccountRow changed = current.withPassword(passwordHash, current.state(), current.confirmed(), sealVersion,
                seal(current.id(), current.tier(), current.state(), current.googleIdFingerprint(),
                        current.usernameFingerprint(), current.emailFingerprint(), current.confirmed(), sealVersion,
                        passwordHash));
        if (!store.updatePassword(changed, checked.sealVersion())) {
            return Optional.empty();
        }
        log.atInfo().addKeyValue("accountId", id).addKeyValue("sealVersion", sealVersion).log("account.password_changed");
        return Optional.of(open(changed));
    }

    /**
     * Replaces the email address of the account {@code id} (Story 8.4 part B: a confirmed change) if it is still at
     * {@code expectedSealVersion}, is {@code active}, has a password hash and no Google id. The address and its
     * fingerprint (over the lower-case address; the caller strips it) are replaced at the next seal version, so every
     * session must renew and every older link of the account stops working. Empty when the account is gone, in another
     * state, linked to Google, another change came first, or another password account holds the address; on PostgreSQL
     * the last leaves the transaction failed, so the caller ends it.
     */
    Optional<EmailChanged> changeEmail(UUID id, int expectedSealVersion, String newEmail) {
        Optional<AccountRow> found = store.findById(id);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        AccountRow current = found.get();
        Account checked = open(current);
        if (checked.sealVersion() != expectedSealVersion || current.passwordHash() == null
                || current.googleIdFingerprint() != null || !checked.active()) {
            return Optional.empty();
        }
        int sealVersion = checked.sealVersion() + 1;
        byte[] emailFingerprint = emailFingerprint(newEmail);
        AccountRow changed = current.withEmail(encryptEmail(id, newEmail), emailFingerprint, sealVersion,
                seal(current.id(), current.tier(), current.state(), current.googleIdFingerprint(),
                        current.usernameFingerprint(), emailFingerprint, current.confirmed(), sealVersion,
                        current.passwordHash()));
        if (!store.updateEmail(changed, checked.sealVersion())) {
            return Optional.empty();
        }
        log.atInfo().addKeyValue("accountId", id).addKeyValue("sealVersion", sealVersion)
                .addKeyValue("outcome", "confirmed_change").log("account.email_changed");
        return Optional.of(new EmailChanged(open(changed), checked.email()));
    }

    /** A confirmed email change: the account after it, and the address it had before. */
    record EmailChanged(Account account, String previousEmail) {

        @Override
        public String toString() {
            return "EmailChanged[" + account + "]";
        }
    }

    /** The new address of an email-change link, encrypted for the account (Story 8.4 part B). */
    byte[] encryptEmailChange(UUID accountId, String email) {
        return vault.encryptText(binding(FIELD_EMAIL_CHANGE, accountId), email);
    }

    /** The new address an email-change link carries; an integrity error when it was not made for this account. */
    String decryptEmailChange(UUID accountId, byte[] encrypted) {
        return vault.decryptText(binding(FIELD_EMAIL_CHANGE, accountId), encrypted);
    }

    /**
     * Stores the interface language and theme the account {@code id} chose (Story 8.4) and its first-run state (Story
     * 10.5); a null keeps the stored value. Not sealed: no seal version rises and nothing is audited. The caller has
     * checked the values.
     */
    void storePreferences(UUID id, String language, String theme, String firstRun) {
        if (store.updatePreferences(id, language, theme, firstRun)) {
            log.atInfo().addKeyValue("accountId", id).log("account.preferences_stored");
        }
    }

    /**
     * Records that the account {@code id} accepted this version of the terms (Story 10.2), not sealed. False when it had
     * accepted it already (the first time stays) or is gone.
     */
    boolean acceptTerms(UUID id, String termsVersion, Instant acceptedAt) {
        if (!store.updateTerms(id, termsVersion, acceptedAt)) {
            return false;
        }
        log.atInfo().addKeyValue("accountId", id).addKeyValue("termsVersion", termsVersion).log("account.terms_accepted");
        return true;
    }

    /**
     * The account {@code id} becomes {@code deleting} (Story 8.7) if it is still at {@code expectedSealVersion} (any,
     * when empty: the ledger's replay after a restore) and not {@code deleting} already: at the next seal version, its
     * username, email and Google-id fingerprints replaced by its own id (16 bytes, never a keyed fingerprint's 32), so
     * the username and the address are free at once and no lookup finds it any more. Every session must then renew, and
     * a session check refuses it. Empty when the account is gone, already deleting, or another change came first.
     */
    Optional<Account> markDeleting(UUID id, OptionalInt expectedSealVersion) {
        Optional<AccountRow> found = store.findById(id);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        AccountRow current = found.get();
        Account checked = open(current);
        // Story 10.4: the reserved account is never deleted.
        if (Account.STATE_DELETING.equals(checked.state()) || checked.reserved()
                || (expectedSealVersion.isPresent() && checked.sealVersion() != expectedSealVersion.getAsInt())) {
            return Optional.empty();
        }
        int sealVersion = checked.sealVersion() + 1;
        byte[] freed = ByteBuffer.allocate(16).putLong(id.getMostSignificantBits())
                .putLong(id.getLeastSignificantBits()).array();
        byte[] googleIdFingerprint = current.googleIdFingerprint() == null ? null : freed;
        AccountRow changed = current.deleting(Account.STATE_DELETING, freed, sealVersion,
                seal(id, current.tier(), Account.STATE_DELETING, googleIdFingerprint, freed, freed, current.confirmed(),
                        sealVersion, current.passwordHash()));
        if (!store.updateDeleting(changed, checked.sealVersion())) {
            return Optional.empty();
        }
        log.atInfo().addKeyValue("accountId", id).addKeyValue("sealVersion", sealVersion).log("account.deleting");
        return Optional.of(open(changed));
    }

    /** Deletes the account {@code id}'s row (Story 8.7: the end of its deletion); nothing when it is gone already. */
    void remove(UUID id) {
        if (store.delete(id)) {
            log.atInfo().addKeyValue("accountId", id).log("account.removed");
        }
    }

    /** A recovery's change: the account after it, and whether it was unconfirmed before it. */
    record PasswordReset(Account account, boolean wasUnconfirmed) {
    }

    /**
     * An unconfirmed account takes a new username, password hash and accepted terms (Story 8.1: a later sign-up of its
     * address): it is sealed again at the next seal version. Throws {@code request.username_taken} when another account holds the
     * username; empty when the account is no longer unconfirmed or another change came first. The caller's
     * transaction must end when this throws.
     */
    Optional<Account> retake(Account unconfirmed, String username, String passwordHash, String termsVersion,
                             Instant termsAcceptedAt) {
        Optional<AccountRow> found = store.findById(unconfirmed.id());
        if (found.isEmpty()) {
            return Optional.empty();
        }
        AccountRow current = found.get();
        Account checked = open(current);
        if (!Account.STATE_UNCONFIRMED.equals(checked.state()) || checked.sealVersion() != unconfirmed.sealVersion()) {
            return Optional.empty();
        }
        int sealVersion = checked.sealVersion() + 1;
        byte[] usernameFingerprint = usernameFingerprint(username);
        AccountRow changed = current.withCredentials(vault.encryptText(binding(FIELD_USERNAME, current.id()), username),
                usernameFingerprint, passwordHash, termsVersion, termsAcceptedAt, sealVersion,
                seal(current.id(), current.tier(), current.state(), current.googleIdFingerprint(), usernameFingerprint,
                        current.emailFingerprint(), current.confirmed(), sealVersion, passwordHash));
        switch (store.updateCredentials(changed, checked.sealVersion())) {
            case UPDATED -> {
                log.atInfo().addKeyValue("accountId", current.id()).addKeyValue("sealVersion", sealVersion)
                        .log("account.credentials_replaced");
                return Optional.of(open(changed));
            }
            case USERNAME_TAKEN -> throw new ApiException(AccountProblems.USERNAME_TAKEN);
            default -> {
                return Optional.empty();
            }
        }
    }

    /**
     * The account with the email address Google now asserts. When it differs, the address and its
     * fingerprint are replaced, the seal version rises and the account is sealed again.
     */
    Account withEmail(Account account, String email) {
        if (account.email().equals(email)) {
            return account;
        }
        AccountRow current = store.findById(account.id()).orElseThrow(() -> new ApiException(AccountProblems.SIGN_IN_EXPIRED));
        Account checked = open(current);
        int sealVersion = checked.sealVersion() + 1;
        byte[] emailFingerprint = emailFingerprint(email);
        AccountRow changed = current.withEmail(encryptEmail(account.id(), email), emailFingerprint, sealVersion,
                seal(current.id(), current.tier(), current.state(), current.googleIdFingerprint(),
                        current.usernameFingerprint(), emailFingerprint, current.confirmed(), sealVersion,
                        current.passwordHash()));
        if (!store.updateEmail(changed, checked.sealVersion())) {
            // Another change came first: use the account as it is now.
            return byId(account.id()).orElseThrow(() -> new ApiException(AccountProblems.SIGN_IN_EXPIRED));
        }
        log.atInfo().addKeyValue("accountId", account.id()).addKeyValue("sealVersion", sealVersion).log("account.email_changed");
        return open(changed);
    }

    /** Checks the seal, then decrypts. A row whose sealed fields were changed never reaches a caller. */
    private Account open(AccountRow row) {
        verify(row);
        String googleId = row.googleId() == null ? null : vault.decryptText(binding(FIELD_GOOGLE_ID, row.id()), row.googleId());
        String email = vault.decryptText(binding(FIELD_EMAIL, row.id()), row.email());
        String username = vault.decryptText(binding(FIELD_USERNAME, row.id()), row.username());
        return new Account(row.id(), row.tier(), row.state(), row.confirmed(), googleId, email, username, row.sealVersion(),
                row.passwordHash() != null, row.language(), row.theme(), row.termsVersion(), row.firstRun());
    }

    private void verify(AccountRow row) {
        vault.verifySeal(ENTITY, row.id(), row.seal(), sealed(row.tier(), row.state(), row.googleIdFingerprint(),
                row.usernameFingerprint(), row.emailFingerprint(), row.confirmed(), row.sealVersion(), row.passwordHash()));
    }

    /** A row whose seal holds: its username, null while the account is being deleted. */
    record SealedName(String username) {
    }

    /**
     * The row's username once its seal is checked (Story 9.5: the list of accounts); nothing else is decrypted, and
     * nothing at all of an account being deleted, whose data key may be gone already. Empty, and logged, when the seal
     * fails or the username cannot be decrypted: the row's tier and state are then not to be trusted either.
     */
    Optional<SealedName> usernameOfSealed(AccountRow row) {
        try {
            verify(row);
            return Optional.of(new SealedName(Account.STATE_DELETING.equals(row.state()) ? null
                    : vault.decryptText(binding(FIELD_USERNAME, row.id()), row.username())));
        } catch (IntegrityException unreadable) {
            log.atWarn().addKeyValue("accountId", row.id()).log("account.list_unreadable");
            return Optional.empty();
        }
    }

    private byte[] seal(UUID id, String tier, String state, byte[] googleIdFingerprint, byte[] usernameFingerprint,
                        byte[] emailFingerprint, boolean confirmed, int sealVersion, String passwordHash) {
        return vault.seal(ENTITY, id, sealed(tier, state, googleIdFingerprint, usernameFingerprint, emailFingerprint,
                confirmed, sealVersion, passwordHash));
    }

    /**
     * The sealed values after the id, in their fixed order. No Google id is sealed as an empty fingerprint; the
     * password hash is appended only when there is one, so a Google account's seal is unchanged since Story 1.9.
     */
    static String[] sealed(String tier, String state, byte[] googleIdFingerprint, byte[] usernameFingerprint,
                           byte[] emailFingerprint, boolean confirmed, int sealVersion, String passwordHash) {
        HexFormat hex = HexFormat.of();
        List<String> values = new ArrayList<>(List.of(tier, state,
                googleIdFingerprint == null ? "" : hex.formatHex(googleIdFingerprint), hex.formatHex(usernameFingerprint),
                hex.formatHex(emailFingerprint), Boolean.toString(confirmed), Integer.toString(sealVersion)));
        if (passwordHash != null) {
            values.add(passwordHash);
        }
        return values.toArray(String[]::new);
    }

    private byte[] usernameFingerprint(String username) {
        return vault.fingerprint(ENTITY, FIELD_USERNAME, Usernames.uniqueForm(username));
    }

    private byte[] googleIdFingerprint(String googleId) {
        return vault.fingerprint(ENTITY, FIELD_GOOGLE_ID, googleId);
    }

    private byte[] emailFingerprint(String email) {
        return vault.fingerprint(ENTITY, FIELD_EMAIL, email.toLowerCase(Locale.ROOT));
    }

    private static Binding binding(String field, UUID accountId) {
        return new Binding(ENTITY, field, accountId, accountId);
    }
}
