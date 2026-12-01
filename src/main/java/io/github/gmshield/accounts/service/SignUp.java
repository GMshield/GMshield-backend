package io.github.gmshield.accounts.service;

import io.github.gmshield.accounts.data.AccountConfirmation;
import io.github.gmshield.accounts.data.AccountConfirmationStore;
import io.github.gmshield.accounts.data.SignUpPendingStore;
import io.github.gmshield.audit.service.AuditLog;
import io.github.gmshield.library.service.Language;
import io.github.gmshield.library.service.Library;
import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.shared.service.Ids;
import io.github.gmshield.shared.service.OwnerContext;
import io.github.gmshield.vault.service.Vault;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Sign-up with a password and the confirmation of its address (Story 8.1 part A).
 *
 * <p>Only a username held by another account is refused openly; otherwise the answer is the same whatever the
 * address. A new address gets an {@code unconfirmed} account, its starter library and a confirmation mail. The address
 * of an unconfirmed account makes that account take the typed username and password (sealed again at the next
 * version), so its owner, not whoever signed up first, chooses what the link confirms; its old link stops working and
 * a fresh one is sent. A username held by that unconfirmed account is not taken, so a retry of the same form lands
 * here. The address of an active account (or any other that is not unconfirmed) gets a mail that says the account
 * exists and how it signs in, and nothing is created.
 *
 * <p>A link is 32 random bytes; only its keyed hash ({@code vault.tokenHash("account-confirmation", token)}) is
 * stored, for 24 hours, and a new link replaces the old one. Confirming takes the link and the password chosen at
 * sign-up: a wrong password is {@code request.password_wrong} and the link stays; the right one, in one transaction,
 * takes the link out, makes the account {@code active} and confirmed at the next seal version and audits
 * {@code account.confirmed}; a session then starts. A malformed, unknown, expired or used link is
 * {@code request.confirmation_invalid}.
 *
 * <p>Every accepted sign-up gets a pending token (Story 8.1 part B): 32 random bytes whose keyed hash
 * ({@code vault.tokenHash("sign-up-pending", pending)}) names, for one hour, only the account the answer concerned.
 * {@link #resend} with it mails that account again: a fresh link to an unconfirmed account (the old one stops
 * working), the "account exists" mail to any other. It never takes or tells an address, and its answer is the same
 * whatever the account.
 *
 * <p>All of it exists only while the switch {@code GMSHIELD_PASSWORD_SIGN_UP} is on; otherwise every route answers
 * {@code request.sign_up_closed} (404). Story 8.5's {@link Guard} goes in front of {@link #signUp} (the accepted
 * sign-ups of one client address, and the day total of mails) and {@link #resend} (the day total); the mails
 * themselves are limited per address by the {@link GuardedMailer}.
 */
@Service
public class SignUp {

    public static final Duration LINK_LIFETIME = Duration.ofHours(24);
    /** How long a pending sign-up can be sent again; a resend does not extend it. */
    public static final Duration PENDING_LIFETIME = Duration.ofHours(1);
    static final String TOKEN_PURPOSE = "account-confirmation";
    static final String PENDING_PURPOSE = "sign-up-pending";
    static final String AUDIT_CONFIRMED = "account.confirmed";
    /**
     * One plain addr-spec in printable ASCII: a local part of dot-separated runs of RFC 5322 atext (no leading,
     * trailing or doubled dot), one "@", and a domain of at least two labels of letters, digits and hyphens. No space,
     * quote, comment, literal, display name or non-ASCII character can reach the mail library (Gmail's SMTP would
     * refuse one after the account was committed). Possessive quantifiers keep the match linear.
     */
    private static final Pattern EMAIL = Pattern.compile(
            "[A-Za-z0-9!#$%&'*+/=?^_`{|}~-]++(?:\\.[A-Za-z0-9!#$%&'*+/=?^_`{|}~-]++)*+"
                    + "@(?:[A-Za-z0-9-]++\\.)++[A-Za-z0-9-]++");
    private static final int LOCAL_PART_MAX_LENGTH = 64;
    /** At most 4 UTF-16 units per code point of the longest accepted password, with room to spare. */
    static final int CONFIRM_PASSWORD_MAX_CHARS = 4 * PasswordRules.MAX_LENGTH;
    private static final int EMAIL_MAX_LENGTH = 254;
    private static final Logger log = LoggerFactory.getLogger(SignUp.class);

    private final boolean open;
    private final Accounts accounts;
    private final PasswordRules passwords;
    private final AccountConfirmationStore confirmations;
    private final SignUpPendingStore pendings;
    private final AccountMails mails;
    private final Mailer mailer;
    private final Sessions sessions;
    private final Library library;
    private final AuditLog audit;
    private final Vault vault;
    private final ObjectProvider<PlatformTransactionManager> transactions;
    private final Clock clock;
    private final Guard guard;

    @SuppressWarnings("java:S107") // the collaborators of one flow, each used by it
    SignUp(@Value("${gmshield.sign-up.password:false}") String open, Accounts accounts, PasswordRules passwords,
           AccountConfirmationStore confirmations, SignUpPendingStore pendings, AccountMails mails, Mailer mailer, Sessions sessions, Library library,
           AuditLog audit, Vault vault, ObjectProvider<PlatformTransactionManager> transactions,
           ObjectProvider<Clock> clock, Guard guard) {
        this.open = switchOn(open);
        this.accounts = accounts;
        this.passwords = passwords;
        this.confirmations = confirmations;
        this.pendings = pendings;
        this.mails = mails;
        this.mailer = mailer;
        this.sessions = sessions;
        this.library = library;
        this.audit = audit;
        this.vault = vault;
        this.transactions = transactions;
        this.clock = clock.getIfAvailable(Clock::systemUTC);
        this.guard = guard;
    }

    /** Whether password sign-up is open (the switch {@code GMSHIELD_PASSWORD_SIGN_UP}). */
    public boolean open() {
        return open;
    }

    /**
     * A sign-up: refused inline for an invalid username, address or password, unticked terms or a username held by
     * another account; otherwise the one answer, whatever the address (see the class). The mail is sent after the
     * answer ({@link Mailer}): whether it is sent or not, the answer is the same; "Enviar de novo" sends a fresh link.
     *
     * @return the account the answer concerned (created, retaken, or the one the address has), as it was once
     *     answered, for {@link #pending}; never sent to anyone
     */
    public Account signUp(String username, String email, String password, boolean termsAccepted, Language language,
                          ClientAddress client) {
        requireOpen();
        // The guard (Story 8.5) before anything about the username or the address is read.
        guard.checkMailDay();
        Instant counted = guard.checkRequest(Guard.SIGN_UP, client);
        try {
            return answer(username, email, password, termsAccepted, language);
        } catch (ApiException refused) {
            // Refused for its input (or a race): the request gives its unit back.
            guard.requestRefused(Guard.SIGN_UP, client, counted);
            throw refused;
        }
    }

    private Account answer(String username, String email, String password, boolean termsAccepted, Language language) {
        if (!Usernames.valid(username)) {
            throw new ApiException(AccountProblems.USERNAME_INVALID);
        }
        // The same stripped text is fingerprinted and mailed.
        String address = email == null ? "" : email.strip();
        if (!validAddress(address)) {
            throw new ApiException(AccountProblems.EMAIL_INVALID);
        }
        String checked = passwords.checked(password);
        if (!termsAccepted) {
            throw new ApiException(AccountProblems.TERMS_REQUIRED);
        }
        List<Account> known = accounts.byEmail(address);
        Optional<Account> unconfirmed = known.stream().filter(SignUp::unconfirmed).findFirst();
        boolean ownUsername = unconfirmed.isPresent() && Accounts.sameUsername(unconfirmed.get().username(), username);
        if (!ownUsername && accounts.usernameTaken(username)) {
            log.atInfo().addKeyValue("reason", "username_taken").log("sign_up.refused");
            throw new ApiException(AccountProblems.USERNAME_TAKEN);
        }
        // Hashed after the username check, so a refusal never pays the Argon2 cost, and before every address path.
        String passwordHash = vault.hashPassword(checked);
        Optional<Account> knownAnswer = toKnownAddress(known, address, username, passwordHash, language);
        if (knownAnswer.isPresent()) {
            return knownAnswer.get();
        }
        Instant now = clock.instant();
        UUID accountId = Ids.newId();
        String token = Tokens.newToken();
        Optional<Account> created = OwnerContext.callAs(accountId, () -> new TransactionTemplate(transactions.getObject())
                .execute(status -> {
                    Optional<Account> account = accounts.createPassword(accountId, address, username, passwordHash,
                            SignIn.TERMS_VERSION, now);
                    if (account.isPresent()) {
                        library.createStarter(language);
                        confirmations.replace(new AccountConfirmation(accountId, linkHash(token), now.plus(LINK_LIFETIME)));
                    }
                    return account;
                }));
        if (created.isEmpty()) {
            // Another sign-up of this address came first: answer as for a known address.
            return toKnownAddress(accounts.byEmail(address), address, username, passwordHash, language)
                    .orElseThrow(() -> new IllegalStateException("a password account's address was taken, then not found"));
        }
        // A new account's link is written with it, before its mail is reserved (Story 8.5): when the mail is held back,
        // "Enviar de novo" sends a fresh link later.
        boolean may = guard.mayMail(address, OutgoingMail.CONFIRMATION);
        log.atInfo().addKeyValue("accountId", accountId).addKeyValue("outcome", may ? "created" : "created_held")
                .log("sign_up.answered");
        if (may) {
            mailer.send(mails.confirmation(address, username, token, language).asReserved());
        }
        return created.get();
    }

    /**
     * A new pending token for the account a sign-up's answer concerned: only its keyed hash, the account id and its
     * seal version are kept, for {@link #PENDING_LIFETIME}. A later sign-up that retakes the account raises the seal
     * version, so this pending can no longer replace the newer link.
     */
    public String pending(Account answered) {
        String pending = Tokens.newToken();
        pendings.save(pendingHash(pending), new SignUpPendingStore.Pending(answered.id(), answered.sealVersion()),
                PENDING_LIFETIME);
        return pending;
    }

    /**
     * Sends the mail of a pending sign-up again, in {@code language}: an unconfirmed account gets a fresh link (24
     * hours) that replaces the old one, any other the "account exists" mail. A malformed, unknown or expired pending,
     * an account that is gone, or an unconfirmed account retaken by a later sign-up (another seal version):
     * {@code request.pending_invalid}. The mail is sent after the answer ({@link Mailer}), which is the same whether
     * it is sent or not. The pending keeps its time to live.
     */
    public void resend(String pending, Language language) {
        requireOpen();
        guard.checkMailDay();
        if (!Tokens.wellFormed(pending)) {
            throw pendingInvalid("malformed");
        }
        SignUpPendingStore.Pending found = pendings.find(pendingHash(pending))
                .orElseThrow(() -> pendingInvalid("unknown"));
        UUID accountId = found.accountId();
        if (accounts.byId(accountId).isEmpty()) {
            throw pendingInvalid("account_gone");
        }
        String token = Tokens.newToken();
        Instant now = clock.instant();
        // Decided on the account as read inside the transaction that writes the link: a confirmation or a retake that
        // came first is seen here, so no link is written for an active account or over a newer sign-up's link.
        Resend decided = Objects.requireNonNull(OwnerContext.callAs(accountId, () -> new TransactionTemplate(
                transactions.getObject()).execute(status -> {
                    Optional<Account> current = accounts.byId(accountId);
                    if (current.isEmpty()) {
                        return new Resend(null, "account_gone");
                    }
                    if (!unconfirmed(current.get())) {
                        return new Resend(current.get(), "address_exists");
                    }
                    if (current.get().sealVersion() != found.sealVersion()) {
                        return new Resend(null, "superseded");
                    }
                    // Reserved before the link is written (Story 8.5): a mail held back writes no link, so the last
                    // link sent keeps working.
                    if (!guard.mayMail(current.get().email(), OutgoingMail.CONFIRMATION)) {
                        return new Resend(current.get(), "held");
                    }
                    confirmations.replace(new AccountConfirmation(accountId, linkHash(token), now.plus(LINK_LIFETIME)));
                    return new Resend(current.get(), "link_replaced");
                })), "a resend decides");
        Account account = decided.account();
        if (account == null) {
            throw pendingInvalid(decided.outcome());
        }
        log.atInfo().addKeyValue("accountId", accountId).addKeyValue("outcome", decided.outcome()).log("sign_up.resent");
        if ("held".equals(decided.outcome())) {
            return;
        }
        if (unconfirmed(account)) {
            mailer.send(mails.confirmation(account.email(), account.username(), token, language).asReserved());
        } else {
            mailer.send(mails.accountExists(account.email(), account, language));
        }
    }

    /** What a resend decided inside its transaction: the account to mail, or none (then the outcome is the reason). */
    private record Resend(Account account, String outcome) {
    }

    /**
     * Confirms an address with the link and the password chosen at sign-up: the account becomes active and a session
     * starts for it. A malformed, unknown, expired or used link: {@code request.confirmation_invalid}. A wrong
     * password: {@code request.password_wrong}, and the link stays usable.
     */
    public Sessions.Grant confirm(String token, String password) {
        requireOpen();
        if (!Tokens.wellFormed(token)) {
            throw invalid("malformed");
        }
        Instant now = clock.instant();
        byte[] hash = linkHash(token);
        Optional<AccountConfirmation> found = confirmations.find(hash);
        if (found.isEmpty()) {
            throw invalid("unknown");
        }
        UUID accountId = found.get().accountId();
        if (!now.isBefore(found.get().expiresAt())) {
            // The expired link is removed; the refusal comes after it.
            OwnerContext.callAs(accountId, () -> new TransactionTemplate(transactions.getObject())
                    .execute(status -> confirmations.take(hash)));
            throw invalid("expired");
        }
        if (password != null && password.length() > CONFIRM_PASSWORD_MAX_CHARS) {
            // Longer than any password a sign-up accepts: wrong, without spending Argon2 time on it.
            refused("password_wrong");
            throw new ApiException(AccountProblems.PASSWORD_WRONG);
        }
        Optional<Account> matched = accounts.unconfirmedWithPassword(accountId,
                PasswordRules.normalized(password == null ? "" : password));
        if (matched.isEmpty()) {
            if (accounts.byId(accountId).filter(SignUp::unconfirmed).isEmpty()) {
                throw invalid("account_not_unconfirmed");
            }
            log.atInfo().addKeyValue("reason", "password_wrong").log("sign_up.confirmation_refused");
            throw new ApiException(AccountProblems.PASSWORD_WRONG);
        }
        int sealVersion = matched.get().sealVersion();
        // The link names its account, which owns the transaction; the link is taken inside it, so a second
        // confirmation at the same time finds it gone, and a sign-up that re-took the account meanwhile (a new seal
        // version and a new link) makes this one fail.
        Optional<Account> confirmed = OwnerContext.callAs(accountId, () -> new TransactionTemplate(transactions.getObject())
                .execute(status -> {
                    Optional<AccountConfirmation> link = confirmations.take(hash);
                    if (link.isEmpty() || !link.get().accountId().equals(accountId)) {
                        return refused("unknown");
                    }
                    Optional<Account> account = accounts.confirm(accountId, sealVersion);
                    if (account.isEmpty()) {
                        status.setRollbackOnly();
                        return refused("account_changed");
                    }
                    audit.append(AUDIT_CONFIRMED, accountId, Map.of("sealVersion", account.get().sealVersion()));
                    return account;
                }));
        if (confirmed.isEmpty()) {
            throw new ApiException(AccountProblems.CONFIRMATION_INVALID);
        }
        return sessions.start(confirmed.get());
    }

    /**
     * The answer for an address that has an account: the "account exists" mail when one is not unconfirmed;
     * otherwise the unconfirmed account takes the typed username and password and a fresh link is mailed. False when
     * the address has no account. Present: the id of the account answered. When the account changes between the read and the write (the same form sent twice
     * at once, or a confirmation), the address is read once more and answered as it is then.
     */
    private Optional<Account> toKnownAddress(List<Account> known, String address, String username, String passwordHash,
                                          Language language) {
        List<Account> current = known;
        for (int attempt = 0; attempt < 2; attempt++) {
            if (current.isEmpty()) {
                return Optional.empty();
            }
            Optional<Account> existing = current.stream().filter(account -> !unconfirmed(account)).findFirst();
            if (existing.isPresent()) {
                log.atInfo().addKeyValue("accountId", existing.get().id()).addKeyValue("outcome", "address_exists")
                        .log("sign_up.answered");
                mailer.send(mails.accountExists(address, existing.get(), language));
                return existing;
            }
            Account unconfirmed = current.getFirst();
            if (!guard.mayMail(address, OutgoingMail.CONFIRMATION)) {
                // Held back (Story 8.5): the account is not retaken, so its last link and password still confirm it.
                log.atInfo().addKeyValue("accountId", unconfirmed.id()).addKeyValue("outcome", "held")
                        .log("sign_up.answered");
                return Optional.of(unconfirmed);
            }
            String token = Tokens.newToken();
            Instant now = clock.instant();
            Optional<Account> retaken = OwnerContext.callAs(unconfirmed.id(), () -> new TransactionTemplate(
                    transactions.getObject()).execute(status -> {
                        Optional<Account> account = accounts.retake(unconfirmed, username, passwordHash);
                        account.ifPresent(taken -> confirmations.replace(new AccountConfirmation(taken.id(),
                                linkHash(token), now.plus(LINK_LIFETIME))));
                        return account;
                    }));
            if (retaken.isPresent()) {
                log.atInfo().addKeyValue("accountId", unconfirmed.id()).addKeyValue("outcome", "address_unconfirmed")
                        .log("sign_up.answered");
                mailer.send(mails.confirmation(address, username, token, language).asReserved());
                return retaken;
            }
            current = accounts.byEmail(address);
        }
        log.atWarn().addKeyValue("reason", "account_changed").log("sign_up.refused");
        throw new ApiException(AccountProblems.MAIL_UNAVAILABLE);
    }

    /** The switch is on only for {@code true}: unset, set but empty, or {@code false} is off, and never fails binding. */
    static boolean switchOn(String value) {
        return value != null && "true".equals(value.strip());
    }

    static boolean validAddress(String address) {
        return address.length() <= EMAIL_MAX_LENGTH && EMAIL.matcher(address).matches()
                && address.indexOf('@') <= LOCAL_PART_MAX_LENGTH;
    }

    private static boolean unconfirmed(Account account) {
        return Account.STATE_UNCONFIRMED.equals(account.state());
    }

    private void requireOpen() {
        if (!open) {
            throw new ApiException(AccountProblems.SIGN_UP_CLOSED);
        }
    }

    private byte[] linkHash(String token) {
        return vault.tokenHash(TOKEN_PURPOSE, token);
    }

    private byte[] pendingHash(String pending) {
        return vault.tokenHash(PENDING_PURPOSE, pending);
    }

    private static ApiException pendingInvalid(String reason) {
        log.atInfo().addKeyValue("reason", reason).log("sign_up.resend_refused");
        return new ApiException(AccountProblems.PENDING_INVALID);
    }

    private static ApiException invalid(String reason) {
        refused(reason);
        return new ApiException(AccountProblems.CONFIRMATION_INVALID);
    }

    private static Optional<Account> refused(String reason) {
        log.atInfo().addKeyValue("reason", reason).log("sign_up.confirmation_refused");
        return Optional.empty();
    }
}
