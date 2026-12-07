package io.github.gmshield.limits.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.gmshield.accounts.data.InMemoryAccountStore;
import io.github.gmshield.accounts.service.Accounts;
import io.github.gmshield.accounts.service.TestAccounts;
import io.github.gmshield.jobs.service.CallUsage;
import io.github.gmshield.jobs.service.JobRef;
import io.github.gmshield.jobs.service.Lane;
import io.github.gmshield.jobs.service.ModelChoice;
import io.github.gmshield.jobs.service.ModelRefused;
import io.github.gmshield.library.service.SystemDeletionHandler.Going;
import io.github.gmshield.limits.data.AbuseEventStore.Kind;
import io.github.gmshield.limits.data.InMemoryAbuseEventStore;
import io.github.gmshield.limits.data.InMemoryPriceStore;
import io.github.gmshield.limits.data.InMemorySettingStore;
import io.github.gmshield.limits.data.InMemoryUsageStore;
import io.github.gmshield.limits.data.InMemoryUsageStore.AccountMonth;
import io.github.gmshield.limits.data.PriceRow;
import io.github.gmshield.shared.data.InMemoryTransactionManager;
import io.github.gmshield.shared.service.OwnerContext;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Model tiers, prices, costs and totals (Story 9.2) on the in-memory stores. */
class ModelCostTest {

    private static final Instant NOW = Instant.parse("2026-12-03T12:00:00Z");
    private static final LocalDate DECEMBER = LocalDate.of(2026, 12, 1);
    private static final ModelChoice TERRA = new ModelChoice("azure-openai", "gpt-6.1-terra", "full");

    private final InMemoryPriceStore prices = new InMemoryPriceStore();
    private final InMemoryUsageStore store = new InMemoryUsageStore();
    private final TransactionTemplate transaction = new TransactionTemplate(new InMemoryTransactionManager());
    private final UUID owner = UUID.randomUUID();

    @Test
    void aCallCostsItsUncachedInputItsCacheAndItsOutputEachAtItsRate() {
        // $0.80 + $0.01 + $0.50: the reasoning is in the output already.
        assertThat(ModelCost.of(call(1_000_000, 200_000, 0, 100_000, 60_000), InMemoryPriceStore.TERRA))
                .isEqualTo(1_310_000_000L);
        assertThat(ModelCost.of(call(1_000, 100, 300, 10, 0), InMemoryPriceStore.TERRA))
                .isEqualTo(600 * 1000 + 100 * 50 + 300 * 1250 + 10 * 5000);
    }

    @Test
    void cacheCountsAboveTheInputLeaveNoUncachedInput() {
        assertThat(ModelCost.of(call(10, 20, 5, 0, 0), InMemoryPriceStore.TERRA)).isEqualTo(20 * 50 + 5 * 1250);
    }

    @Test
    void countsTooLargeToPriceAreRefusedInsteadOfWrapped() {
        for (CallUsage huge : List.of(call(0, Long.MAX_VALUE, Long.MAX_VALUE, 0, 0), call(Long.MAX_VALUE, 0, 0, 0, 0))) {
            assertThatThrownBy(() -> ModelCost.of(huge, InMemoryPriceStore.TERRA))
                    .isInstanceOf(ArithmeticException.class);
        }
    }

    @Test
    void estimatedUsageIsPricedAndARepeatedCallChangesNothing() {
        CallUsage call = new CallUsage(UUID.randomUUID(), null, 10, 0, 0, 2, 0, true);

        record(NOW, call, call);
        record(NOW, call);

        assertThat(store.rows.get(call.callId()).costNanos()).isEqualTo(20_000);
        assertThat(store.rows).hasSize(1);
        assertThat(accountTotal()).isEqualTo(20_000);
        assertThat(store.installationCosts).containsOnly(java.util.Map.entry(DECEMBER, 20_000L));
    }

    @Test
    void theMonthIsTheUtcMonth() {
        record(Instant.parse("2026-11-30T23:59:59Z"), call(1, 0, 0, 0, 0));
        record(Instant.parse("2026-12-01T00:00:00Z"), call(2, 0, 0, 0, 0));

        assertThat(store.installationCosts).containsOnly(java.util.Map.entry(LocalDate.of(2026, 11, 1), 1_000L),
                java.util.Map.entry(DECEMBER, 2_000L));
    }

    @Test
    void aRolledBackBatchLeavesNoRowAndTheTotalsAsTheyWere() {
        record(NOW, call(1, 0, 0, 0, 0));

        OwnerContext.runAs(owner, () -> transaction.executeWithoutResult(status -> {
            usage(NOW).record(job(), TERRA, List.of(call(500, 0, 0, 0, 0)));
            status.setRollbackOnly();
        }));

        assertThat(store.rows).hasSize(1);
        assertThat(accountTotal()).isEqualTo(1_000);
        assertThat(store.installationCosts.get(DECEMBER)).isEqualTo(1_000);
    }

