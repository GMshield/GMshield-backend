package io.github.gmshield.accounts.service;

import io.github.gmshield.accounts.data.AccountStore;
import io.github.gmshield.shared.service.OwnerContext;
import io.github.gmshield.vault.service.Vault;
import java.time.Instant;
import java.util.UUID;

/** Sealed accounts for tests whose owner signs in nowhere (Story 9.2: a job's model follows its owner's account). */
public final class TestAccounts {

    private TestAccounts() {
    }

    /** The accounts of {@code store}, without the rest of the application. */
    public static Accounts over(AccountStore store, Vault vault) {
        return new Accounts(store, vault);
    }

    /** A new ordinary, active account; answers its id. */
    public static UUID ordinary(Accounts accounts) {
        return ordinary(accounts, UUID.randomUUID());
    }

    /** An ordinary, active account with this id, made unless it exists. */
    public static UUID ordinary(Accounts accounts, UUID id) {
        return OwnerContext.callAs(id, () -> {
            if (accounts.byId(id).isEmpty()) {
                String name = "t" + id.toString().replace("-", "");
                accounts.createPassword(id, name + "@example.test", name, "hash", "1", Instant.EPOCH).orElseThrow();
                accounts.confirm(id, 1).orElseThrow();
            }
            return id;
        });
    }

    /** Puts an ordinary account on the allowlist. */
    public static void allowlist(Accounts accounts, UUID id) {
        OwnerContext.runAs(id, () -> accounts.allowlist(id, accounts.byId(id).orElseThrow().sealVersion()).orElseThrow());
    }
}
