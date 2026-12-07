package io.github.gmshield.accounts.service;

import io.github.gmshield.audit.service.AuditLog;
import io.github.gmshield.shared.service.OwnerContext;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The first administrator (Story 9.1): the account at the address of {@code GMSHIELD_FIRST_ADMINISTRATOR} joins the
 * allowlist while nobody is on it. It is tried at each start, and whenever an account becomes active or changes its
 * address, so no restart is needed. The account must be {@code active} and confirmed, and the only one at the address
 * (the decrypted addresses are compared ignoring case).
 *
 * <p>One transaction, as the account, under a lock that lets one grant run at a time: the tier changes at the next seal
 * version and {@code account.allowlisted} ({@code {source: installation}}, no actor) is audited. An administrator taken
 * off the allowlist later does not come back at a restart, because another one is on it then.
 *
 * <p>A grant that fails is logged and fails neither the start nor the sign-in; the next start tries again. No line holds
 * the address.
 *
 * <p>From F15 an administrator administers only in a session signed in with Google. When the account at the address has
 * no Google identity linked, {@code first_administrator.no_google} is logged as a warning (account id only), when it is
 * granted and at each later try: it joins the allowlist all the same, and administers once Google is linked.
 */
@Service
public class FirstAdministrator {

    static final String AUDIT_ALLOWLISTED = "account.allowlisted";
    static final String SOURCE_INSTALLATION = "installation";
    private static final Logger log = LoggerFactory.getLogger(FirstAdministrator.class);

    /** The setting's address in lower case; empty when there is none. */
    private final String wanted;
    private final Accounts accounts;
    private final AuditLog audit;
    private final ObjectProvider<PlatformTransactionManager> transactions;

    FirstAdministrator(@Value("${gmshield.first-administrator:}") String address, Accounts accounts, AuditLog audit,
                       ObjectProvider<PlatformTransactionManager> transactions) {
        this.wanted = lower(address.strip());
        this.accounts = accounts;
        this.audit = audit;
        this.transactions = transactions;
    }

    /** Tried at each start, after the deletion ledger's replay ({@link AccountDeletion}). */
    @EventListener(ApplicationReadyEvent.class)
    @Order(Ordered.LOWEST_PRECEDENCE)
    void grantAtStart() {
        if (!wanted.isEmpty()) {
            attempt();
        }
    }

    /**
     * The account after it became active or changed its address, its transaction committed: on the allowlist when it is
     * the first administrator, else as given. Never throws. The caller starts the session with what this answers.
     */
    Account considered(Account account) {
        if (wanted.isEmpty() || !lower(account.email()).equals(wanted)) {
            return account;
        }
        return attempt().filter(granted -> granted.id().equals(account.id())).orElse(account);
    }

    private Optional<Account> attempt() {
        try {
            return grant();
        } catch (RuntimeException failure) {
            // The type only: a message may quote a value.
            log.atError().addKeyValue("errorType", failure.getClass().getName()).log("first_administrator.failed");
            return Optional.empty();
        }
    }

    private Optional<Account> grant() {
        Optional<Account> found = candidate();
        if (found.isEmpty()) {
            return Optional.empty();
        }
        UUID id = found.get().id();
        return Objects.requireNonNull(OwnerContext.callAs(id, () -> new TransactionTemplate(transactions.getObject())
                .execute(status -> {
                    accounts.lockAllowlist();
                    List<Account> administrators = accounts.allowlisted();
                    if (!administrators.isEmpty()) {
                        boolean already = administrators.stream().anyMatch(account -> account.id().equals(id));
                        return already ? Optional.<Account>empty() : refused("administrator_exists");
                    }
                    // Read again under the lock: the address may have moved, or another account may have come to it.
                    Optional<Account> current = candidate();
                    if (current.isEmpty()) {
                        return Optional.<Account>empty();
                    }
                    Optional<Account> granted = current.get().id().equals(id)
                            ? accounts.allowlist(id, current.get().sealVersion()) : Optional.empty();
                    if (granted.isEmpty()) {
                        status.setRollbackOnly();
                        return refused("account_changed");
                    }
                    audit.append(AUDIT_ALLOWLISTED, id, Map.of("source", SOURCE_INSTALLATION));
                    return granted;
                })), "a grant decides").map(FirstAdministrator::withoutGoogleWarned);
    }

    /** The one account at the address when it can be granted; otherwise a line says why not. */
    private Optional<Account> candidate() {
        List<Account> matching = accounts.byEmail(wanted).stream()
                .filter(account -> lower(account.email()).equals(wanted)).toList();
        if (matching.isEmpty()) {
            return refused("no_account");
        }
        if (matching.size() > 1) {
            return refused("several_accounts");
        }
        Account account = matching.getFirst();
        if (!account.active()) {
            return refused("account_" + account.state());
        }
        if (!account.confirmed()) {
            return refused("not_confirmed");
        }
        if (account.administrator()) {
            withoutGoogleWarned(account);
            return Optional.empty();
        }
        return Optional.of(account);
    }

    /** The account, after a warning when it has no Google identity linked (F15): it cannot administer until it has. */
    private static Account withoutGoogleWarned(Account account) {
        if (account.googleId() == null) {
            log.atWarn().addKeyValue("accountId", account.id()).log("first_administrator.no_google");
        }
        return account;
    }

    private static Optional<Account> refused(String reason) {
        log.atInfo().addKeyValue("reason", reason).log("first_administrator.not_granted");
        return Optional.empty();
    }

    private static String lower(String address) {
        return address.toLowerCase(Locale.ROOT);
    }
}