    @Test
    void aPriceThatStartsTomorrowLeavesTodaysCallsAtTodaysPrice() {
        prices.rows.add(new PriceRow("azure-openai", "gpt-6.1-terra", LocalDate.of(2026, 12, 4), 7, 7, 7, 7));

        record(Instant.parse("2026-12-03T23:59:59Z"), call(1, 0, 0, 0, 0));
        record(Instant.parse("2026-12-04T00:00:00Z"), call(1, 0, 0, 0, 0));

        assertThat(accountTotal()).isEqualTo(1_007);
    }

    @Test
    void usageOfAModelWithoutAPriceIsRefusedAndNothingIsStored() {
        prices.rows.clear();

        assertThatThrownBy(() -> record(NOW, call(1, 0, 0, 0, 0))).hasMessage("limits.price_missing");

        assertThat(store.rows).isEmpty();
        assertThat(store.installationCosts).isEmpty();
    }

    @Test
    void aCallAboveTheLongInputIsLogged() {
        Logger logger = (Logger) LoggerFactory.getLogger(ModelUsage.class);
        ListAppender<ILoggingEvent> logged = new ListAppender<>();
        logged.list = new CopyOnWriteArrayList<>();
        logged.start();
        logger.addAppender(logged);
        try {
            record(NOW, call(272_000, 0, 0, 0, 0));
            assertThat(logged.list).extracting(ILoggingEvent::getMessage).doesNotContain("model.long_input");
            record(NOW, call(272_001, 0, 0, 0, 0));
            assertThat(logged.list).extracting(ILoggingEvent::getMessage).contains("model.long_input");
        } finally {
            logger.detachAppender(logged);
        }
    }

    @Test
    void anAccountsDeletionRemovesItsRowsAndTotalsAndTheInstallationsTotalStays() {
        record(NOW, call(3, 0, 0, 0, 0));
        AccountMonth other = new AccountMonth(UUID.randomUUID(), DECEMBER);
        store.addCost(other.ownerId(), DECEMBER, 5);
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("transactions", new InMemoryTransactionManager());
        io.github.gmshield.limits.data.InMemoryLimitStore limits =
                new io.github.gmshield.limits.data.InMemoryLimitStore();
        InMemoryAbuseEventStore events = new InMemoryAbuseEventStore();
        for (UUID account : List.of(owner, other.ownerId())) {
            events.count(Kind.LIMIT, account, "file", "storage", NOW, Duration.ofHours(24), 10);
        }
        UsageDeletion deletion = new UsageDeletion(store, limits, events,
                beans.getBeanProvider(PlatformTransactionManager.class));

        OwnerContext.runAs(owner, () -> deletion.remove(Going.ofAccount(owner, List.of())));

        assertThat(store.rows).isEmpty();
        assertThat(store.accountCosts).containsOnlyKeys(other);
        assertThat(store.installationCosts.get(DECEMBER)).isEqualTo(3_005);
        assertThat(events.size(Kind.LIMIT, owner)).isZero();
        assertThat(events.size(Kind.LIMIT, other.ownerId())).isEqualTo(1);
    }

    @Test
    void theAccountsTierPicksTheModelAtEachClaimAndNoPriceGivesNone() {
        Accounts accounts = TestAccounts.over(new InMemoryAccountStore(),
                io.github.gmshield.vault.service.TestVaults.countingPasswordVerifies(
                        new java.util.concurrent.atomic.AtomicInteger()));
        ModelSettings settings = settings("gpt-6.1-terra", "gpt-6-luna");
        ModelProviders providers = new ModelProviders(settings, accounts, prices(settings, NOW),
                SpendingCeilingTest.ceiling(new InMemorySettingStore(), store, NOW));
        assertThatThrownBy(() -> providers.resolve(job())).isInstanceOf(ModelRefused.class)
                .hasMessage("account_unreadable");
        TestAccounts.ordinary(accounts, owner);

        assertThat(providers.resolve(job())).isEqualTo(new ModelChoice("azure-openai", "gpt-6-luna", "lightweight"));
        TestAccounts.allowlist(accounts, owner);
        assertThat(providers.resolve(job())).isEqualTo(TERRA);

        prices.rows.remove(InMemoryPriceStore.TERRA);
        assertThatThrownBy(() -> providers.resolve(job())).isInstanceOf(ModelRefused.class).hasMessage("price_missing");
    }

    /** Story 10.4: the sample library is read once, by the setup, with the full model. */
    @Test
    void aJobOfTheReservedAccountGetsTheFullModel() {
        Accounts accounts = TestAccounts.ofTier(id -> java.util.Optional.of(io.github.gmshield.accounts.service.Account
                .TIER_RESERVED));
        ModelSettings settings = settings("gpt-6.1-terra", "gpt-6-luna");
        ModelProviders providers = new ModelProviders(settings, accounts, prices(settings, NOW),
                SpendingCeilingTest.ceiling(new InMemorySettingStore(), store, NOW));

        assertThat(providers.resolve(job())).isEqualTo(TERRA);
    }

