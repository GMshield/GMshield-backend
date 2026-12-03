package io.github.gmshield.accounts.service;

import io.github.gmshield.audit.service.AuditLog;
import io.github.gmshield.shared.service.OwnerContext;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * An administrator blocks and unblocks an account (Story 9.7). One transaction under the lock of tier changes: the actor
 * is checked again, the state changes at the next seal version and the change is audited; if any part fails, nothing
 * changes. Nothing else of the account changes: its library, and the work it started, stay as they are.
 */
@Service
public class AccountBlocks {

    static final String AUDIT_BLOCKED = "account.blocked";
    static final String AUDIT_UNBLOCKED = "account.unblocked";
    private static final String REFUSED = "account.block_refused";
    private static final String END_REASON_BLOCKED = "account_blocked";
    private static final String END_REASON_UNBLOCKED = "account_unblocked";
    private static final Logger log = LoggerFactory.getLogger(AccountBlocks.class);

    private final Accounts accounts;
    private final Sessions sessions;
    private final AuditLog audit;
    private final ObjectProvider<PlatformTransactionManager> transactions;

    AccountBlocks(Accounts accounts, Sessions sessions, AuditLog audit,
                  ObjectProvider<PlatformTransactionManager> transactions) {
        this.accounts = accounts;
        this.sessions = sessions;
        this.audit = audit;
        this.transactions = transactions;
    }

    /**
     * Blocks an active account and ends its sessions. A blocked one stays as it is. {@code request.not_found} when the
     * actor is no longer an administrator or there is no such account; {@code request.account_allowlisted} for an account
     * on the allowlist; {@code request.account_not_eligible} in any other state, or when the account changed meanwhile.
     */
    public void block(UUID actorId, UUID accountId) {
        boolean changed = inTransaction(actorId, () -> {
            Account account = AdministratorChecks.underLock(accounts, actorId, accountId, REFUSED);
            if (Account.STATE_BLOCKED.equals(account.state())) {
                return false;
            }
            AdministratorChecks.requireNotAllowlisted(account, actorId, REFUSED);
            Account blocked = accounts.block(accountId, account.sealVersion())
                    .orElseThrow(() -> AdministratorChecks.notEligible(REFUSED, actorId, accountId));
            audit.appendBy(actorId, AUDIT_BLOCKED, accountId, Map.of("sealVersion", blocked.sealVersion()));
            return true;
        });
        if (changed) {
            endSessions(accountId, END_REASON_BLOCKED);
        }
    }

    /**
     * Unblocks a blocked account, on the allowlist or not, with no session from before. An active one stays as it is.
     * Otherwise as {@link #block}.
     */
    public void unblock(UUID actorId, UUID accountId) {
        boolean changed = inTransaction(actorId, () -> {
            Account account = AdministratorChecks.underLock(accounts, actorId, accountId, REFUSED);
            if (account.active()) {
                return false;
            }
            Account unblocked = accounts.unblock(accountId, account.sealVersion())
                    .orElseThrow(() -> AdministratorChecks.notEligible(REFUSED, actorId, accountId));
            audit.appendBy(actorId, AUDIT_UNBLOCKED, accountId, Map.of("sealVersion", unblocked.sealVersion()));
            // Also before the commit: an active account refuses no old session, so without Redis it stays blocked.
            sessions.endAll(accountId, END_REASON_UNBLOCKED);
            return true;
        });
        if (changed) {
            endSessions(accountId, END_REASON_UNBLOCKED);
        }
    }

    private boolean inTransaction(UUID actorId, BooleanSupplier change) {
        return OwnerContext.callAs(actorId, () -> Boolean.TRUE.equals(
                new TransactionTemplate(transactions.getObject()).execute(status -> change.getAsBoolean())));
    }

    /** After the commit; a failure (Redis out of reach) is logged. */
    private void endSessions(UUID accountId, String reason) {
        try {
            sessions.endAll(accountId, reason);
        } catch (RuntimeException failure) {
            log.atWarn().addKeyValue("accountId", accountId).addKeyValue("errorType", failure.getClass().getName())
                    .log("account.sessions_not_ended");
        }
    }
}
