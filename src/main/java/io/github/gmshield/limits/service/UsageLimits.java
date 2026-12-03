package io.github.gmshield.limits.service;

import io.github.gmshield.accounts.service.Account;
import io.github.gmshield.accounts.service.Accounts;
import io.github.gmshield.limits.data.LimitStore;
import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.shared.service.OwnerContext;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The limits of ordinary accounts (Story 9.3, AD-18), the one place that counts use and refuses what passes a limit.
 * Reaching a limit is allowed, passing it is not. The tier is read from the sealed account at each check: use is counted
 * for both tiers, only an ordinary account is refused, and a missing or unreadable account always is.
 *
 * <p>{@link #checkUpload}, {@link #checkCopy}, {@link #countPages} and {@link #countQuestion} run in the caller's transaction and lock the
 * account's use ({@link LimitStore#lock}), so two requests at once cannot both pass the last place. A caller that also
 * locks a material, version or conversation locks that first. {@link #checkPages} and {@link #pagesFit} take no lock:
 * they only refuse early, and {@link #countPages} decides. Days and months are Brasília's ({@link #ZONE}). Logs hold ids and
 * numbers only.
 */
@Service
public class UsageLimits {

    /** The zone whose midnights reset the questions, and the 1st of whose months resets the pages. */
    public static final ZoneId ZONE = ZoneId.of("America/Sao_Paulo");
    private static final Logger log = LoggerFactory.getLogger(UsageLimits.class);

    private final LimitSettings settings;
    private final LimitStore store;
    private final Accounts accounts;
    private final ServerDisk disk;
    private final ObjectProvider<StoredBytes> stored;
    private final ObjectProvider<PlatformTransactionManager> transactions;
    private final ObjectProvider<Clock> clock;

    UsageLimits(LimitSettings settings, LimitStore store, Accounts accounts, ServerDisk disk,
                ObjectProvider<StoredBytes> stored, ObjectProvider<PlatformTransactionManager> transactions,
                ObjectProvider<Clock> clock) {
        this.settings = settings;
        this.store = store;
        this.accounts = accounts;
        this.disk = disk;
        this.stored = stored;
        this.transactions = transactions;
        this.clock = clock;
    }

    /** The use of one limit: its value, what is used, and when it resets (null when it never does). */
    public record Use(long value, long used, Instant resetsAt) {
    }

    /** An account's use; {@code unlimited} when no limit is applied to it (allowlisted). */
    public record Usage(boolean unlimited, long fileBytes, Use storage, Use pages, Use questions) {
    }

    /** What {@link #countPages} answered. */
    public enum PageCount {
        /** Counted now, or before. */
        COUNTED,
        /** The pages pass the month's limit; nothing is counted. */
        PAST_LIMIT,
        /** The account is missing or unreadable; nothing is counted. */
        ACCOUNT_UNREADABLE
    }

    /**
     * Refuses new files of these sizes that the owner may not store: every new upload while the server's disk is too
     * full; an ordinary account's over the size of a file, or past its storage.
     */
    public void checkUpload(UUID owner, List<Long> lengths) {
        checkStored(owner, lengths, true);
    }

    /**
     * Refuses a copy of {@code bytes} of what the owner stores already, for the disk or the storage. The size of a file
     * does not count: it was checked when the file came, and a set of photos is many files.
     */
    public void checkCopy(UUID owner, long bytes) {
        checkStored(owner, List.of(bytes), false);
    }

    private void checkStored(UUID owner, List<Long> lengths, boolean newFiles) {
        store.lock(owner);
        boolean limited = limited(owner);
        int diskUsed = disk.usedPercent();
        if (diskUsed >= settings.serverDiskPercent()) {
            throw refused(owner, LimitProblems.SERVER_STORAGE, settings.serverDiskPercent(), diskUsed,
                    LimitProblems.serverStorage(settings.serverDiskPercent(), diskUsed));
        }
        if (!limited) {
            return;
        }
        long added = 0;
        for (long length : lengths) {
            if (newFiles && length > settings.fileBytes()) {
                throw refused(owner, LimitProblems.FILE_SIZE, settings.fileBytes(), length,
                        LimitProblems.fileSize(settings.fileBytes(), length));
            }
            added += length;
        }
        long used = stored.getObject().of(owner);
        if (used + added > settings.storageBytes()) {
            throw refused(owner, LimitProblems.STORAGE, settings.storageBytes(), used,
                    LimitProblems.storage(settings.storageBytes(), used));
        }
    }

    /** Counts the version's pages in this month, once per version; past an ordinary account's limit, counts nothing. */
    public PageCount countPages(UUID owner, UUID versionId, int pages) {
        store.lock(owner);
        if (store.counted(versionId)) {
            return PageCount.COUNTED;
        }
        LocalDate month = month(today());
        long used = store.pages(owner, month);
        try {
            if (limited(owner) && used + pages > settings.pagesPerMonth()) {
                log.atInfo().addKeyValue("ownerId", owner).addKeyValue("versionId", versionId)
                        .addKeyValue("limit", LimitProblems.PAGES).addKeyValue("value", settings.pagesPerMonth())
                        .addKeyValue("used", used).addKeyValue("pages", pages).log("limit.refused");
                return PageCount.PAST_LIMIT;
            }
        } catch (ApiException unreadable) {
            return PageCount.ACCOUNT_UNREADABLE;
        }
        store.addPages(versionId, owner, month, pages);
        return PageCount.COUNTED;
    }

    /** Whether {@link #countPages} would count a version of {@code pages} pages now; never throws a refusal. */
    public boolean pagesFit(UUID owner, UUID versionId, int pages) {
        try {
            checkPages(owner, versionId, pages);
            return true;
        } catch (ApiException refused) {
            return false;
        }
    }

    /** Refuses work that would read a version of {@code pages} pages (counted before: never) past the limit. */
    public void checkPages(UUID owner, UUID versionId, int pages) {
        if (versionId != null && store.counted(versionId)) {
            return;
        }
        LocalDate today = today();
        long used = store.pages(owner, month(today));
        if (limited(owner) && used + pages > settings.pagesPerMonth()) {
            throw LimitProblems.pages(settings.pagesPerMonth(), used, nextMonth(today));
        }
    }

    /** Counts a question or draft of the owner today, in the transaction that records its turn, or refuses it. */
    public void countQuestion(UUID owner) {
        store.lock(owner);
        Instant now = now();
        LocalDate today = LocalDate.ofInstant(now, ZONE);
        int used = store.questions(owner, today);
        if (limited(owner) && used >= settings.questionsPerDay()) {
            Instant resetsAt = nextDay(today);
            long wait = Math.max(1, Duration.between(now, resetsAt).plusMillis(999).toSeconds());
            throw refused(owner, LimitProblems.QUESTIONS, settings.questionsPerDay(), used,
                    LimitProblems.questions(settings.questionsPerDay(), used, resetsAt, wait));
        }
        store.addQuestion(owner, today);
    }

    /** The use of the owner of the work. */
    public Usage usage() {
        UUID owner = OwnerContext.require();
        TransactionTemplate reading = new TransactionTemplate(transactions.getObject());
        reading.setReadOnly(true);
        return reading.execute(status -> {
            LocalDate today = today();
            return new Usage(!limited(owner), settings.fileBytes(),
                    new Use(settings.storageBytes(), stored.getObject().of(owner), null),
                    new Use(settings.pagesPerMonth(), store.pages(owner, month(today)), nextMonth(today)),
                    new Use(settings.questionsPerDay(), store.questions(owner, today), nextDay(today)));
        });
    }

    /** Whether the limits apply to the account; refuses one that is missing or unreadable. */
    private boolean limited(UUID owner) {
        return switch (accounts.sealedTier(owner).orElseThrow(LimitProblems::accountUnreadable)) {
            case Account.TIER_ORDINARY -> true;
            case Account.TIER_ALLOWLISTED -> false;
            default -> throw LimitProblems.accountUnreadable();
        };
    }

    private static ApiException refused(UUID owner, String limit, long value, long used, ApiException problem) {
        log.atInfo().addKeyValue("ownerId", owner).addKeyValue("limit", limit).addKeyValue("value", value)
                .addKeyValue("used", used).log("limit.refused");
        return problem;
    }

    private static LocalDate month(LocalDate day) {
        return day.withDayOfMonth(1);
    }

    private static Instant nextDay(LocalDate day) {
        return day.plusDays(1).atStartOfDay(ZONE).toInstant();
    }

    private static Instant nextMonth(LocalDate day) {
        return month(day).plusMonths(1).atStartOfDay(ZONE).toInstant();
    }

    private LocalDate today() {
        return LocalDate.ofInstant(now(), ZONE);
    }

    private Instant now() {
        return clock.getIfAvailable(Clock::systemUTC).instant();
    }
}
