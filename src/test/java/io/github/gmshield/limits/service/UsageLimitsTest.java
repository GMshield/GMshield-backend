package io.github.gmshield.limits.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import io.github.gmshield.accounts.service.Account;
import io.github.gmshield.jobs.data.MutableClock;
import io.github.gmshield.limits.data.InMemoryLimitStore;
import io.github.gmshield.limits.data.InMemoryLimitStore.AccountDay;
import io.github.gmshield.limits.data.InMemoryLimitStore.CountedPages;
import io.github.gmshield.limits.data.InMemorySettingStore;
import io.github.gmshield.limits.data.SettingRow;
import io.github.gmshield.shared.data.InMemoryTransactionManager;
import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.shared.service.Ids;
import io.github.gmshield.shared.service.OwnerContext;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.util.unit.DataSize;

/** The limits of Story 9.3 without a database: each value at and past its edge, tiers, resets and the disk. */
class UsageLimitsTest {

    private static final long MB = 1024L * 1024;
    private static final LocalDate DAY = LocalDate.of(2026, 12, 3);
    private static final LocalDate MONTH = LocalDate.of(2026, 12, 1);

    private final InMemoryLimitStore store = new InMemoryLimitStore();
    /** 23:59:59.5 of 3 December in Brasília. */
    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-04T02:59:59.500Z"));
    private final UUID owner = Ids.newId();
    private Optional<String> tier = Optional.of(Account.TIER_ORDINARY);
    private int disk = 84;
    private long stored;
    private final InMemorySettingStore values = new InMemorySettingStore();
    private final UsageLimits limits = TestLimits.of(store, id -> tier, () -> disk, id -> stored,
            new InMemoryTransactionManager(), clock, TestLimits.noEvents(), TestLimits.values(values));

    @Test
    void aFileAtItsLimitIsAllowedAndOneBytePastItIsRefused() {
        limits.checkUpload(owner, List.of(100 * MB));

        ApiException refused = refusal(() -> limits.checkUpload(owner, List.of(1L, 100 * MB + 1)));

        assertProblem(refused, 413, "limit.file_size",
                Map.of("limit", "file_size", "value", 100 * MB, "used", 100 * MB + 1));
    }

    @Test
    void storageCountsWhatIsStoredAndEveryFileOfASet() {
        stored = 450 * MB;
        limits.checkUpload(owner, List.of(50 * MB));

        for (List<Long> files : List.of(List.of(60 * MB), List.of(25 * MB, 25 * MB, 1L))) {
            assertProblem(refusal(() -> limits.checkUpload(owner, files)), 403, "limit.storage",
                    Map.of("limit", "storage", "value", 500 * MB, "used", 450 * MB));
        }
    }

    @Test
    void aCopyOfASetOfPhotosOverTheSizeOfAFileNeedsOnlyStorageAndDisk() {
        stored = 150 * MB;
        limits.checkCopy(owner, 150 * MB, owner);
        stored = 351 * MB;
        assertProblem(refusal(() -> limits.checkCopy(owner, 150 * MB, owner)), 403, "limit.storage",
                Map.of("limit", "storage", "value", 500 * MB, "used", 351 * MB));
        disk = 85;
        assertProblem(refusal(() -> limits.checkCopy(owner, 1, owner)), 403, "limit.server_storage",
                Map.of("limit", "server_storage", "value", 85L, "used", 85L));
    }

    @Test
    void anAllowlistedAccountHasNoFileOrStorageLimitAndATierChangeAppliesAtOnce() {
        stored = 900 * MB;
        tier = Optional.of(Account.TIER_ALLOWLISTED);
        limits.checkUpload(owner, List.of(2000 * MB));

        tier = Optional.of(Account.TIER_ORDINARY);

        assertProblem(refusal(() -> limits.checkUpload(owner, List.of(1L))), 403, "limit.storage",
                Map.of("limit", "storage", "value", 500 * MB, "used", 900 * MB));
    }

    @Test
    void aFullDiskRefusesUploadsOfEitherTierAndNamesTheServer() {
        disk = 85;
        for (String one : List.of(Account.TIER_ORDINARY, Account.TIER_ALLOWLISTED)) {
            tier = Optional.of(one);
            assertProblem(refusal(() -> limits.checkUpload(owner, List.of(1L))), 403, "limit.server_storage",
                    Map.of("limit", "server_storage", "value", 85L, "used", 85L));
        }
    }

    @Test
    void theDiskIsMeasuredAsDfDoesOnTheNearestFolderThatExists() {
        // 100 in all, 10 free and 5 of those kept for root: 90 used of 95.
        assertThat(ServerDisk.percent(100, 10, 5)).isEqualTo(94);
        assertThat(ServerDisk.percent(0, 0, 0)).isEqualTo(100);
        assertThat(new ServerDisk(Path.of("/no/such/folder")).usedPercent()).isBetween(0, 100);
    }

