package io.github.gmshield.accounts.service;

import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.shared.service.ApiProblem;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;

/**
 * What every change of an account by an administrator checks first (Stories 9.6 and 9.7), in the change's transaction
 * and under the lock of tier changes.
 */
final class AdministratorChecks {

    private static final Logger log = LoggerFactory.getLogger(AdministratorChecks.class);

    private AdministratorChecks() {
    }

    /**
     * The account as it is under the lock, after the actor was found to be an administrator still; otherwise, and when
     * there is no such account, {@code request.not_found}.
     */
    static Account underLock(Accounts accounts, UUID actorId, UUID accountId, String event) {
        actorUnderLock(accounts, actorId, accountId, event);
        return accounts.byId(accountId)
                .orElseThrow(() -> refused(event, "no_account", notFound(), actorId, accountId));
    }

    /** Takes the lock and refuses an actor who is not an administrator any more. */
    static void actorUnderLock(Accounts accounts, UUID actorId, UUID accountId, String event) {
        accounts.lockAllowlist();
        if (accounts.byId(actorId).filter(Account::administrator).isEmpty()) {
            throw refused(event, "actor_not_administrator", notFound(), actorId, accountId);
        }
    }

    /**
     * Whether an active, confirmed administrator other than this account exists that can administer: from F15 only one
     * with a Google identity linked counts. The caller holds the lock.
     */
    static boolean anotherAdministrator(Accounts accounts, UUID accountId) {
        return accounts.allowlisted().stream().anyMatch(other -> !other.id().equals(accountId)
                && other.administrator() && other.confirmed() && other.googleId() != null);
    }

    static ApiException notEligible(String event, UUID actorId, UUID accountId) {
        return refused(event, "not_eligible", AccountProblems.ACCOUNT_NOT_ELIGIBLE, actorId, accountId);
    }

    /** Refuses an account on the allowlist: it must leave the list first (Story 9.7). */
    static void requireNotAllowlisted(Account account, UUID actorId, String event) {
        if (Account.TIER_ALLOWLISTED.equals(account.tier())) {
            throw refused(event, "allowlisted", AccountProblems.ACCOUNT_ALLOWLISTED, actorId, account.id());
        }
    }

    static ApiException refused(String event, String reason, ApiProblem problem, UUID actorId, UUID accountId) {
        log.atInfo().addKeyValue("actorId", actorId).addKeyValue("accountId", accountId).addKeyValue("reason", reason)
                .log(event);
        return new ApiException(problem);
    }

    private static ApiProblem notFound() {
        return ApiProblem.forStatus(HttpStatus.NOT_FOUND.value());
    }
}
