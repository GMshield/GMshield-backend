package io.github.gmshield.limits.service;

import io.github.gmshield.accounts.service.Account;
import io.github.gmshield.accounts.service.TestAccounts;
import io.github.gmshield.limits.data.InMemoryLimitStore;
import io.github.gmshield.limits.data.InMemorySettingStore;
import io.github.gmshield.limits.data.LimitStore;
import io.github.gmshield.limits.data.SettingStore;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.util.unit.DataSize;

/** The limits for tests that build the services by hand. */
public final class TestLimits {

    private TestLimits() {
    }

    /** Limits that refuse nothing: every account is allowlisted and the disk is empty. */
    public static UsageLimits none() {
        return of(new InMemoryLimitStore(), id -> Optional.of(Account.TIER_ALLOWLISTED), () -> 0, owner -> 0L, null,
                Clock.systemUTC());
    }

    /** The limits with the values of Story 9.3. */
    static UsageLimits of(LimitStore store, Function<UUID, Optional<String>> tiers,
                          java.util.function.IntSupplier diskUsed, StoredBytes stored,
                          PlatformTransactionManager transactions, Clock clock) {
        return of(store, tiers, diskUsed, stored, transactions, clock, noEvents());
    }

    /** Events that nothing counts (Story 9.8). */
    public static AbuseEvents noEvents() {
        return rejectedFiles(version -> { });
    }

    /** Events that only tell which versions had a rejected file (Story 9.8). */
    public static AbuseEvents rejectedFiles(java.util.function.Consumer<UUID> rejected) {
        return new AbuseEvents(null, null, null, null, null,
                new StaticListableBeanFactory().getBeanProvider(Clock.class)) {
            @Override
            void limitRefused(Account account, String limit, UUID file, Settings.Reading values) {
                // nothing is counted
            }

            @Override
            public void fileRejected(UUID accountId, UUID versionId) {
                rejected.accept(versionId);
            }

            @Override
            void rateRefused(UUID accountId) {
                // nothing is counted
            }
        };
    }

    static UsageLimits of(LimitStore store, Function<UUID, Optional<String>> tiers,
                          java.util.function.IntSupplier diskUsed, StoredBytes stored,
                          PlatformTransactionManager transactions, Clock clock, AbuseEvents events) {
        return of(store, tiers, diskUsed, stored, transactions, clock, events, startUpValues());
    }

    static UsageLimits of(LimitStore store, Function<UUID, Optional<String>> tiers,
                          java.util.function.IntSupplier diskUsed, StoredBytes stored,
                          PlatformTransactionManager transactions, Clock clock, AbuseEvents events, Settings values) {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("stored", stored);
        beans.addBean("clock", clock);
        if (transactions != null) {
            beans.addBean("transactions", transactions);
        }
        return new UsageLimits(settings(), values, store, TestAccounts.ofTier(tiers), new ServerDisk(Path.of("/")) {
            @Override
            int usedPercent() {
                return diskUsed.getAsInt();
            }
        }, events, beans.getBeanProvider(StoredBytes.class), beans.getBeanProvider(PlatformTransactionManager.class),
                beans.getBeanProvider(Clock.class));
    }

    /** Nothing stored (Story 9.9). */
    static Settings startUpValues() {
        return values(new InMemorySettingStore());
    }

    /** What is stored, else the values of Stories 9.3 and 9.8; nothing can be changed. */
    static Settings values(SettingStore store) {
        return new Settings(settings(), new AbuseSettings(20, Duration.ofHours(24), 10, Duration.ofHours(24), 10,
                Duration.ofHours(1)), store, null, null, null);
    }

    static LimitSettings settings() {
        return new LimitSettings(DataSize.ofMegabytes(100), DataSize.ofMegabytes(500), 500, 50, 85);
    }
}
