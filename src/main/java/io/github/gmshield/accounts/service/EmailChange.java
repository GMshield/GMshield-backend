package io.github.gmshield.accounts.service;

import io.github.gmshield.accounts.data.EmailChangeStore;
import io.github.gmshield.audit.service.AuditLog;
import io.github.gmshield.library.service.Language;
import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.shared.service.ApiProblem;
import io.github.gmshield.shared.service.OwnerContext;
import io.github.gmshield.vault.service.Vault;
import java.time.Duration;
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
 * A change of the email address while signed in (Story 8.4 part B). It takes effect only when a link mailed to the new
 * address is confirmed.
 *
 * <p>A request, in this order: an account with a Google id keeps the address Google gives it
 * ({@code request.email_managed_by_google}); an administrator keeps its address too ({@code request.account_allowlisted},
 * F15: with its password alone it could otherwise move to a Google address and administer through Google there); the
 * 8.1 address check ({@code request.email_invalid}); the address the
 * account has now, compared without case ({@code request.email_unchanged}); the current password, one Argon2 verify
 * whatever the case ({@code request.current_password_wrong}). Then the same answer whatever happens next: a free
 * address gets a link; an address another account holds gets a mail that says someone asked to move an account to it
 * and nothing changed, with no link, so the answer
 * says nothing about who has an account; a mail that cannot be sent is logged as {@code mail.failed} after the answer.
 *
 * <p>A link is 32 random bytes; only its keyed hash ({@code vault.tokenHash("email-change", token)}) is kept, in Redis
 * for {@link #LINK_LIFETIME}, beside the account id, its seal version then and the new address encrypted for the
 * account. A newer request replaces it, and any change of the account (a seal-version rise) kills it. Checking a link
 * changes nothing. A confirmation, in one transaction as the account: takes the link ({@code GETDEL}: it works once,
 * even when the transaction then rolls back), checks again that no other account holds the address, replaces the
 * address and its fingerprint at the next seal version (a compare-and-set) and audits {@code account.email_changed}
 * ({@code {sealVersion}}). After the commit a notice goes to the old address, in the account's stored language else the
 * request's; a notice that cannot be sent is logged as {@code mail.failed} and changes nothing. Sessions are not ended: they renew
 * under the new seal version. Story 8.5: once the day total of mails is reached, a request that passed the
 * three checks above is refused before the current password ({@code request.mail_limit}), and the current password's tries count on the account's key of the {@link Guard}
 * ({@code request.too_many_attempts}); the mails are limited per address by the {@link GuardedMailer}.
 */
@Service
public class EmailChange {

    public static final Duration LINK_LIFETIME = Duration.ofHours(24);
    static final String TOKEN_PURPOSE = "email-change";
    static final String AUDIT_EMAIL_CHANGED = "account.email_changed";
    private static final Logger log = LoggerFactory.getLogger(EmailChange.class);

    private final Accounts accounts;
    private final EmailChangeStore links;
    private final AccountMails mails;
    private final Mailer mailer;
    private final AuditLog audit;
    private final Vault vault;
    private final ObjectProvider<PlatformTransactionManager> transactions;
    private final Guard guard;
    private final FirstAdministrator firstAdministrator;

    @SuppressWarnings("java:S107") // the collaborators of one flow, each used by it
    EmailChange(Accounts accounts, EmailChangeStore links, AccountMails mails, Mailer mailer, AuditLog audit, Vault vault,
                ObjectProvider<PlatformTransactionManager> transactions, Guard guard,
                FirstAdministrator firstAdministrator) {
        this.accounts = accounts;
        this.links = links;
        this.mails = mails;
        this.mailer = mailer;
        this.audit = audit;
        this.vault = vault;
        this.transactions = transactions;
        this.guard = guard;
        this.firstAdministrator = firstAdministrator;
    }

    /**
     * A request to move the signed-in account to {@code email} (see the class). {@code languageTag} is the interface's
     * language, the mail's; blank is pt-BR, a tag not offered {@code request.invalid}, checked after the refusals above.
     */
    public void request(Account account, String email, String currentPassword, String languageTag) {
        UUID accountId = account.id();
        if (account.googleId() != null) {
            throw refused(accountId, "google", AccountProblems.EMAIL_MANAGED_BY_GOOGLE);
        }
        if (account.administrator()) {
            // F15: an administrator without Google keeps its address, else its password alone could move it to a Google
            // address and Google sign-in there would link that identity and administer.
            throw refused(accountId, "administrator", AccountProblems.ACCOUNT_ALLOWLISTED);
        }
        String address = email == null ? "" : email.strip();
        if (!SignUp.validAddress(address)) {
            throw refused(accountId, "email_invalid", AccountProblems.EMAIL_INVALID);
        }
        if (lower(address).equals(lower(account.email()))) {
            throw refused(accountId, "email_unchanged", AccountProblems.EMAIL_UNCHANGED);
        }
        // The day total of mails (Story 8.5), before the current password and any lookup of the new address.
        guard.checkMailDay();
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
        Language language = language(languageTag);
        Optional<Account> holder = holder(address, accountId);
        if (holder.isPresent()) {
            answered(accountId, "address_held");
            mailer.send(mails.emailChangeTaken(address, holder.get().username(), language));
            return;
        }
        if (!guard.mayMail(address, OutgoingMail.EMAIL_CHANGE)) {
            // Held back (Story 8.5): no new link, so the last one sent keeps working.
            answered(accountId, "held");
            return;
        }
        String token = Tokens.newToken();
        links.save(linkHash(token), new EmailChangeStore.EmailChange(accountId, account.sealVersion(),
                accounts.encryptEmailChange(accountId, address)), LINK_LIFETIME);
        answered(accountId, "link_sent");
        mailer.send(mails.emailChange(address, account.username(), token, language).asReserved());
    }

    /**
     * Checks a link without using it: {@code request.email_change_invalid} when it is malformed, unknown, expired, used,
     * replaced, or older than the account's last change.
     */
    public void check(String token) {
        usable(token);
    }

    /**
     * Confirms a link (see the class): the account moves to the link's address. {@code request.email_change_invalid}
     * when the link cannot be used or another account holds the address now; nothing changes then. {@code languageTag}
     * is the notice's language when the account stored none; blank is pt-BR, a tag not offered {@code request.invalid}.
     */
    public void confirm(String token, String languageTag) {
        Language requestLanguage = language(languageTag);
        EmailChangeStore.EmailChange link = usable(token);
        UUID accountId = link.accountId();
        byte[] hash = linkHash(token);
        Optional<Accounts.EmailChanged> confirmed = Objects.requireNonNull(OwnerContext.callAs(accountId,
                () -> new TransactionTemplate(transactions.getObject()).execute(status -> {
                    // Of two confirmations at once one only gets the link (GETDEL), and a change that came meanwhile
                    // (a new seal version) makes the compare-and-set fail. Redis is not part of the transaction: a
                    // confirmation that rolls back has still used up the link, and the user asks for a new one.
                    Optional<EmailChangeStore.EmailChange> taken = links.take(hash);
                    if (taken.isEmpty() || !taken.get().equals(link)) {
                        return refused("unknown");
                    }
                    String address = accounts.decryptEmailChange(accountId, link.email());
                    if (holder(address, accountId).isPresent()) {
                        return refused("address_held");
                    }
                    Optional<Accounts.EmailChanged> changed = accounts.changeEmail(accountId, link.sealVersion(), address);
                    if (changed.isEmpty()) {
                        status.setRollbackOnly();
                        return refused("account_changed");
                    }
                    audit.appendBy(accountId, AUDIT_EMAIL_CHANGED, accountId,
                            Map.of("sealVersion", changed.get().account().sealVersion()));
                    return changed;
                })), "a confirmation decides");
        if (confirmed.isEmpty()) {
            throw new ApiException(AccountProblems.EMAIL_CHANGE_INVALID);
        }
        Account after = confirmed.get().account();
        log.atInfo().addKeyValue("accountId", accountId).addKeyValue("sealVersion", after.sealVersion())
                .log("email_change.confirmed");
        firstAdministrator.considered(after);
        Language language = after.language() == null ? requestLanguage
                : Language.fromTag(after.language()).orElse(requestLanguage);
        mailer.send(mails.emailChanged(confirmed.get().previousEmail(), after.username(), language));
    }

    /** The link of a token, when it can still be used: present, and its account changeable at the same seal version. */
    private EmailChangeStore.EmailChange usable(String token) {
        if (!Tokens.wellFormed(token)) {
            throw invalid("malformed");
        }
        EmailChangeStore.EmailChange link = links.find(linkHash(token)).orElseThrow(() -> invalid("unknown"));
        Optional<Account> account = accounts.byId(link.accountId());
        if (account.isEmpty() || !changeable(account.get())) {
            throw invalid("account_not_changeable");
        }
        if (account.get().sealVersion() != link.sealVersion()) {
            throw invalid("account_changed");
        }
        return link;
    }

    /** Another account at the address, compared without case, if one exists. */
    private Optional<Account> holder(String address, UUID accountId) {
        String wanted = lower(address);
        return accounts.byEmail(address).stream()
                .filter(other -> !other.id().equals(accountId) && lower(other.email()).equals(wanted))
                .findFirst();
    }

    /** An account whose address may change: active, with a password and no Google id. */
    private static boolean changeable(Account account) {
        return account.active() && account.hasPassword() && account.googleId() == null;
    }

    private byte[] linkHash(String token) {
        return vault.tokenHash(TOKEN_PURPOSE, token);
    }

    private static Language language(String tag) {
        return tag == null || tag.isBlank() ? Language.DEFAULT
                : Language.fromTag(tag).orElseThrow(() -> new ApiException(ApiProblem.forStatus(400)));
    }

    private static String lower(String value) {
        return value.toLowerCase(Locale.ROOT);
    }

    private static void answered(UUID accountId, String outcome) {
        log.atInfo().addKeyValue("accountId", accountId).addKeyValue("outcome", outcome).log("email_change.requested");
    }

    private static ApiException refused(UUID accountId, String reason, ApiProblem problem) {
        log.atInfo().addKeyValue("accountId", accountId).addKeyValue("reason", reason).log("email_change.request_refused");
        return new ApiException(problem);
    }

    private static ApiException invalid(String reason) {
        refused(reason);
        return new ApiException(AccountProblems.EMAIL_CHANGE_INVALID);
    }

    private static Optional<Accounts.EmailChanged> refused(String reason) {
        log.atInfo().addKeyValue("reason", reason).log("email_change.refused");
        return Optional.empty();
    }
}
