package io.github.gmshield.limits.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.gmshield.limits.data.InMemorySettingStore;
import io.github.gmshield.limits.data.InMemoryUsageStore;
import io.github.gmshield.limits.service.SpendingCeiling.Level;
import io.github.gmshield.limits.service.SpendingCeiling.Spending;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

/** Story 9.10: the level of this month's spending, and the month it is of. */
class SpendingCeilingTest {

    private static final LocalDate DECEMBER = LocalDate.of(2026, 12, 1);
    private static final Instant NOW = Instant.parse("2026-12-03T12:00:00Z");
    private static final Instant JANUARY = Instant.parse("2027-01-01T00:00:00Z");
    /** 50 dollars. */
    private static final long CENTS = 5_000;
    private static final long NANOS = 50_000_000_000L;

    private final InMemorySettingStore stored = new InMemorySettingStore();
    private final InMemoryUsageStore usage = new InMemoryUsageStore();

    @Test
    void withoutACeilingThereIsNoLevelWhateverTheCost() {
        usage.installationCosts.put(DECEMBER, Long.MAX_VALUE);

        assertThat(at(NOW)).isEqualTo(new Spending(Long.MAX_VALUE, null, Level.NONE, JANUARY));
        stored.set("spending_ceiling", null);
        assertThat(at(NOW).level()).isEqualTo(Level.NONE);
        assertThat(at(NOW).reached()).isFalse();
    }

    @Test
    void theLevelsStartAtExactlyEightyAndOneHundredPercent() {
        stored.set("spending_ceiling", CENTS);
        assertThat(at(NOW)).isEqualTo(new Spending(0, CENTS, Level.NORMAL, JANUARY));

        assertThat(levelAt(39_995_000_000L)).isEqualTo(Level.NORMAL);
        assertThat(levelAt(39_999_999_999L)).isEqualTo(Level.NORMAL);
        assertThat(levelAt(40_000_000_000L)).isEqualTo(Level.WARNING);
        assertThat(levelAt(NANOS - 1)).isEqualTo(Level.WARNING);
        assertThat(levelAt(NANOS)).isEqualTo(Level.REACHED);
        assertThat(levelAt(NANOS * 3)).isEqualTo(Level.REACHED);
        assertThat(at(NOW).reached()).isTrue();
    }

    @Test
    void theSmallestAndTheLargestCeilingHoldTheSameRuleWithoutOverflow() {
        stored.set("spending_ceiling", 1L);
        assertThat(levelAt(7_999_999)).isEqualTo(Level.NORMAL);
        assertThat(levelAt(8_000_000)).isEqualTo(Level.WARNING);
        assertThat(levelAt(10_000_000)).isEqualTo(Level.REACHED);
        assertThat(levelAt(Long.MAX_VALUE)).isEqualTo(Level.REACHED);

        stored.set("spending_ceiling", 100_000_000L);
        assertThat(levelAt(799_999_999_999_999L)).isEqualTo(Level.NORMAL);
        assertThat(levelAt(800_000_000_000_000L)).isEqualTo(Level.WARNING);
        assertThat(levelAt(999_999_999_999_999L)).isEqualTo(Level.WARNING);
        assertThat(levelAt(1_000_000_000_000_000L)).isEqualTo(Level.REACHED);
        assertThat(levelAt(Long.MAX_VALUE)).isEqualTo(Level.REACHED);
    }

    @Test
    void theCeilingIsReadAtEachCheck() {
        usage.installationCosts.put(DECEMBER, NANOS);
        stored.set("spending_ceiling", CENTS);
        assertThat(at(NOW).level()).isEqualTo(Level.REACHED);
        stored.set("spending_ceiling", CENTS + 1);
        assertThat(at(NOW).level()).isEqualTo(Level.WARNING);
        stored.set("spending_ceiling", CENTS - 1);
        assertThat(at(NOW).level()).isEqualTo(Level.REACHED);
        stored.set("spending_ceiling", null);
        assertThat(at(NOW).level()).isEqualTo(Level.NONE);
    }

    @Test
    void itEndsWithTheUtcMonth() {
        stored.set("spending_ceiling", CENTS);
        usage.installationCosts.put(DECEMBER, NANOS);

        // In Brasília both moments are still 31 December.
        assertThat(at(JANUARY.minusNanos(1))).isEqualTo(new Spending(NANOS, CENTS, Level.REACHED, JANUARY));
        assertThat(at(JANUARY)).isEqualTo(
                new Spending(0, CENTS, Level.NORMAL, Instant.parse("2027-02-01T00:00:00Z")));
        // In Brasília still November.
        assertThat(at(Instant.parse("2026-12-01T00:00:00Z")).level()).isEqualTo(Level.REACHED);
        assertThat(at(Instant.parse("2026-11-30T23:59:59Z")).level()).isEqualTo(Level.NORMAL);
    }

    @Test
    void anUnreadableCeilingOrCostFails() {
        stored.failing = true;
        assertThatThrownBy(() -> at(NOW)).hasMessage("the settings are unavailable");
        stored.failing = false;
        stored.set("spending_ceiling", 0L);
        assertThatThrownBy(() -> at(NOW)).hasMessage("limit.setting_unreadable: spending_ceiling");
        stored.rows.clear();
        usage.failing = true;
        assertThatThrownBy(() -> at(NOW)).hasMessage("the costs are unavailable");
    }

    private Level levelAt(long cost) {
        usage.installationCosts.put(DECEMBER, cost);
        return at(NOW).level();
    }

    private Spending at(Instant now) {
        return ceiling(stored, usage, now).now();
    }

    /** The ceiling over these stores at this time. */
    static SpendingCeiling ceiling(InMemorySettingStore stored, InMemoryUsageStore usage, Instant now) {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("clock", Clock.fixed(now, ZoneOffset.UTC));
        return new SpendingCeiling(TestLimits.values(stored), usage, beans.getBeanProvider(Clock.class));
    }
}
