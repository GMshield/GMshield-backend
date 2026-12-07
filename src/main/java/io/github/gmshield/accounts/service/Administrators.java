package io.github.gmshield.accounts.service;

import java.util.UUID;
import org.springframework.stereotype.Service;

/** Checks the actor of a change that is not of an account (Story 9.9). */
@Service
public class Administrators {

    private final Accounts accounts;

    Administrators(Accounts accounts) {
        this.accounts = accounts;
    }

    /**
     * Holds back every change of who is on the allowlist until the caller's transaction ends, and refuses an actor who is
     * no longer an administrator ({@code request.not_found}), logged as {@code event}.
     */
    public void requireUnderLock(UUID actorId, String event) {
        AdministratorChecks.actorUnderLock(accounts, actorId, null, event);
    }
}
