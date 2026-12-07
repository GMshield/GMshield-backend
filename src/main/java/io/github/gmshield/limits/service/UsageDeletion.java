package io.github.gmshield.limits.service;

import io.github.gmshield.library.service.SystemDeletionHandler;
import io.github.gmshield.limits.data.AbuseEventStore;
import io.github.gmshield.limits.data.LimitStore;
import io.github.gmshield.limits.data.UsageStore;
import io.github.gmshield.shared.service.OwnerContext;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The limits' part of an account's deletion (Story 8.7, AD-22), as the owner of the work: every usage row of the owner
 * ({@code model_call_usage}) and, from Story 9.2, its monthly cost totals go (the installation's totals stay) and,
 * from Story 9.3, what its limits counted, in one transaction, safe to repeat. Every other deletion keeps them (a row names a job, never a turn). It counts and cancels
 * nothing.
 */
@Service
@Order(SystemDeletionHandler.ORDER_LIMITS)
class UsageDeletion implements SystemDeletionHandler {

    /** The part this handler names; no dialog shows it, so it always counts 0. */
    static final String PART = "usage";
    private static final Logger log = LoggerFactory.getLogger(UsageDeletion.class);

    private final UsageStore store;
    private final LimitStore limits;
    private final AbuseEventStore events;
    private final ObjectProvider<PlatformTransactionManager> transactions;

    UsageDeletion(UsageStore store, LimitStore limits, AbuseEventStore events,
                  ObjectProvider<PlatformTransactionManager> transactions) {
        this.events = events;
        this.store = store;
        this.limits = limits;
        this.transactions = transactions;
    }

    @Override
    public String part() {
        return PART;
    }

    @Override
    public long count(Going going) {
        return 0;
    }

    @Override
    public Optional<Instant> prepare(Going going) {
        return Optional.empty();
    }

    @Override
    public void remove(Going going) {
        if (!going.ofAccount()) {
            return;
        }
        UUID owner = OwnerContext.require();
        // Story 9.8: its counted events, in Redis. A failure leaves the deletion to its next pass.
        events.clear(owner);
        int[] removed = new int[3];
        new TransactionTemplate(transactions.getObject()).executeWithoutResult(status -> {
            removed[0] = store.deleteOwner(owner);
            removed[1] = store.deleteTotals(owner);
            removed[2] = limits.deleteOwner(owner);
        });
        going.about(log.atInfo().addKeyValue("ownerId", owner)).addKeyValue("rows", removed[0])
                .addKeyValue("totals", removed[1])
                .addKeyValue("limits", removed[2])
                .log("usage.deletion_removed");
    }
}
