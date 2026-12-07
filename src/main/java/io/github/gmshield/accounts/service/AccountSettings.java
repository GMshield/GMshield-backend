package io.github.gmshield.accounts.service;

import io.github.gmshield.accounts.data.SignInMethod;
import io.github.gmshield.audit.service.AuditLog;
import io.github.gmshield.library.service.Language;
import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.shared.service.ApiProblem;
import io.github.gmshield.shared.service.OwnerContext;
import io.github.gmshield.vault.service.Vault;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * What a signed-in user changes on the Account page (Story 8.4 part A): the stored language and theme, and the password;
 * and the terms accepted again when their version changes (Story 10.2).
 *
 * <p>Preferences: languages {@code pt-BR} and {@code en}, themes {@code illustrated}, {@code dark} and {@code light},
 * and the first-run guidance's state {@code open}, {@code skipped} or {@code done} (Story 10.5); any other value, or a
 * change that names none, is {@code request.preference_invalid}. They are stored by id, not sealed, with no seal-version
 * rise and no audit entry; every later sign-in hands the language and theme to the frontend, and {@code /api/v1/me}
 * answers the first-run state.
 *
 * <p>A password change: an account without a password (Google only) is {@code request.password_not_set}; then the 8.1
 * rules on the new password; then the current one ({@code request.current_password_wrong}, one Argon2 verify whatever
 * the case). Then, in one transaction as the account: the hash is replaced at the next seal version (a compare-and-set,
 * {@code active} accounts only) and {@code account.password_changed} ({@code {sealVersion}}) is audited. After the
 * commit every session of the account ends and a new one starts, and a notice goes to the account's address in its
 * stored language, else the request's; a notice that cannot be sent is logged as {@code mail.failed} and changes nothing. Story
 * 8.5 limits the tries of the current password: they count on the account's own key of the {@link Guard}, and while
 * it waits a try is {@code request.too_many_attempts} (429) without a password check.
 *
 * <p>Accepting the terms: in one transaction, the current version and the time are recorded and
 * {@code account.terms_accepted} ({@code {termsVersion}}) is audited.
 */
@Service
public class AccountSettings {

    public static final Set<String> THEMES = Set.of("illustrated", "dark", "light");
    static final String AUDIT_PASSWORD_CHANGED = "account.password_changed";
    static final String AUDIT_TERMS_ACCEPTED = "account.terms_accepted";
    static final String SESSION_END_REASON = "password_changed";
    private static final Logger log = LoggerFactory.getLogger(AccountSettings.class);

    private final Accounts accounts;
    private final PasswordRules passwords;
    private final Sessions sessions;
    private final AccountMails mails;
    private final Mailer mailer;
    private final AuditLog audit;
    private final Vault vault;
    private final ObjectProvider<PlatformTransactionManager> transactions;
    private final Guard guard;
    private final Clock clock;

    @SuppressWarnings("java:S107") // the collaborators of one flow, each used by it
    AccountSettings(Accounts accounts, PasswordRules passwords, Sessions sessions, AccountMails mails, Mailer mailer,
                    AuditLog audit, Vault vault, ObjectProvider<PlatformTransactionManager> transactions, Guard guard,
                    ObjectProvider<Clock> clock) {
        this.accounts = accounts;
        this.passwords = passwords;
        this.sessions = sessions;
        this.mails = mails;
        this.mailer = mailer;
        this.audit = audit;
        this.vault = vault;
        this.transactions = transactions;
        this.guard = guard;
        this.clock = clock.getIfAvailable(Clock::systemUTC);
    }

    /**
     * Stores the language, the theme and/or the first-run state the account chose; a null leaves that one as stored.
     * None, or a value not offered: {@code request.preference_invalid}, and nothing is stored.
     */
    public void storePreferences(Account account, String language, String theme, String firstRun) {
        if ((language == null && theme == null && firstRun == null)
                || (language != null && Language.fromTag(language).isEmpty())
                || (theme != null && !THEMES.contains(theme))
                || (firstRun != null && !Account.FIRST_RUN_STATES.contains(firstRun))) {
            log.atInfo().addKeyValue("accountId", account.id()).log("account.preferences_refused");
            throw new ApiException(AccountProblems.PREFERENCE_INVALID);
        }
        accounts.storePreferences(account.id(), language, theme, firstRun);
    }