    @Test
    void pagesAreCountedOncePerVersionAndPastTheLimitNothingIsCounted() {
        store.pages.put(Ids.newId(), new CountedPages(owner, MONTH, 480));
        UUID tooMany = Ids.newId();

        assertThat(limits.countPages(owner, tooMany, 30)).isEqualTo(UsageLimits.PageCount.PAST_LIMIT);
        assertThat(store.pages(owner, MONTH)).isEqualTo(480);
        assertThat(limits.pagesFit(owner, tooMany, 30)).isFalse();
        assertProblem(refusal(() -> limits.checkPages(owner, null, 30)), 403, "limit.pages", Map.of("limit", "pages",
                "value", 500L, "used", 480L, "resetsAt", "2027-01-01T03:00:00Z"));

        UUID fits = Ids.newId();
        assertThat(limits.countPages(owner, fits, 20)).isEqualTo(UsageLimits.PageCount.COUNTED);
        // Restarted or retried, even with another total.
        assertThat(limits.countPages(owner, fits, 25)).isEqualTo(UsageLimits.PageCount.COUNTED);
        assertThat(limits.pagesFit(owner, fits, 20)).isTrue();
        assertThat(store.pages(owner, MONTH)).isEqualTo(500);
        assertThat(limits.pagesFit(owner, Ids.newId(), 1)).isFalse();
    }

    @Test
    void pagesStartAgainOnTheFirstInBrasilia() {
        clock.set(Instant.parse("2027-01-01T02:59:59Z"));
        assertThat(limits.countPages(owner, Ids.newId(), 500)).isEqualTo(UsageLimits.PageCount.COUNTED);
        assertThat(limits.pagesFit(owner, Ids.newId(), 1)).isFalse();

        clock.set(Instant.parse("2027-01-01T03:00:00Z"));

        assertThat(limits.countPages(owner, Ids.newId(), 500)).isEqualTo(UsageLimits.PageCount.COUNTED);
    }

    @Test
    void theFiftyFirstQuestionIsRefusedUntilMidnightInBrasilia() {
        for (int question = 1; question <= 50; question++) {
            limits.countQuestion(owner);
        }

        assertProblem(refusal(() -> limits.countQuestion(owner)), 429, "limit.questions", Map.of("limit", "questions",
                "value", 50L, "used", 50L, "resetsAt", "2026-12-04T03:00:00Z", "retryAfterSeconds", 1L));
        assertThat(store.questions(owner, DAY)).isEqualTo(50);

        clock.set(Instant.parse("2026-12-04T03:00:00Z"));
        limits.countQuestion(owner);

        assertThat(store.questions(owner, DAY.plusDays(1))).isOne();
    }

    @Test
    void anAllowlistedAccountIsCountedAndNeverRefused() {
        tier = Optional.of(Account.TIER_ALLOWLISTED);
        for (int question = 1; question <= 51; question++) {
            limits.countQuestion(owner);
        }
        assertThat(limits.countPages(owner, Ids.newId(), 900)).isEqualTo(UsageLimits.PageCount.COUNTED);
        stored = 7;

        UsageLimits.Usage usage = OwnerContext.callAs(owner, limits::usage);

        assertThat(usage.unlimited()).isTrue();
        assertThat(usage.questions().used()).isEqualTo(51);
        assertThat(usage.pages().used()).isEqualTo(900);
        assertThat(usage.storage().used()).isEqualTo(7);
    }

    @Test
    void theUseOfAnOrdinaryAccountNamesEachValueAndReset() {
        store.questions.put(new AccountDay(owner, DAY), 12);
        stored = 3 * MB;

        assertThat(OwnerContext.callAs(owner, limits::usage)).isEqualTo(new UsageLimits.Usage(false, 100 * MB,
                new UsageLimits.Use(500 * MB, 3 * MB, null),
                new UsageLimits.Use(500, 0, Instant.parse("2027-01-01T03:00:00Z")),
                new UsageLimits.Use(50, 12, Instant.parse("2026-12-04T03:00:00Z"))));
    }

    @Test
    void aStoredValueAppliesFromTheNextCheckAndARefusalNamesIt() {
        for (int question = 1; question <= 50; question++) {
            limits.countQuestion(owner);
        }
        values.set("questions", 51L);
        limits.countQuestion(owner);
        assertThat(refusal(() -> limits.countQuestion(owner)).problem().params()).containsEntry("value", 51L);

        stored = 10;
        values.set("storage", 5L);
        values.set("file_size", 4L);
        assertProblem(refusal(() -> limits.checkUpload(owner, List.of(1L))), 403, "limit.storage",
                Map.of("limit", "storage", "value", 5L, "used", 10L));
        assertProblem(refusal(() -> limits.checkUpload(owner, List.of(5L))), 413, "limit.file_size",
                Map.of("limit", "file_size", "value", 4L, "used", 5L));
        UsageLimits.Usage usage = OwnerContext.callAs(owner, limits::usage);
        assertThat(usage.fileBytes()).isEqualTo(4);
        assertThat(usage.storage()).isEqualTo(new UsageLimits.Use(5, 10, null));
        assertThat(usage.questions().value()).isEqualTo(51);
    }

