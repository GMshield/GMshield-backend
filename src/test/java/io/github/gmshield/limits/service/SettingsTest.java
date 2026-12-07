package io.github.gmshield.limits.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import io.github.gmshield.accounts.data.InMemoryAccountStore;
import io.github.gmshield.accounts.service.Accounts;
import io.github.gmshield.accounts.service.TestAccounts;
import io.github.gmshield.audit.data.InMemoryAuditStore;
import io.github.gmshield.audit.service.TestAuditLogs;
import io.github.gmshield.limits.data.InMemorySettingStore;
import io.github.gmshield.limits.data.SettingRow;
import io.github.gmshield.limits.service.Settings.Change;
import io.github.gmshield.shared.data.InMemoryTransactionManager;
import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.vault.service.TestVaults;
import java.math.BigInteger;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.transaction.PlatformTransactionManager;

/** Values in force, changes and refusals of the settings (Story 9.9), without a database. */
class SettingsTest {

    private final InMemorySettingStore store = new InMemorySettingStore();
    private final InMemoryAuditStore audit = new InMemoryAuditStore();
    private final Accounts accounts = TestAccounts.over(new InMemoryAccountStore(), TestVaults.vault());
    private final Settings settings = settings(10, Duration.ofHours(1));
    private final UUID actor = TestAccounts.ordinary(accounts);

    @BeforeEach
    void administrator() {
        TestAccounts.allowlist(accounts, actor);
        audit.rows.clear();
    }

    private Settings settings(int rateCount, Duration rateWindow) {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("transactions", new InMemoryTransactionManager());
        return new Settings(TestLimits.settings(), new AbuseSettings(20, Duration.ofHours(24), 10, Duration.ofHours(24),
                rateCount, rateWindow), store, TestAccounts.administrators(accounts),
                TestAuditLogs.over(audit, Clock.systemUTC()), beans.getBeanProvider(PlatformTransactionManager.class));
    }

    @Test
    void withNothingStoredEveryValueIsTheStartUpOneAtVersionZero() {
        assertThat(settings.all()).containsExactly(
                start("file_size", 100L << 20), start("storage", 500L << 20), start("pages", 500L), start("questions", 50L),
                start("limit_count", 20L), start("limit_window", 86400L), start("upload_count", 10L),
                start("upload_window", 86400L), start("rate_count", 10L), start("rate_window", 3600L),
                start("spending_ceiling", null));
    }

    @Test
    void aChangeIsStoredAnsweredAndAuditedWithTheOldAndTheNewValue() {
        List<Settings.Item> after = settings.change(actor, List.of(change("questions", 60, 0)));

        assertThat(after).contains(new Settings.Item("questions", 60L, 50L, 1)).isEqualTo(settings.all());
        assertThat(audit.rows).singleElement().satisfies(entry -> {
            assertThat(entry.action()).isEqualTo("setting.changed");
            assertThat(entry.actorId()).isEqualTo(actor);
            assertThat(entry.accountId()).isNull();
            assertThat(entry.details()).isEqualTo("{\"name\":\"questions\",\"new\":60,\"old\":50}");
        });
        // Back to the default is a value like another: it stays stored.
        settings.change(actor, List.of(change("questions", 50, 1)));
        assertThat(store.rows.get("questions")).isEqualTo(new SettingRow("questions", 50L, 2));
    }

    @Test
    void theCeilingIsSetAndEmptied() {
        settings.change(actor, List.of(change("spending_ceiling", 1250, 0)));
        settings.change(actor, List.of(new Change("spending_ceiling", null, 1)));
        // Emptied already: nothing is written.
        settings.change(actor, List.of(new Change("spending_ceiling", null, 2)));

        assertThat(store.rows.get("spending_ceiling")).isEqualTo(new SettingRow("spending_ceiling", null, 2));
        assertThat(audit.rows).extracting(entry -> entry.details()).containsExactly(
                "{\"name\":\"spending_ceiling\",\"new\":1250}", "{\"name\":\"spending_ceiling\",\"old\":1250}");
    }

    @Test
    void theValueInForceWritesNothingWhateverItsRange() {
        // Test mode starts with a rate count that its window could never reach.
        Settings outOfReach = settings(1_000_001, Duration.ofSeconds(90));

        outOfReach.change(actor, List.of(change("questions", 50, 0), change("rate_count", 1_000_001, 0),
                change("rate_window", 90, 0)));
        outOfReach.change(actor, List.of(change("pages", 7, 0)));

        assertThat(store.rows).containsOnlyKeys("pages");
        assertThat(audit.rows).hasSize(1);
    }

