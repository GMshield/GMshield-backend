package io.github.gmshield.limits.service;

import io.github.gmshield.limits.data.UsageStore;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/**
 * This month's AI spending against the ceiling (Story 9.10). The ceiling and the cost are read at each check and nothing
 * is kept, so a raised ceiling or a new month applies at once. Whole nano-dollars, no floating point.
 */
@Service
public class SpendingCeiling {

    static final long NANOS_PER_CENT = 10_000_000;
    /** 80% of a cent. */
    private static final long WARNING_NANOS_PER_CENT = 8_000_000;

    private final Settings settings;
    private final UsageStore usage;
    private final ObjectProvider<Clock> clock;

    SpendingCeiling(Settings settings, UsageStore usage, ObjectProvider<Clock> clock) {
        this.settings = settings;
        this.usage = usage;
        this.clock = clock;
    }

    /** How much of the ceiling is spent. */
    public enum Level {
        /** There is no ceiling. */
        NONE("none"),
        /** Under 80%. */
        NORMAL("normal"),
        /** From 80%. */
        WARNING("warning"),
        /** From 100%: every account gets the lightweight model. */
        REACHED("reached");

        private final String code;

        Level(String code) {
            this.code = code;
        }

        public String code() {
            return code;
        }

        static Level of(long costNanos, Long ceilingCents) {
            if (ceilingCents == null) {
                return NONE;
            }
            // The largest ceiling is 10^8 cents: neither product overflows, and the cost is never multiplied.
            if (costNanos >= Math.multiplyExact(ceilingCents, NANOS_PER_CENT)) {
                return REACHED;
            }
            return costNanos >= Math.multiplyExact(ceilingCents, WARNING_NANOS_PER_CENT) ? WARNING : NORMAL;
        }
    }

    /**
     * The spending at one moment: the installation's cost of the current UTC month, the ceiling (null for none), the
     * level and the end of the month.
     */
    public record Spending(long costNanos, Long ceilingCents, Level level, Instant monthEnds) {

        public boolean reached() {
            return level == Level.REACHED;
        }
    }

    /** The spending now, read in the caller's transaction if there is one. A failed read fails the caller. */
    public Spending now() {
        LocalDate month = UsageFigures.costMonth(clock.getIfAvailable(Clock::systemUTC).instant());
        Long ceiling = settings.read().value(Setting.SPENDING_CEILING);
        long cost = usage.installationCost(month);
        return new Spending(cost, ceiling, Level.of(cost, ceiling),
                month.plusMonths(1).atStartOfDay(ZoneOffset.UTC).toInstant());
    }
}
