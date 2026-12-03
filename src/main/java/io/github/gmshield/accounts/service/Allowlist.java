package io.github.gmshield.accounts.service;

import io.github.gmshield.audit.service.AuditLog;
import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.shared.service.ApiProblem;
import io.github.gmshield.shared.service.OwnerContext;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * An administrator changes who is on the allowlist (Story 9.6). One transaction under the lock of tier changes: the actor
 * is checked again, the tier changes at the next seal version and the change is audited; if any part fails, nothing
 * changes. The account's sessions go on after a renewal.
 */
@Service
public class Allowlist {

    static final String AUDIT_REMOVED = "account.allowlist_removed";
    private static final Logger log = LoggerFactory.getLogger(Allowlist.class);

    private final Accounts accounts;
    private final AuditLog audit;
    private final ObjectProvider<PlatformTransactionManager> transactions;

    Allowlist(Accounts accounts, AuditLog audit, ObjectProvider<PlatformTransactionManager> transactions) {
        this.accounts = accounts;
        this.audit = audit;
        this.transactions = transactions;
    }

    /**
     * Puts the account on the allowlist. One that is on it already stays as it is. {@code request.not_found} when the
     * actor is no longer an administrator or there is no such account; {@code request.account_not_eligible} when it is
     * not active and confirmed, or changed meanwhile.
     */
    public void add(UUID actorId, UUID accountId) {
        inTransaction(actorId, () -> {
            Account account = underLock(actorId, accountId);
            if (Account.TIER_ALLOWLISTED.equals(account.tier())) {
                return;
            }
            Account changed = changed(accounts.allowlist(accountId, account.sealVersion()), actorId, accountId);
            audit.appendBy(actorId, FirstAdministrator.AUDIT_ALLOWLISTED, accountId,
                    Map.of("sealVersion", changed.sealVersion()));
        });
    }

    /**
     * Takes the account, blocked or not, off the allowlist. One that is not on it stays as it is. Refused as {@link #add}
     * when it is being deleted; {@code request.last_administrator} when no other administrator would be left.
     */
    public void remove(UUID actorId, UUID accountId) {
        inTransaction(actorId, () -> {
            Account account = underLock(actorId, accountId);
            if (Account.TIER_ORDINARY.equals(account.tier())) {
                return;
            }
            if (accounts.allowlisted().stream().noneMatch(other -> !other.id().equals(accountId)
                    && other.administrator() && other.confirmed())) {
                throw refused("last_administrator", AccountProblems.LAST_ADMINISTRATOR, actorId, accountId);
            }
            Account changed = changed(accounts.removeFromAllowlist(accountId, account.sealVersion()), actorId, accountId);
            audit.appendBy(actorId, AUDIT_REMOVED, accountId, Map.of("sealVersion", changed.sealVersion()));
        });
    }

    private void inTransaction(UUID actorId, Runnable change) {
        OwnerContext.runAs(actorId, () -> new TransactionTemplate(transactions.getObject())
                .executeWithoutResult(status -> change.run()));
    }

    /** The account as it is under the lock, after the actor was found to be an administrator still. */
    private Account underLock(UUID actorId, UUID accountId) {
        accounts.lockAllowlist();
        if (accounts.byId(actorId).filter(Account::administrator).isEmpty()) {
            throw refused("actor_not_administrator", notFound(), actorId, accountId);
        }
        return accounts.byId(accountId)
                .orElseThrow(() -> refused("no_account", notFound(), actorId, accountId));
    }

    private static Account changed(Optional<Account> change, UUID actorId, UUID accountId) {
        return change.orElseThrow(
                () -> refused("not_eligible", AccountProblems.ACCOUNT_NOT_ELIGIBLE, actorId, accountId));
    }

    private static ApiProblem notFound() {
        return ApiProblem.forStatus(HttpStatus.NOT_FOUND.value());
    }

    private static ApiException refused(String reason, ApiProblem problem, UUID actorId, UUID accountId) {
        log.atInfo().addKeyValue("actorId", actorId).addKeyValue("accountId", accountId).addKeyValue("reason", reason)
                .log("account.allowlist_refused");
        return new ApiException(problem);
    }
}