    /** Story 9.10. */
    @Test
    void theReachedCeilingGivesTheLightweightModelToEveryTierUntilTheMonthEndsOrItIsRaised() {
        Accounts accounts = TestAccounts.over(new InMemoryAccountStore(),
                io.github.gmshield.vault.service.TestVaults.countingPasswordVerifies(
                        new java.util.concurrent.atomic.AtomicInteger()));
        ModelSettings settings = settings("gpt-6.1-terra", "gpt-6-luna");
        ModelChoice luna = new ModelChoice("azure-openai", "gpt-6-luna", "lightweight");
        InMemorySettingStore stored = new InMemorySettingStore();
        Instant end = Instant.parse("2027-01-01T00:00:00Z");
        ModelProviders providers = providersAt(settings, accounts, stored, NOW);
        ModelProviders lastInstant = providersAt(settings, accounts, stored, end.minusNanos(1));
        ModelProviders nextMonth = providersAt(settings, accounts, stored, end);
        stored.set("spending_ceiling", 1L);
        store.installationCosts.put(DECEMBER, 10_000_000L);

        assertThatThrownBy(() -> providers.resolve(job())).isInstanceOf(ModelRefused.class)
                .hasMessage("account_unreadable");
        TestAccounts.ordinary(accounts, owner);
        assertThat(providers.resolve(job())).isEqualTo(luna);
        TestAccounts.allowlist(accounts, owner);
        assertThat(providers.resolve(job())).isEqualTo(luna);
        assertThat(lastInstant.resolve(job())).isEqualTo(luna);
        assertThat(nextMonth.resolve(job())).isEqualTo(TERRA);

        store.installationCosts.put(DECEMBER, 9_999_999L);
        assertThat(providers.resolve(job())).isEqualTo(TERRA);
        store.installationCosts.put(DECEMBER, 10_000_000L);
        stored.set("spending_ceiling", 2L);
        assertThat(providers.resolve(job())).isEqualTo(TERRA);
        stored.set("spending_ceiling", 1L);
        assertThat(providers.resolve(job())).isEqualTo(luna);
        stored.set("spending_ceiling", null);
        assertThat(providers.resolve(job())).isEqualTo(TERRA);

        stored.set("spending_ceiling", 1L);
        prices.rows.removeIf(row -> row.model().equals("gpt-6-luna"));
        assertThatThrownBy(() -> providers.resolve(job())).isInstanceOf(ModelRefused.class).hasMessage("price_missing");
    }

    private ModelProviders providersAt(ModelSettings settings, Accounts accounts, InMemorySettingStore stored,
                                       Instant at) {
        return new ModelProviders(settings, accounts, prices(settings, at), SpendingCeilingTest.ceiling(stored, store, at));
    }

    @Test
    void theStartIsRefusedWhenATierOfTheActiveProviderHasNoPrice() {
        assertThatCode(() -> prices(settings("gpt-6.1-terra", "gpt-6-luna"), NOW).afterSingletonsInstantiated())
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> prices(settings("gpt-6.1-terra", "gpt-x"), NOW).afterSingletonsInstantiated())
                .hasMessage("setting.invalid: no price for azure-openai gpt-x");
        assertThatThrownBy(() -> prices(settings("gpt-x", "gpt-6-luna"), NOW).afterSingletonsInstantiated())
                .hasMessage("setting.invalid: no price for azure-openai gpt-x");
        // A price that has not started is no price.
        assertThatThrownBy(() -> prices(settings("gpt-6.1-terra", "gpt-6-luna"), Instant.parse("2026-09-30T23:59:59Z"))
                .afterSingletonsInstantiated())
                .hasMessage("setting.invalid: no price for azure-openai gpt-6.1-terra, gpt-6-luna");
    }

    private void record(Instant at, CallUsage... calls) {
        OwnerContext.runAs(owner, () -> transaction.executeWithoutResult(status ->
                usage(at).record(job(), TERRA, List.of(calls))));
    }

    private ModelUsage usage(Instant at) {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("clock", Clock.fixed(at, ZoneOffset.UTC));
        return new ModelUsage(store, prices(settings("gpt-6.1-terra", "gpt-6.1-terra"), at),
                beans.getBeanProvider(Clock.class));
    }

    private ModelPrices prices(ModelSettings settings, Instant at) {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("clock", Clock.fixed(at, ZoneOffset.UTC));
        return new ModelPrices(prices, settings, beans.getBeanProvider(Clock.class));
    }

    private static ModelSettings settings(String full, String lightweight) {
        return new ModelSettings("azure-openai", full, lightweight, "", "", "", "");
    }

    private Long accountTotal() {
        return store.accountCosts.get(new AccountMonth(owner, DECEMBER));
    }

    private JobRef job() {
        return new JobRef(UUID.randomUUID(), owner, "test.model", Lane.INTERACTIVE, 1, "0".repeat(31) + "1");
    }

    private static CallUsage call(long input, long cacheRead, long cacheWrite, long output, long reasoning) {
        return new CallUsage(UUID.randomUUID(), null, input, cacheRead, cacheWrite, output, reasoning, false);
    }
}