    @Test
    void zeroQuestionsOrPagesRefusesEveryOneButAnAllowlistedAccount() {
        values.set("questions", 0L);
        values.set("pages", 0L);

        assertProblem(refusal(() -> limits.countQuestion(owner)), 429, "limit.questions", Map.of("limit", "questions",
                "value", 0L, "used", 0L, "resetsAt", "2026-12-04T03:00:00Z", "retryAfterSeconds", 1L));
        assertProblem(refusal(() -> limits.checkPages(owner, null, 1)), 403, "limit.pages", Map.of("limit", "pages",
                "value", 0L, "used", 0L, "resetsAt", "2027-01-01T03:00:00Z"));
        assertThat(limits.countPages(owner, Ids.newId(), 1)).isEqualTo(UsageLimits.PageCount.PAST_LIMIT);

        tier = Optional.of(Account.TIER_ALLOWLISTED);
        limits.countQuestion(owner);
        assertThat(limits.countPages(owner, Ids.newId(), 1)).isEqualTo(UsageLimits.PageCount.COUNTED);
    }

    @Test
    void eachCheckReadsTheValuesOnce() {
        for (Runnable check : List.<Runnable>of(() -> limits.checkUpload(owner, List.of(1L, 2L)),
                () -> limits.countQuestion(owner), () -> limits.checkPages(owner, null, 1),
                () -> limits.countPages(owner, Ids.newId(), 1), () -> limits.checkUpload(owner, List.of(200 * MB)),
                () -> OwnerContext.runAs(owner, limits::usage))) {
            values.readings = 0;
            refusal(check);
            assertThat(values.readings).isOne();
        }
    }

    @Test
    void unreadableValuesFailTheRequestAndNoLimitIsSkipped() {
        Runnable[] checks = {() -> limits.checkUpload(owner, List.of(1L)), () -> limits.countQuestion(owner),
            () -> limits.countPages(owner, Ids.newId(), 1), () -> limits.checkPages(owner, null, 1),
            () -> limits.pagesFit(owner, Ids.newId(), 1)};
        values.failing = true;
        for (Runnable check : checks) {
            assertThatThrownBy(check::run).isInstanceOf(IllegalStateException.class);
        }
        values.failing = false;
        // A row edited by hand to what is no value of its setting; a later release's setting is nobody's here.
        values.set("later_setting", 1L);
        limits.checkUpload(owner, List.of(1L));
        for (Long bad : new Long[] {null, 0L, 1L << 41}) {
            values.rows.put("storage", new SettingRow("storage", bad, 1));
            for (Runnable check : checks) {
                assertThatThrownBy(check::run).isInstanceOf(IllegalStateException.class);
            }
        }
        assertThat(store.questions).isEmpty();
        assertThat(store.pages).isEmpty();

        // No limit applies to an allowlisted account: the values are not even read.
        tier = Optional.of(Account.TIER_ALLOWLISTED);
        values.failing = true;
        values.readings = 0;
        for (Runnable check : checks) {
            check.run();
        }
        assertThat(values.readings).isZero();
    }

    @Test
    void aMissingUnreadableOrUnknownTierIsRefusedAndNothingIsCounted() {
        for (Optional<String> unreadable : List.of(Optional.<String>empty(), Optional.of("other"))) {
            tier = unreadable;
            for (Runnable work : List.<Runnable>of(() -> limits.checkUpload(owner, List.of(1L)),
                    () -> limits.countQuestion(owner), () -> limits.checkPages(owner, null, 1),
                    () -> OwnerContext.runAs(owner, limits::usage))) {
                assertProblem(refusal(work), 403, "limit.account_unreadable", Map.of());
            }
            assertThat(limits.countPages(owner, Ids.newId(), 1)).isEqualTo(UsageLimits.PageCount.ACCOUNT_UNREADABLE);
        }
        assertThat(store.questions).isEmpty();
        assertThat(store.pages).isEmpty();
    }

    @Test
    void aValueOutOfRangeStopsTheStart() {
        DataSize one = DataSize.ofBytes(1);
        DataSize none = DataSize.ofBytes(0);
        for (Runnable bad : List.<Runnable>of(() -> new LimitSettings(none, one, 1, 1, 85),
                () -> new LimitSettings(one, none, 1, 1, 85), () -> new LimitSettings(one, one, 0, 1, 85),
                () -> new LimitSettings(one, one, 1, 0, 85), () -> new LimitSettings(one, one, 1, 1, 0),
                () -> new LimitSettings(one, one, 1, 1, 101))) {
            assertThatThrownBy(bad::run).isInstanceOf(IllegalStateException.class).hasMessageStartingWith(
                    "setting.invalid: GMSHIELD_LIMIT_");
        }
    }

    private static ApiException refusal(Runnable work) {
        return catchThrowableOfType(ApiException.class, work::run);
    }

    private static void assertProblem(ApiException refused, int status, String code, Map<String, Object> params) {
        assertThat(refused).isNotNull();
        assertThat(refused.problem().status()).isEqualTo(status);
        assertThat(refused.problem().code()).isEqualTo(code);
        assertThat(refused.problem().params()).containsExactlyInAnyOrderEntriesOf(params);
    }
}
