package io.github.gmshield.accounts.service;

import io.github.gmshield.audit.service.AuditLog;
import io.github.gmshield.library.service.AccountRemoval;
import io.github.gmshield.library.service.SystemDeletion;
import io.github.gmshield.shared.service.OwnerContext;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Deleting one's own account (Story 8.7 part A; LGPD's right to erasure), or another one as an administrator (Story 9.7),
 * owned by {@code accounts}: there is no grace period and no undo.
 *
 * <ul>
 *   <li>{@link #counts}: what goes, for the confirmation dialog, through {@link SystemDeletion#previewAccount}.</li>
 *   <li>{@link #delete} and {@link #deleteBy}: the caller has checked a fresh sign-in ({@link Sessions#freshAccount},
 *       {@link Sessions#requireFresh}). In one transaction, as the account and under the lock of tier changes: it becomes
 *       {@code deleting} at the next seal version with its username, email and Google-id
 *       fingerprints freed ({@link Accounts#markDeleting}), the deletion is recorded and started
 *       ({@link SystemDeletion#deleteAccount}: its jobs cancelled, its export stopped), {@code account.deletion_requested}
 *       ({@code {sealVersion}}) is audited, and last the ledger's pending line is written and forced to disk. After the
 *       commit every session of the account ends and the ledger's confirmed line is written. From the commit, every
 *       session check and sign-in refuses the account, and a sign-up may take its username and address.</li>
 *   <li>{@link #replay}: at each start, each account the ledger confirms that still exists and is not {@code deleting}
 *       (a restore brought it back) is made {@code deleting} again with its deletion recorded, as at a confirmation,
 *       audited as {@code account.deletion_replayed}.</li>
 *   <li>{@link #removeAccount}: the last step of the deletion's pass, the account's row.</li>
 * </ul>
 *
 * Audit entries stay: they hold ids only. Logs carry ids and counts only.
 */
@Service
public class AccountDeletion implements AccountRemoval {

    static final String AUDIT_REQUESTED = "account.deletion_requested";
    static final String AUDIT_REPLAYED = "account.deletion_replayed";
    static final String SESSION_END_REASON = "account_deleted";
    private static final String REFUSED = "account.deletion_refused";
    private static final Logger log = LoggerFactory.getLogger(AccountDeletion.class);

    private final Accounts accounts;
    private final Sessions sessions;
    private final AuditLog audit;
    private final SystemDeletion deletion;
    private final DeletionLedger ledger;
    private final ObjectProvider<PlatformTransactionManager> transactions;
    private final Clock clock;

    @SuppressWarnings("java:S107") // the collaborators of one flow, each used by it
    AccountDeletion(Accounts accounts, Sessions sessions, AuditLog audit, SystemDeletion deletion, DeletionLedger ledger,
                    ObjectProvider<PlatformTransactionManager> transactions, ObjectProvider<Clock> clock) {
        this.accounts = accounts;
        this.sessions = sessions;
        this.audit = audit;
        this.deletion = deletion;
        this.ledger = ledger;
        this.transactions = transactions;
        this.clock = clock.getIfAvailable(Clock::systemUTC);
    }

    /** What goes with the bound owner's account, for the confirmation dialog. */
    public SystemDeletion.AccountCounts counts() {
        return deletion.previewAccount();
    }

    /**
     * Deletes the signed-in account, as the class says. {@code request.last_administrator} (Story 9.7) when it is on the
     * allowlist and no other active, confirmed administrator would be left; {@code session.renewal_required} when another
     * change of the account came first. Nothing changes then.
     */
    public void delete(Account account) {
        UUID accountId = account.id();
        deleteAs(accountId, accountId, () -> {
            accounts.lockAllowlist();
            boolean allowlisted = accounts.byId(accountId)
                    .filter(current -> Account.TIER_ALLOWLISTED.equals(current.tier())).isPresent();
            if (allowlisted && !AdministratorChecks.anotherAdministrator(accounts, accountId)) {
                throw AdministratorChecks.refused(REFUSED, "last_administrator", AccountProblems.LAST_ADMINISTRATOR,
                        accountId, accountId);
            }
            return Optional.of(accounts.markDeleting(accountId, OptionalInt.of(account.sealVersion()))
                    .orElseThrow(() -> AdministratorChecks.refused(REFUSED, "account_changed",
                            AccountProblems.RENEWAL_REQUIRED, accountId, accountId)));
        });
    }

    /**
     * An administrator deletes another account (Story 9.7), as the class says; the caller has checked the actor's fresh
     * sign-in. One being deleted stays as it is. {@code request.not_found} when the actor is no longer an administrator or
     * there is no such account; {@code request.account_allowlisted} for an account on the allowlist;
     * {@code request.account_not_eligible} when another change of the account came first. Nothing changes then.
     */
    public void deleteBy(UUID actorId, UUID accountId) {
        deleteAs(actorId, accountId, () -> {
            Account account = AdministratorChecks.underLock(accounts, actorId, accountId, REFUSED);
            if (Account.STATE_DELETING.equals(account.state())) {
                return Optional.empty();
            }
            AdministratorChecks.requireNotAllowlisted(account, actorId, REFUSED);
            return Optional.of(accounts.markDeleting(accountId, OptionalInt.of(account.sealVersion()))
                    .orElseThrow(() -> AdministratorChecks.notEligible(REFUSED, actorId, accountId)));
        });
    }

    /** The deletion that {@code mark} starts, as the account; nothing when it answers empty. */
    private void deleteAs(UUID actorId, UUID accountId, Supplier<Optional<Account>> mark) {
        Instant now = now();
        Optional<Account> marked = Objects.requireNonNull(OwnerContext.callAs(accountId,
                () -> new TransactionTemplate(transactions.getObject()).execute(status -> {
                    Optional<Account> done = mark.get();
                    if (done.isEmpty()) {
                        return done;
                    }
                    deletion.deleteAccount();
                    audit.appendBy(actorId, AUDIT_REQUESTED, accountId,
                            Map.of("sealVersion", done.get().sealVersion()));
                    // Last: a pending line whose transaction then fails is skipped by the replay.
                    ledger.pending(accountId, now);
                    return done;
                })), "a deletion decides");
        if (marked.isEmpty()) {
            return;
        }
        int ended = endSessions(accountId);
        confirmInLedger(accountId, now);
        log.atInfo().addKeyValue("actorId", actorId).addKeyValue("accountId", accountId)
                .addKeyValue("sealVersion", marked.get().sealVersion()).addKeyValue("sessionsEnded", ended)
                .log("account.deletion_requested");
    }

    /**
     * Ends every session of the committed deletion's account; a failure (Redis out of reach) is logged and answers -1:
     * the sessions are refused anyway, the account being {@code deleting} at a higher seal version.
     */
    private int endSessions(UUID accountId) {
        try {
            return sessions.endAll(accountId, SESSION_END_REASON);
        } catch (RuntimeException failure) {
            log.atWarn().addKeyValue("accountId", accountId).addKeyValue("errorType", failure.getClass().getName())
                    .log("account.sessions_not_ended");
            return -1;
        }
    }

    /** The ledger's confirmed line; a failure is logged, and the next start's replay writes it. */
    private void confirmInLedger(UUID accountId, Instant at) {
        try {
            ledger.confirmed(accountId, at);
        } catch (RuntimeException failure) {
            log.atError().addKeyValue("accountId", accountId).addKeyValue("errorType", failure.getClass().getName())
                    .log("account.ledger_not_confirmed");
        }
    }

    /**
     * The replay at start (see the class); never fails the start. It runs before {@link FirstAdministrator}, which must
     * not grant an account that a restore brought back.
     */
    @EventListener(ApplicationReadyEvent.class)
    @Order(0)
    void replayAtStart() {
        try {
            replay();
        } catch (RuntimeException failure) {
            log.atWarn().addKeyValue("errorType", failure.getClass().getName()).log("account.ledger_replay_failed");
        }
    }

    /**
     * Replays the ledger, as the class says: answers how many accounts it made {@code deleting} again. One account's
     * failure is logged and the others go on.
     */
    public int replay() {
        int replayed = 0;
        int listed = 0;
        for (DeletionLedger.Entry entry : ledger.entries()) {
            listed++;
            try {
                replayed += replayOne(entry) ? 1 : 0;
            } catch (RuntimeException failure) {
                log.atWarn().addKeyValue("accountId", entry.accountId())
                        .addKeyValue("errorType", failure.getClass().getName()).log("account.deletion_replay_failed");
            }
        }
        log.atInfo().addKeyValue("listed", listed).addKeyValue("replayed", replayed).log("account.ledger_replayed");
        return replayed;
    }

    private boolean replayOne(DeletionLedger.Entry entry) {
        UUID accountId = entry.accountId();
        Optional<Account> found = accounts.byId(accountId);
        boolean committed = found.isEmpty() || Account.STATE_DELETING.equals(found.get().state());
        if (committed) {
            // Gone or deleting: nothing to do but the confirmed line a failed write may have left out.
            if (!entry.confirmed()) {
                confirmInLedger(accountId, now());
            }
            return false;
        }
        if (!entry.confirmed()) {
            // Its confirmation never committed: the account stays as it is.
            log.atInfo().addKeyValue("accountId", accountId).log("account.ledger_pending_skipped");
            return false;
        }
        Optional<Account> marked = Objects.requireNonNull(OwnerContext.callAs(accountId,
                () -> new TransactionTemplate(transactions.getObject()).execute(status -> {
                    Optional<Account> done = accounts.markDeleting(accountId, OptionalInt.empty());
                    if (done.isEmpty()) {
                        status.setRollbackOnly();
                        return done;
                    }
                    deletion.deleteAccount();
                    audit.append(AUDIT_REPLAYED, accountId, Map.of("sealVersion", done.get().sealVersion()));
                    return done;
                })), "a replay decides");
        if (marked.isEmpty()) {
            return false;
        }
        int ended = endSessions(accountId);
        log.atInfo().addKeyValue("accountId", accountId).addKeyValue("sessionsEnded", ended)
                .log("account.deletion_replayed");
        return true;
    }

    /** What {@link #ledgerApplied} found: how many accounts the ledger confirms, and those still neither deleting nor gone. */
    public record LedgerCheck(int confirmed, List<UUID> notApplied) {
        public LedgerCheck {
            notApplied = List.copyOf(notApplied);
        }
    }

    /**
     * The restore check (Story 10.6 part B): whether every account the ledger confirms is {@code deleting} or gone, as
     * the replay at start leaves them. Reads the stored state only, so an account whose seal fails (one the replay could
     * not open) counts by its row. Reads only; a ledger that cannot be read throws.
     */
    public LedgerCheck ledgerApplied() {
        int confirmed = 0;
        List<UUID> notApplied = new ArrayList<>();
        for (DeletionLedger.Entry entry : ledger.entries()) {
            if (!entry.confirmed()) {
                continue;
            }
            confirmed++;
            Optional<String> state = accounts.storedState(entry.accountId());
            if (state.isPresent() && !Account.STATE_DELETING.equals(state.get())) {
                notApplied.add(entry.accountId());
            }
        }
        return new LedgerCheck(confirmed, notApplied);
    }

    @Override
    public void removeAccount(UUID accountId) {
        accounts.remove(accountId);
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}
