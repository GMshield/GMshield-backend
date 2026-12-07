package io.github.gmshield.accounts.service;

import io.github.gmshield.shared.service.Ids;
import io.github.gmshield.shared.service.OwnerContext;
import java.time.Clock;
import java.time.temporal.ChronoUnit;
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
 * The sample library's reserved account (Story 10.4), which the administrator's setup alone creates: tier
 * {@value Account#TIER_RESERVED}, {@code active} and confirmed, with the username {@value #USERNAME} and the address
 * {@value #EMAIL} (under {@code .invalid}, which nobody receives), no Google id and no password, and no starter library.
 * When either name is taken, the account id's first eight hexadecimal digits are added to both. Nothing signs in as it:
 * every look-up by address or username leaves it out, it has neither credential, and it is never an administrator,
 * blocked, deleted, listed or mailed ({@link Accounts}). Logs carry its id only.
 */
@Service
public class ReservedAccount {

    static final String USERNAME = "gmshield-exemplo";
    static final String EMAIL = "biblioteca-exemplo@gmshield.invalid";
    private static final Logger log = LoggerFactory.getLogger(ReservedAccount.class);

    private final Accounts accounts;
    private final ObjectProvider<PlatformTransactionManager> transactions;
    private final Clock clock;

    ReservedAccount(Accounts accounts, ObjectProvider<PlatformTransactionManager> transactions,
                    ObjectProvider<Clock> clock) {
        this.accounts = accounts;
        this.transactions = transactions;
        this.clock = clock.getIfAvailable(Clock::systemUTC);
    }

    /** The reserved account's id, if it exists. */
    public Optional<UUID> id() {
        return accounts.reserved().map(Account::id);
    }

    /**
     * The reserved account's id, created first when there is none (idempotent: a second call, or one racing this one,
     * answers the same account).
     */
    public UUID ensure() {
        Optional<UUID> existing = id();
        if (existing.isPresent()) {
            return existing.get();
        }
        UUID id = Ids.newId();
        String suffix = id.toString().replace("-", "").substring(0, 8);
        Optional<Account> created = create(id, USERNAME, EMAIL)
                .or(() -> accounts.reserved().isPresent() ? Optional.empty()
                        : create(id, USERNAME + "-" + suffix, EMAIL.replace("@", "-" + suffix + "@")));
        UUID reserved = created.map(Account::id).or(this::id)
                .orElseThrow(() -> new IllegalStateException("account.reserved_not_created"));
        log.atInfo().addKeyValue("accountId", reserved).addKeyValue("created", created.isPresent())
                .log("account.reserved_ensured");
        return reserved;
    }

    private Optional<Account> create(UUID id, String username, String email) {
        return Objects.requireNonNull(OwnerContext.callAs(id, () -> new TransactionTemplate(transactions.getObject())
                .execute(status -> accounts.createReserved(id, username, email, SignIn.NO_TERMS_VERSION,
                        clock.instant().truncatedTo(ChronoUnit.MICROS)))));
    }
}