    /**
     * The signed-in account accepts the terms of use and the privacy notice at the version it was shown (Story 10.2).
     * Unticked: {@code request.terms_required}; any version but the current one: {@code request.terms_outdated}; nothing
     * is recorded then. Accepted already: nothing changes, so the first time stays.
     */
    public void acceptTerms(Account account, boolean accepted, String termsVersion) {
        if (!accepted) {
            throw new ApiException(AccountProblems.TERMS_REQUIRED);
        }
        if (!SignIn.TERMS_VERSION.equals(termsVersion)) {
            throw new ApiException(AccountProblems.TERMS_OUTDATED);
        }
        UUID accountId = account.id();
        Instant now = clock.instant();
        OwnerContext.runAs(accountId, () -> new TransactionTemplate(transactions.getObject()).executeWithoutResult(status -> {
            if (accounts.acceptTerms(accountId, SignIn.TERMS_VERSION, now)) {
                audit.appendBy(accountId, AUDIT_TERMS_ACCEPTED, accountId, Map.of("termsVersion", SignIn.TERMS_VERSION));
            }
        }));
    }

    /**
     * Changes the password of the signed-in account (see the class) and answers the new session, signed in as the session
     * that asked for the change was ({@code method}, F15).
     */
    public Sessions.Grant changePassword(Account account, SignInMethod method, String currentPassword, String newPassword,
                                         Language requestLanguage) {
        UUID accountId = account.id();
        if (!account.hasPassword()) {
            throw refused(accountId, "password_not_set", AccountProblems.PASSWORD_NOT_SET);
        }
        String checked = passwords.checked(newPassword);
        String current = currentPassword == null ? "" : currentPassword;
        // While the account waits (Story 8.5) the password is not checked, and the try does not count.
        guard.checkCurrentPassword(accountId);
        if (current.length() > SignUp.CONFIRM_PASSWORD_MAX_CHARS) {
            // Longer than any password a sign-up accepts: wrong, without spending Argon2 time on it.
            guard.currentPasswordFailed(accountId);
            throw refused(accountId, "too_long", AccountProblems.CURRENT_PASSWORD_WRONG);
        }
        if (!accounts.currentPasswordMatches(accountId, PasswordRules.normalized(current))) {
            guard.currentPasswordFailed(accountId);
            throw refused(accountId, "current_password_wrong", AccountProblems.CURRENT_PASSWORD_WRONG);
        }
        guard.currentPasswordMatched(accountId);
        String passwordHash = vault.hashPassword(checked);
        Optional<Account> changed = Objects.requireNonNull(OwnerContext.callAs(accountId,
                () -> new TransactionTemplate(transactions.getObject()).execute(status -> {
                    Optional<Account> done = accounts.changePassword(accountId, account.sealVersion(), passwordHash);
                    if (done.isEmpty()) {
                        status.setRollbackOnly();
                        return done;
                    }
                    audit.appendBy(accountId, AUDIT_PASSWORD_CHANGED, accountId,
                            Map.of("sealVersion", done.get().sealVersion()));
                    return done;
                })), "a change decides");
        if (changed.isEmpty()) {
            // Another change of the account came first (its seal version moved): the session renews, and the user
            // tries again on the account as it is now.
            throw refused(accountId, "account_changed", AccountProblems.RENEWAL_REQUIRED);
        }
        Account after = changed.get();
        int ended = sessions.endAll(accountId, SESSION_END_REASON);
        log.atInfo().addKeyValue("accountId", accountId).addKeyValue("sealVersion", after.sealVersion())
                .addKeyValue("sessionsEnded", ended).log("account_settings.password_changed");
        Sessions.Grant grant = sessions.start(after, method);
        Language language = after.language() == null ? requestLanguage
                : Language.fromTag(after.language()).orElse(requestLanguage);
        mailer.send(mails.passwordChanged(after.email(), after.username(), language));
        return grant;
    }

    private static ApiException refused(UUID accountId, String reason, ApiProblem problem) {
        log.atInfo().addKeyValue("accountId", accountId).addKeyValue("reason", reason)
                .log("account_settings.password_refused");
        return new ApiException(problem);
    }
}
