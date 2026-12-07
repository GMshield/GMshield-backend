package io.github.gmshield.accounts.service;

import io.github.gmshield.accounts.data.AccountStore;
import io.github.gmshield.audit.service.AuditLog;
import io.github.gmshield.library.service.SystemDeletion;
import io.github.gmshield.shared.service.OwnerContext;
import io.github.gmshield.vault.service.Vault;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.transaction.PlatformTransactionManager;

/** Sealed accounts for tests whose owner signs in nowhere (Story 9.2: a job's model follows its owner's account). */
public final class TestAccounts {

    private TestAccounts() {
    }

    /** The accounts of {@code store}, without the rest of the application. */
    public static Accounts over(AccountStore store, Vault vault) {
        return new Accounts(store, vault);
    }

    /** Accounts of which only the sealed tier is read, as {@code tiers} answers it (Story 9.3); every one is active. */
    public static Accounts ofTier(Function<UUID, Optional<String>> tiers) {
        return new Accounts(null, io.github.gmshield.vault.service.TestVaults.vault()) {
            @Override
            public Optional<Account> sealed(UUID id) {
                return tiers.apply(id).map(tier -> new Account(id, tier, Account.STATE_ACTIVE, true, null,
                        "t@example.test", "t", 1));
            }
        };
    }

    /** Blocks of which none was made automatically (Story 9.8). */
    static AccountBlocks noAutomaticBlocks() {
        AccountBlocks blocks = org.mockito.Mockito.mock(AccountBlocks.class);
        org.mockito.Mockito.when(blocks.current(org.mockito.ArgumentMatchers.any()))
                .thenAnswer(call -> call.getArgument(0));
        org.mockito.Mockito.when(blocks.endOf(org.mockito.ArgumentMatchers.any())).thenReturn(Optional.empty());
        return blocks;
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

    /** A new ordinary account with this id whose address is not confirmed; the caller binds the owner. */
    public static void unconfirmed(Accounts accounts, UUID id) {
        String name = "t" + id.toString().replace("-", "");
        accounts.createPassword(id, name + "@example.test", name, "hash", "1", Instant.EPOCH).orElseThrow();
    }

    /** The account starts being deleted (Story 8.7); the caller binds the owner. */
    public static void deleting(Accounts accounts, UUID id) {
        accounts.markDeleting(id, OptionalInt.empty()).orElseThrow();
    }

    /** Account deletions over these collaborators, for a test of another package that breaks one of them. */
    public static AccountDeletion deletion(Accounts accounts, Sessions sessions, AuditLog audit, SystemDeletion deletion,
                                           DeletionLedger ledger, ObjectProvider<PlatformTransactionManager> transactions) {
        return new AccountDeletion(accounts, sessions, audit, deletion, ledger, transactions,
                new StaticListableBeanFactory().getBeanProvider(Clock.class));
    }

    /** The check of an actor over these accounts, for a test of another package. */
    public static Administrators administrators(Accounts accounts) {
        return new Administrators(accounts);
    }

    /** An active account made at a first Google sign-in, so linked to Google (F15: only such an administrator administers). */
    public static UUID google(Accounts accounts) {
        UUID id = UUID.randomUUID();
        String name = "g" + id.toString().replace("-", "");
        OwnerContext.callAs(id, () -> accounts.create(id, accounts.encryptGoogleId(id, "sub-" + id),
                accounts.encryptEmail(id, name + "@example.test"), name, SignIn.TERMS_VERSION, Instant.EPOCH));
        return id;
    }

    /** Puts an ordinary account on the allowlist. */
    public static void allowlist(Accounts accounts, UUID id) {
        OwnerContext.runAs(id, () -> accounts.allowlist(id, accounts.byId(id).orElseThrow().sealVersion()).orElseThrow());
    }
}
