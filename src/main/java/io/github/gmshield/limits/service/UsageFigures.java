package io.github.gmshield.limits.service;

import io.github.gmshield.limits.data.LimitStore;
import io.github.gmshield.limits.data.UsageStore;
import io.github.gmshield.shared.service.OwnerContext;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * What accounts and the installation use, in numbers, for administrators (Story 9.5). This month is the one each number
 * is stored by: Brasília's for questions ({@link UsageLimits#ZONE}), UTC's for money ({@link ModelUsage}).
 */
@Service
public class UsageFigures {

    private final LimitStore limits;
    private final UsageStore usage;
    private final ObjectProvider<StoredBytes> stored;
    private final ObjectProvider<PlatformTransactionManager> transactions;
    private final ObjectProvider<Clock> clock;

    UsageFigures(LimitStore limits, UsageStore usage, ObjectProvider<StoredBytes> stored,
                 ObjectProvider<PlatformTransactionManager> transactions, ObjectProvider<Clock> clock) {
        this.limits = limits;
        this.usage = usage;
        this.stored = stored;
        this.transactions = transactions;
        this.clock = clock;
    }

    /** What an account stores now, and its questions and AI cost (whole nano-dollars) of this month. */
    public record Figures(long storageBytes, long questions, long costNanos) {
    }

    /**
     * The figures of each of these accounts, zeros when it used nothing. What each stores is read as that account, in a
     * transaction of its own, so no owner may be bound and no transaction open here.
     */
    public Map<UUID, Figures> ofAccounts(Collection<UUID> accountIds) {
        Instant now = now();
        LocalDate questionMonth = LocalDate.ofInstant(now, UsageLimits.ZONE).withDayOfMonth(1);
        Map<UUID, Long> questions = limits.questions(accountIds, questionMonth, questionMonth.plusMonths(1));
        Map<UUID, Long> costs = usage.costs(accountIds, costMonth(now));
        Map<UUID, Figures> figures = new HashMap<>();
        for (UUID account : accountIds) {
            figures.put(account, new Figures(storedBy(account), questions.getOrDefault(account, 0L),
                    costs.getOrDefault(account, 0L)));
        }
        return figures;
    }

    /** The installation's AI cost of this month, in whole nano-dollars. */
    public long installationCostNanos() {
        return usage.installationCost(costMonth(now()));
    }

    private long storedBy(UUID account) {
        TransactionTemplate reading = new TransactionTemplate(transactions.getObject());
        reading.setReadOnly(true);
        Long bytes = OwnerContext.callAs(account,
                () -> reading.execute(status -> stored.getObject().of(account)));
        return bytes == null ? 0 : bytes;
    }

    private static LocalDate costMonth(Instant now) {
        return LocalDate.ofInstant(now, ZoneOffset.UTC).withDayOfMonth(1);
    }

    private Instant now() {
        return clock.getIfAvailable(Clock::systemUTC).instant();
    }
}
