package io.github.gmshield.accounts.service;

import io.github.gmshield.accounts.data.AccountConfirmationStore;
import io.github.gmshield.accounts.data.RecoveryStore;
import io.github.gmshield.accounts.data.SignInMethod;
import io.github.gmshield.audit.service.AuditLog;
import io.github.gmshield.library.service.Language;
import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.shared.service.OwnerContext;
import io.github.gmshield.vault.service.Vault;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Recovery of a forgotten password by email (Story 8.3).
 *
 * <p>A request names an address and always gets the same answer. An {@code active} or {@code unconfirmed} account with
 * a password at that address (compared without case) gets a link; an active account that signs in only with Google
 * gets a mail that says so, with no link; an unknown address, a blocked or a deleting account gets nothing. A mail that
 * cannot be sent is logged as {@code mail.failed} after the answer ({@link Mailer}), which stays the same.
 *
 * <p>A link is 32 random bytes; only its keyed hash ({@code vault.tokenHash("password-recovery", token)}) is kept, in
 * Redis for {@link #LINK_LIFETIME}, beside the account id and its seal version then. A link is refused once the
 * account's seal version moved, so any change of the account (a reset through another link among them) kills every
 * older link. Checking a link changes nothing. A reset checks the 8.1 password rules first (a refusal leaves the link
 * usable), then in one transaction takes the link ({@code GETDEL}: it works once, and a reset that rolls back has still
 * used it up, since Redis is not part of the transaction), replaces the hash at the next seal
 * version (a compare-and-set) and audits {@code account.password_reset}; an unconfirmed account also becomes
 * {@code active} and confirmed, loses its confirmation link and audits {@code account.confirmed}. Every session of the
 * account then ends, and a new one starts.
 *
 * <p>All of it exists only while password sign-up is open ({@code GMSHIELD_PASSWORD_SIGN_UP}); otherwise every route
 * answers {@code request.sign_up_closed} (404). Story 8.5's {@link Guard} goes in front of {@link #request}: the
 * accepted requests of one client address, and the day total of mails; the mails themselves are limited per address by
 * the {@link GuardedMailer}.
 */
@Service
public class PasswordRecovery {

    public static final Duration LINK_LIFETIME = Duration.ofMinutes(30);
    static final String TOKEN_PURPOSE = "password-recovery";
    static final String AUDIT_PASSWORD_RESET = "account.password_reset";
    static final String SESSION_END_REASON = "password_reset";
    private static final Logger log = LoggerFactory.getLogger(PasswordRecovery.class);

    private final SignUp signUp;
    private final Accounts accounts;
    private final PasswordRules passwords;
    private final RecoveryStore links;
    private final AccountConfirmationStore confirmations;
    private final AccountMails mails;
    private final Mailer mailer;
    private final Sessions sessions;
    private final AuditLog audit;
    private final Vault vault;
    private final ObjectProvider<PlatformTransactionManager> transactions;
    private final Guard guard;
    private final FirstAdministrator firstAdministrator;

    @SuppressWarnings("java:S107") // the collaborators of one flow, each used by it
    PasswordRecovery(SignUp signUp, Accounts accounts, PasswordRules passwords, RecoveryStore links,
                     AccountConfirmationStore confirmations, AccountMails mails, Mailer mailer, Sessions sessions,
                     AuditLog audit, Vault vault, ObjectProvider<PlatformTransactionManager> transactions, Guard guard,
                     FirstAdministrator firstAdministrator) {
        this.signUp = signUp;
        this.accounts = accounts;
        this.passwords = passwords;
        this.links = links;
        this.confirmations = confirmations;
        this.mails = mails;
        this.mailer = mailer;
        this.sessions = sessions;
        this.audit = audit;
        this.vault = vault;
        this.transactions = transactions;
        this.guard = guard;
        this.firstAdministrator = firstAdministrator;
    }

    /** Whether recovery exists: exactly while password sign-up is open. */
    public boolean open() {
        return signUp.open();
    }

    /**
     * A recovery request: {@code request.email_invalid} for an address sign-up would refuse; otherwise nothing is said
     * and nothing thrown, whatever the address (see the class).
     */
    public void request(String email, Language language, ClientAddress client) {
        requireOpen();
        // The guard (Story 8.5) before anything about the address is read.
        guard.checkMailDay();
        Instant counted = guard.checkRequest(Guard.RECOVERY, client);
        try {
            answer(email, language);
        } catch (ApiException refused) {
            // Refused for its input: the request gives its unit back.
            guard.requestRefused(Guard.RECOVERY, client, counted);
            throw refused;
        }
    }

    private void answer(String email, Language language) {
        String address = email == null ? "" : email.strip();
        if (!SignUp.validAddress(address)) {
            throw new ApiException(AccountProblems.EMAIL_INVALID);
        }
        String wanted = address.toLowerCase(Locale.ROOT);
        List<Account> known = accounts.byEmail(address).stream()
                .filter(account -> account.email().toLowerCase(Locale.ROOT).equals(wanted)).toList();
        Optional<Account> withPassword = known.stream().filter(PasswordRecovery::recoverable).findFirst();
        if (withPassword.isPresent()) {
            Account account = withPassword.get();
            if (!guard.mayMail(account.email(), OutgoingMail.RECOVERY)) {
                // Held back (Story 8.5): no new link, so the last one sent keeps working.
                answered(account.id(), "held");
                return;
            }
            String token = Tokens.newToken();
            links.save(linkHash(token), new RecoveryStore.Recovery(account.id(), account.sealVersion()), LINK_LIFETIME);
            answered(account.id(), "link_sent");
            mailer.send(mails.recovery(account.email(), account.username(), token, language).asReserved());
            return;
        }
        Optional<Account> googleOnly = known.stream().filter(account -> account.active() && !account.hasPassword())
                .findFirst();
        if (googleOnly.isPresent()) {
            answered(googleOnly.get().id(), "google_only");
            mailer.send(mails.recoveryGoogle(googleOnly.get().email(), googleOnly.get(), language));
            return;
        }
        log.atInfo().addKeyValue("outcome", known.isEmpty() ? "no_account" : "not_recoverable")
                .log("password_recovery.answered");
    }

    /**
     * Checks a link without using it: {@code request.recovery_invalid} when it is malformed, unknown, expired, used, or
     * older than the account's last change.
     */
    public void check(String token) {
        requireOpen();
        usable(token);
    }

    /**
     * Sets a new password with a link (see the class) and starts a session for the account. The password rules first
     * ({@code request.password_too_short}, {@code request.password_too_long}, {@code request.password_too_simple},
     * {@code request.password_breached}): the link stays usable. A link that cannot be used: {@code request.recovery_invalid}.
     */
    public Sessions.Grant reset(String token, String password) {
        requireOpen();
        if (!Tokens.wellFormed(token)) {
            throw invalid("malformed");
        }
        String checked = passwords.checked(password);
        RecoveryStore.Recovery link = usable(token);
        UUID accountId = link.accountId();
        // Hashed only once the link looked usable, so a dead link never pays the Argon2 cost.
        String passwordHash = vault.hashPassword(checked);
        byte[] hash = linkHash(token);
        Optional<Account> reset = Objects.requireNonNull(OwnerContext.callAs(accountId, () -> new TransactionTemplate(transactions.getObject())
                .execute(status -> {
                    // Of two resets at once one only gets the link (GETDEL), and a change that came meanwhile (a new
                    // seal version) makes the compare-and-set fail. Redis is not part of the transaction: a reset that
                    // rolls back (a stale account, a failed audit or commit) has still used up the link, and the
                    // visitor asks for a new one.
                    Optional<RecoveryStore.Recovery> taken = links.take(hash);
                    if (taken.isEmpty() || !taken.get().equals(link)) {
                        return refused("unknown");
                    }
                    Optional<Accounts.PasswordReset> changed = accounts.resetPassword(accountId, link.sealVersion(),
                            passwordHash);
                    if (changed.isEmpty()) {
                        status.setRollbackOnly();
                        return refused("account_changed");
                    }
                    Account account = changed.get().account();
                    Map<String, Object> details = Map.of("sealVersion", account.sealVersion());
                    if (changed.get().wasUnconfirmed()) {
                        confirmations.deleteByAccount(accountId);
                        audit.appendBy(accountId, SignUp.AUDIT_CONFIRMED, accountId, details);
                    }
                    audit.appendBy(accountId, AUDIT_PASSWORD_RESET, accountId, details);
                    return Optional.of(account);
                })), "a reset decides");
        if (reset.isEmpty()) {
            throw new ApiException(AccountProblems.RECOVERY_INVALID);
        }
        int ended = sessions.endAll(accountId, SESSION_END_REASON);
        // The owner proved the address (Story 8.5): a lock on the account or its logins no longer holds them back.
        guard.accountReset(reset.get());
        log.atInfo().addKeyValue("accountId", accountId).addKeyValue("sealVersion", reset.get().sealVersion())
                .addKeyValue("sessionsEnded", ended).log("password_recovery.reset");
        return sessions.start(firstAdministrator.considered(reset.get()), SignInMethod.PASSWORD);
    }

    /** The link of a token, when it can still be used: present, and its account recoverable at the same seal version. */
    private RecoveryStore.Recovery usable(String token) {
        if (!Tokens.wellFormed(token)) {
            throw invalid("malformed");
        }
        RecoveryStore.Recovery link = links.find(linkHash(token)).orElseThrow(() -> invalid("unknown"));
        Optional<Account> account = accounts.byId(link.accountId());
        if (account.isEmpty() || !recoverable(account.get())) {
            throw invalid("account_not_recoverable");
        }
        if (account.get().sealVersion() != link.sealVersion()) {
            throw invalid("account_changed");
        }
        return link;
    }

    /** An account a link may be sent for and used on: it has a password and is active or unconfirmed. */
    private static boolean recoverable(Account account) {
        return account.hasPassword() && (account.active() || Account.STATE_UNCONFIRMED.equals(account.state()));
    }

    private static void answered(UUID accountId, String outcome) {
        log.atInfo().addKeyValue("accountId", accountId).addKeyValue("outcome", outcome).log("password_recovery.answered");
    }

    private void requireOpen() {
        if (!signUp.open()) {
            throw new ApiException(AccountProblems.SIGN_UP_CLOSED);
        }
    }

    private byte[] linkHash(String token) {
        return vault.tokenHash(TOKEN_PURPOSE, token);
    }

    private static ApiException invalid(String reason) {
        refused(reason);
        return new ApiException(AccountProblems.RECOVERY_INVALID);
    }

    private static Optional<Account> refused(String reason) {
        log.atInfo().addKeyValue("reason", reason).log("password_recovery.refused");
        return Optional.empty();
    }
}
