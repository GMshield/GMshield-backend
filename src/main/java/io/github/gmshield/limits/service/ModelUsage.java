package io.github.gmshield.limits.service;

import io.github.gmshield.jobs.service.CallUsage;
import io.github.gmshield.jobs.service.JobRef;
import io.github.gmshield.jobs.service.ModelChoice;
import io.github.gmshield.jobs.service.UsageReports;
import io.github.gmshield.limits.data.PriceRow;
import io.github.gmshield.limits.data.UsageRow;
import io.github.gmshield.limits.data.UsageStore;
import io.github.gmshield.shared.service.OwnerContext;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * The usage of each model call (Story 2.4, AD-32), the {@code jobs} module's {@link UsageReports}: one
 * {@code model_call_usage} row per worker call id, written once whatever how often the worker reports it, with the job,
 * its owner, the attempt's provider, model and tier, the provider's response id, the token counts and whether they are
 * the worker's estimate (Story 2.6). Lines carry ids and counts only.
 *
 * <p>From Story 9.2 the row carries the call's cost at the price in force ({@link ModelPrices}), and the cost joins the
 * month's totals (UTC) of the account and of the installation in the same transaction. Usage of a model without a price
 * is refused: nothing is stored.
 */
@Service
public class ModelUsage implements UsageReports {

    private static final Logger log = LoggerFactory.getLogger(ModelUsage.class);

    /**
     * Above this many input tokens Azure may charge the input double (Story 9.2: not confirmed by Microsoft). Only the
     * short rate is stored, so such a call is logged.
     */
    static final long LONG_INPUT = 272_000;

    private final UsageStore store;
    private final ModelPrices prices;
    private final Clock clock;

    ModelUsage(UsageStore store, ModelPrices prices, ObjectProvider<Clock> clock) {
        this.store = store;
        this.prices = prices;
        this.clock = clock.getIfAvailable(Clock::systemUTC);
    }

    @Override
    public void record(JobRef job, ModelChoice model, List<CallUsage> usage) {
        if (!OwnerContext.require().equals(job.ownerId())) {
            throw new IllegalStateException("limits.owner_mismatch");
        }
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        PriceRow price = prices.inForce(model.provider(), model.model(), now)
                .orElseThrow(() -> new IllegalStateException("limits.price_missing"));
        int written = 0;
        long cost = 0;
        for (CallUsage call : usage) {
            long callCost = ModelCost.of(call, price);
            if (!store.insertOnce(new UsageRow(call.callId(), job.ownerId(), job.id(), model.provider(),
                    model.model(), model.tier(), call.responseId(), call.input(), call.cacheRead(), call.cacheWrite(),
                    call.output(), call.reasoning(), call.estimated(), now,
                    callCost))) {
                continue;
            }
            written++;
            cost = Math.addExact(cost, callCost);
            if (call.input() > LONG_INPUT) {
                log.atWarn().addKeyValue("jobId", job.id()).addKeyValue("callId", call.callId())
                        .addKeyValue("inputTokens", call.input()).log("model.long_input");
            }
        }
        if (written > 0) {
            addLast(job.ownerId(), LocalDate.ofInstant(now, ZoneOffset.UTC).withDayOfMonth(1), cost);
        }
        log.atInfo().addKeyValue("jobId", job.id()).addKeyValue("modelProvider", model.provider())
                .addKeyValue("modelTier", model.tier()).addKeyValue("calls", usage.size())
                .addKeyValue("recorded", written).addKeyValue("costNanos", cost)
                .addKeyValue("estimated", usage.stream().filter(CallUsage::estimated).count())
                .addKeyValue("inputTokens", usage.stream().mapToLong(CallUsage::input).sum())
                .addKeyValue("outputTokens", usage.stream().mapToLong(CallUsage::output).sum())
                .log("model.usage_recorded");
    }

    /**
     * Adds to the totals just before the caller's transaction commits, as part of it. The installation's row is shared by
     * every report: locked last, it is held briefly, and never while the caller waits for another job's row (a deadlock,
     * as when a failed ingestion step cancels the version's other steps).
     */
    private void addLast(UUID ownerId, LocalDate month, long cost) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            store.addCost(ownerId, month, cost);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void beforeCommit(boolean readOnly) {
                store.addCost(ownerId, month, cost);
            }
        });
    }
}
