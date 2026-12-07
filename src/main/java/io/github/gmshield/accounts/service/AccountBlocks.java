package io.github.gmshield.accounts.service;

import io.github.gmshield.audit.service.AuditLog;
import io.github.gmshield.shared.service.OwnerContext;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * An administrator blocks and unblocks an account (Story 9.7), and the application blocks one for 24 hours by itself
 * (Story 9.8), which ends by itself ({@link #current}, {@link #endDue}) unless an administrator lifts it or makes it
 * permanent ({@link #keep}). One transaction under the lock of tier changes: the actor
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
    static final String AUDIT_BLOCKED_AUTOMATICALLY = "account.blocked_automatically";
    static final String AUDIT_BLOCK_ENDED = "account.block_ended";
    static final String AUDIT_BLOCK_KEPT = "account.block_kept";
    private static final String END_REASON_BLOCK_ENDED = "account_block_ended";
    private static final String SEAL_VERSION = "sealVersion";
    private static final Logger log = LoggerFactory.getLogger(AccountBlocks.class);

    private final Accounts accounts;
    private final Sessions sessions;
    private final AuditLog audit;
    private final AutomaticBlocks automatic;
    private final ObjectProvider<AccountCounters> counters;
    private final ObjectProvider<PlatformTransactionManager> transactions;
    private final Clock clock;

    AccountBlocks(Accounts accounts, Sessions sessions, AuditLog audit, AutomaticBlocks automatic,
                  ObjectProvider<AccountCounters> counters, ObjectProvider<PlatformTransactionManager> transactions,
                  ObjectProvider<Clock> clock) {
        this.accounts = accounts;
        this.sessions = sessions;
        this.audit = audit;
        this.automatic = automatic;
        this.counters = counters;
        this.transactions = transactions;
        this.clock = clock.getIfAvailable(Clock::systemUTC);
    }

    /**
     * Blocks an active account and ends its sessions. One blocked automatically is kept blocked ({@link #keep}); one
     * blocked without an end stays as it is. {@code request.not_found} when the
     * actor is no longer an administrator or there is no such account; {@code request.account_allowlisted} for an account
     * on the allowlist; {@code request.account_not_eligible} in any other state, or when the account changed meanwhile.
     */
    public void block(UUID actorId, UUID accountId) {
        boolean changed = inTransaction(actorId, () -> {
            Account account = AdministratorChecks.underLock(accounts, actorId, accountId, REFUSED);
            if (Account.STATE_BLOCKED.equals(account.state())) {
                keepBlocked(actorId, account);
                return false;
            }
            AdministratorChecks.requireNotAllowlisted(account, actorId, REFUSED);
            Account blocked = accounts.block(accountId, account.sealVersion())
                    .orElseThrow(() -> AdministratorChecks.notEligible(REFUSED, actorId, accountId));
            audit.appendBy(actorId, AUDIT_BLOCKED, accountId, Map.of(SEAL_VERSION, blocked.sealVersion()));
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
            audit.appendBy(actorId, AUDIT_UNBLOCKED, accountId, Map.of(SEAL_VERSION, unblocked.sealVersion()));
            automatic.remove(accountId);
            counters.getObject().clear(accountId);
            // Also before the commit: an active account refuses no old session, so without Redis it stays blocked.
            sessions.endAll(accountId, END_REASON_UNBLOCKED);
            return true;
        });
        if (changed) {
            endSessions(accountId, END_REASON_UNBLOCKED);
        }
    }

    /**
     * Makes an automatic block permanent (Story 9.8): its end goes, and the account is sealed again. One blocked without
     * an end stays as it is. Otherwise as {@link #block}.
     */
    public void keep(UUID actorId, UUID accountId) {
        inTransaction(actorId, () -> {
            Account account = AdministratorChecks.underLock(accounts, actorId, accountId, REFUSED);
            keepBlocked(actorId, account);
            return true;
        });
    }

    private void keepBlocked(UUID actorId, Account account) {
        if (Account.STATE_BLOCKED.equals(account.state()) && automatic.of(account).isEmpty()) {
            return;
        }
        AdministratorChecks.requireNotAllowlisted(account, actorId, REFUSED);
        UUID accountId = account.id();
        Account kept = accounts.keepBlocked(accountId, account.sealVersion())
                .orElseThrow(() -> AdministratorChecks.notEligible(REFUSED, actorId, accountId));
        automatic.remove(accountId);
        audit.appendBy(actorId, AUDIT_BLOCK_KEPT, accountId, Map.of(SEAL_VERSION, kept.sealVersion()));
    }

    /**
     * Blocks an ordinary, active account for 24 hours (Story 9.8), in a transaction of its own: it may follow a
     * transaction that has only just ended. Nothing changes for any other account, so of two at once one blocks. Its
     * sessions end after the commit.
     */
    public void blockAutomatically(UUID accountId, AutomaticBlock.Reason reason) {
        boolean changed = Boolean.TRUE.equals(asAccount(accountId, () -> inNewTransaction(() -> {
            accounts.lockAllowlist();
            Optional<Account> blocked = accounts.byId(accountId)
                    .filter(account -> account.active() && Account.TIER_ORDINARY.equals(account.tier()))
                    .flatMap(account -> accounts.block(accountId, account.sealVersion()));
            if (blocked.isEmpty()) {
                return false;
            }
            int sealVersion = blocked.get().sealVersion();
            AutomaticBlock block = automatic.start(accountId, sealVersion, reason, now());
            audit.append(AUDIT_BLOCKED_AUTOMATICALLY, accountId, details(block, sealVersion));
            return true;
        })));
        if (changed) {
            endSessions(accountId, END_REASON_BLOCKED);
        }
    }

    /** The account as it is now, after ending its automatic block if that is due. For a sign-in, before it judges the state. */
    Account current(Account account) {
        return due(account) ? end(account.id()).orElse(account) : account;
    }

    /** When the account's block ends by itself; empty when it does not. */
    Optional<Instant> endOf(Account account) {
        return automatic.of(account).map(AutomaticBlock::endsAt);
    }

    /** Ends every automatic block that is due; a failure of one is logged and the others go on. */
    public void endDue() {
        for (UUID accountId : automatic.due(now())) {
            try {
                end(accountId);
            } catch (RuntimeException failure) {
                log.atWarn().addKeyValue("accountId", accountId)
                        .addKeyValue("errorType", failure.getClass().getName()).log("account.block_not_ended");
            }
        }
    }

    private boolean due(Account account) {
        return automatic.of(account).filter(block -> !now().isBefore(block.endsAt())).isPresent();
    }

    /** Ends the account's block if it is due, and answers the account as it then is; empty when it is gone. */
    private Optional<Account> end(UUID accountId) {
        return asAccount(accountId, () -> inNewTransaction(() -> {
            accounts.lockAllowlist();
            Optional<Account> found = accounts.byId(accountId);
            if (found.isEmpty() || !due(found.get())) {
                return found;
            }
            Optional<Account> active = accounts.unblock(accountId, found.get().sealVersion());
            if (active.isEmpty()) {
                return found;
            }
            automatic.remove(accountId);
            audit.append(AUDIT_BLOCK_ENDED, accountId, Map.of(SEAL_VERSION, active.get().sealVersion()));
            // Before the commit: without Redis the account stays blocked, and a session that starts after it stays.
            counters.getObject().clear(accountId);
            sessions.endAll(accountId, END_REASON_BLOCK_ENDED);
            return active;
        }));
    }

    private static Map<String, Object> details(AutomaticBlock block, int sealVersion) {
        Map<String, Object> details = new HashMap<>();
        details.put(SEAL_VERSION, sealVersion);
        details.put("kind", block.kind());
        details.put("count", block.count());
        details.put("endsAt", block.endsAt().toEpochMilli());
        List<AutomaticBlock.Event> events = block.events();
        for (int index = 0; index < events.size(); index++) {
            details.put("event" + (index + 1), events.get(index).at().toEpochMilli());
        }
        if (AutomaticBlock.KIND_LIMIT.equals(block.kind()) && !events.isEmpty()) {
            details.put("limit", events.getLast().limit());
        }
        return details;
    }

    private <T> T inNewTransaction(Supplier<T> work) {
        TransactionTemplate template = new TransactionTemplate(transactions.getObject());
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return Objects.requireNonNull(template.execute(status -> work.get()), "a block decides");
    }

    /** Work as the account, which may be the bound owner already. */
    private static <T> T asAccount(UUID accountId, Supplier<T> work) {
        return OwnerContext.current().isPresent() ? work.get() : OwnerContext.callAs(accountId, work::get);
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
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