    @Test
    void aValueOutsideItsRangeIsRefusedWithTheSettingAndTheReason() {
        for (String count : List.of("pages", "questions", "limit_count", "upload_count")) {
            assertInvalid(count, -1, "too_small");
            assertInvalid(count, 1_000_001, "too_large");
            settings.change(actor, List.of(change(count, 1_000_000, 0)));
        }
        for (String zero : List.of("pages", "questions")) {
            settings.change(actor, List.of(change(zero, 0, 1)));
        }
        for (String one : List.of("file_size", "storage", "limit_count", "upload_count", "rate_count",
                "spending_ceiling")) {
            assertInvalid(one, 0, "too_small");
        }
        assertInvalid("rate_count", 1_000_001, "too_large");
        assertInvalid("file_size", (2L << 30) + 1, "too_large");
        assertInvalid("storage", (1L << 40) + 1, "too_large");
        assertInvalid("spending_ceiling", 100_000_001, "too_large");
        settings.change(actor, List.of(change("storage", 1L << 40, 0), change("file_size", 2L << 30, 0),
                change("spending_ceiling", 100_000_000, 0)));
        for (String window : List.of("limit_window", "upload_window", "rate_window")) {
            assertInvalid(window, 59, "too_small");
            assertInvalid(window, 90, "not_whole");
            assertInvalid(window, 30 * 86400 + 60, "too_large");
        }
        settings.change(actor, List.of(change("limit_window", 60, 0), change("upload_window", 30 * 86400, 0)));
        assertRefused("request.invalid", Map.of("setting", "pages", "reason", "not_whole"),
                new Change("pages", null, 2));
        assertRefused("request.invalid", Map.of("setting", "pages", "reason", "too_large"),
                new Change("pages", BigInteger.TEN.pow(30), 2));
    }

    @Test
    void theRulesAcrossTwoValuesJudgeThemAsTheyWouldBeAfterTheSave() {
        assertInvalid("file_size", (500L << 20) + 1, "over_storage");
        assertInvalid("storage", (100L << 20) - 1, "under_file_size");
        settings.change(actor, List.of(change("file_size", 600L << 20, 0), change("storage", 600L << 20, 0)));

        assertInvalid("rate_count", 61, "never_reached");
        assertInvalid("rate_window", 300, "never_reached");
        settings.change(actor, List.of(change("rate_count", 5, 0), change("rate_window", 300, 0)));
        assertRefused("request.invalid", Map.of("setting", "rate_count", "reason", "never_reached"),
                change("rate_window", 600, 1), change("rate_count", 11, 1));
    }

    @Test
    void oneInvalidOrStaleChangeChangesNothing() {
        settings.change(actor, List.of(change("pages", 600, 0)));

        assertRefused("request.invalid", Map.of("setting", "questions", "reason", "too_small"),
                change("limit_count", 5, 0), change("questions", -1, 0));
        // Judged per setting; the value in force does not hide it.
        for (long value : new long[] {700, 600}) {
            assertRefused("request.stale_version", Map.of("setting", "pages"),
                    change("limit_count", 5, 0), change("pages", value, 0));
        }
        settings.change(actor, List.of(change("limit_count", 5, 0)));
    }

    @Test
    void noChangeAnUnknownSettingAndASettingTwiceAreRefused() {
        assertRefused("request.invalid", Map.of());
        assertRefused("request.invalid", Map.of(), change("server_disk_percent", 5, 0));
        assertRefused("request.invalid", Map.of(), change("pages", 5, 0), change("pages", 6, 0));
    }

    @Test
    void anActorWhoIsNoAdministratorAnyMoreChangesNothing() {
        UUID ordinary = TestAccounts.ordinary(accounts);

        ApiException refused = catchThrowableOfType(ApiException.class,
                () -> settings.change(ordinary, List.of(change("pages", -5, 0))));

        assertThat(refused.problem().code()).isEqualTo("request.not_found");
        assertThat(store.rows).isEmpty();
    }

    @Test
    void aFailedEntryRollsEveryChangeBack() {
        audit.failing = true;

        assertThatThrownBy(() -> settings.change(actor, List.of(change("pages", 5, 0), change("questions", 6, 0))))
                .isInstanceOf(IllegalStateException.class);

        assertThat(store.rows).isEmpty();
    }

    private static Settings.Item start(String name, Long value) {
        return new Settings.Item(name, value, value, 0);
    }

    private static Change change(String name, long value, long version) {
        return new Change(name, BigInteger.valueOf(value), version);
    }

    private void assertInvalid(String name, long value, String reason) {
        SettingRow row = store.rows.get(name);
        assertRefused("request.invalid", Map.of("setting", name, "reason", reason),
                change(name, value, row == null ? 0 : row.version()));
    }

    private void assertRefused(String code, Map<String, Object> params, Change... changes) {
        Map<String, SettingRow> before = Map.copyOf(store.rows);
        int entries = audit.rows.size();
        ApiException refused = catchThrowableOfType(ApiException.class, () -> settings.change(actor, List.of(changes)));
        assertThat(refused).isNotNull();
        assertThat(refused.problem().code()).isEqualTo(code);
        assertThat(refused.problem().params()).isEqualTo(params);
        assertThat(store.rows).isEqualTo(before);
        assertThat(audit.rows).hasSize(entries);
    }
}
