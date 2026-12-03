package io.github.gmshield.limits.service;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.gmshield.limits.data.InMemoryLimitStore;
import io.github.gmshield.limits.data.InMemoryLimitStore.AccountDay;
import io.github.gmshield.limits.data.InMemoryUsageStore;
import io.github.gmshield.limits.data.InMemoryUsageStore.AccountMonth;
import io.github.gmshield.shared.data.InMemoryTransactionManager;
import io.github.gmshield.shared.service.Ids;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.transaction.PlatformTransactionManager;

/** Story 9.5: which month each figure is of, when Brasília and UTC are in different ones. */
class UsageFiguresTest {

    private static final LocalDate NOVEMBER = LocalDate.of(2026, 11, 1);
    private static final LocalDate DECEMBER = LocalDate.of(2026, 12, 1);

    @Test
    void questionsAreOfBrasiliasMonthAndCostsOfUtcs() {
        InMemoryLimitStore limits = new InMemoryLimitStore();
        InMemoryUsageStore usage = new InMemoryUsageStore();
        UUID owner = Ids.newId();
        limits.questions.put(new AccountDay(owner, LocalDate.of(2026, 11, 30)), 3);
        limits.questions.put(new AccountDay(owner, DECEMBER), 50);
        usage.accountCosts.put(new AccountMonth(owner, NOVEMBER), 5L);
        usage.accountCosts.put(new AccountMonth(owner, DECEMBER), 7L);
        usage.installationCosts.put(NOVEMBER, 11L);
        usage.installationCosts.put(DECEMBER, 13L);
        StoredBytes stored = account -> 0L;
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("stored", stored);
        beans.addBean("transactions", new InMemoryTransactionManager());
        // 22:00 of 30 November in Brasília.
        beans.addBean("clock", Clock.fixed(Instant.parse("2026-12-01T01:00:00Z"), ZoneOffset.UTC));
        UsageFigures figures = new UsageFigures(limits, usage, beans.getBeanProvider(StoredBytes.class),
                beans.getBeanProvider(PlatformTransactionManager.class), beans.getBeanProvider(Clock.class));

        assertThat(figures.ofAccounts(List.of(owner)).get(owner)).isEqualTo(new UsageFigures.Figures(0, 3, 7));
        assertThat(figures.installationCostNanos()).isEqualTo(13);
    }
}
