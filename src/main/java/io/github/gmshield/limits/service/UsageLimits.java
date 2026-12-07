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
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The limits of ordinary accounts (Story 9.3, AD-18), the one place that counts use and refuses what passes a limit.
 * Reaching a limit is allowed, passing it is not. Each check reads the values in force once ({@link Settings}, Story 9.9).
 * The tier is read from the sealed account at each check: use is counted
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

    private final LimitSettings startUp;
    private final Settings settings;
    private final LimitStore store;
    private final Accounts accounts;
    private final ServerDisk disk;
    private final AbuseEvents events;
    private final ObjectProvider<StoredBytes> stored;
    private final ObjectProvider<PlatformTransactionManager> transactions;
    private final ObjectProvider<Clock> clock;

    UsageLimits(LimitSettings startUp, Settings settings, LimitStore store, Accounts accounts, ServerDisk disk,
                AbuseEvents events, ObjectProvider<StoredBytes> stored, ObjectProvider<PlatformTransactionManager> transactions,
                ObjectProvider<Clock> clock) {
        this.startUp = startUp;
        this.settings = settings;
        this.store = store;
        this.accounts = accounts;
        this.disk = disk;
        this.events = events;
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
        checkUpload(owner, lengths, null);
    }

    /** {@link #checkUpload(UUID, List)} for more files of the set {@code set}: its refusals are one event (Story 9.8). */
    public void checkUpload(UUID owner, List<Long> lengths, UUID set) {
        checkStored(owner, lengths, true, set);
    }

    /**
     * Refuses a copy of {@code bytes} of what the owner stores already, for the disk or the storage. The size of a file
     * does not count: it was checked when the file came, and a set of photos is many files. Refusals of the same
     * {@code copied} are one event (Story 9.8).
     */
    public void checkCopy(UUID owner, long bytes, UUID copied) {
        checkStored(owner, List.of(bytes), false, copied);
    }

    private void checkStored(UUID owner, List<Long> lengths, boolean newFiles, UUID file) {
        store.lock(owner);
        Account account = account(owner);
        boolean limited = limited(account);
        int diskUsed = disk.usedPercent();
        if (diskUsed >= startUp.serverDiskPercent()) {
            throw logged(owner, LimitProblems.SERVER_STORAGE, startUp.serverDiskPercent(), diskUsed,
                    LimitProblems.serverStorage(startUp.serverDiskPercent(), diskUsed));
        }
        if (!limited) {
            return;
        }
        Settings.Reading values = settings.read();
        long added = 0;
        for (long length : lengths) {
            if (newFiles && length > values.fileBytes()) {
                throw refused(account, file, values, LimitProblems.FILE_SIZE, values.fileBytes(), length,
                        LimitProblems.fileSize(values.fileBytes(), length));
            }
            added += length;
        }
        long used = stored.getObject().of(owner);
        if (used + added > values.storageBytes()) {
            throw refused(account, file, values, LimitProblems.STORAGE, values.storageBytes(), used,
                    LimitProblems.storage(values.storageBytes(), used));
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
            Account account = account(owner);
            Settings.Reading values = limited(account) ? settings.read() : null;
            if (values != null && used + pages > values.pagesPerMonth()) {
                events.limitRefused(account, LimitProblems.PAGES, versionId, values);
                log.atInfo().addKeyValue("ownerId", owner).addKeyValue("versionId", versionId)
                        .addKeyValue("limit", LimitProblems.PAGES).addKeyValue("value", values.pagesPerMonth())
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
            return pagesPast(owner, versionId, pages).isEmpty();
        } catch (ApiException refused) {
            return false;
        }
    }

    /** Refuses work that would read a version of {@code pages} pages (counted before: never) past the limit. */
    public void checkPages(UUID owner, UUID versionId, int pages) {
        refusePages(owner, versionId, versionId, pages);
    }

    /** {@link #checkPages} for a new version of {@code copied}, whose refusals are one event (Story 9.8). */
    public void checkNewPages(UUID owner, UUID copied, int pages) {
        refusePages(owner, null, copied, pages);
    }

    private void refusePages(UUID owner, UUID versionId, UUID file, int pages) {
        pagesPast(owner, versionId, pages).ifPresent(past -> {
            events.limitRefused(past.account(), LimitProblems.PAGES, file, past.values());
            throw past.problem();
        });
    }

    private record PagesPast(Account account, Settings.Reading values, ApiException problem) {
    }

    /** The refusal of these pages, without counting an event. */
    private Optional<PagesPast> pagesPast(UUID owner, UUID versionId, int pages) {
        if (versionId != null && store.counted(versionId)) {
            return Optional.empty();
        }
        LocalDate today = today();
        long used = store.pages(owner, month(today));
        Account account = account(owner);
        if (!limited(account)) {
            return Optional.empty();
        }
        Settings.Reading values = settings.read();
        long allowed = values.pagesPerMonth();
        return used + pages > allowed
                ? Optional.of(new PagesPast(account, values, LimitProblems.pages(allowed, used, nextMonth(today))))
                : Optional.empty();
    }

    /** Counts a question or draft of the owner today, in the transaction that records its turn, or refuses it. */
    public void countQuestion(UUID owner) {
        store.lock(owner);
        Instant now = now();
        LocalDate today = LocalDate.ofInstant(now, ZONE);
        int used = store.questions(owner, today);
        Account account = account(owner);
        Settings.Reading values = limited(account) ? settings.read() : null;
        if (values != null && used >= values.questionsPerDay()) {
            long allowed = values.questionsPerDay();
            Instant resetsAt = nextDay(today);
            long wait = Math.max(1, Duration.between(now, resetsAt).plusMillis(999).toSeconds());
            throw refused(account, null, values, LimitProblems.QUESTIONS, allowed, used,
                    LimitProblems.questions(allowed, used, resetsAt, wait));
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
            Settings.Reading values = settings.read();
            return new Usage(!limited(account(owner)), values.fileBytes(),
                    new Use(values.storageBytes(), stored.getObject().of(owner), null),
                    new Use(values.pagesPerMonth(), store.pages(owner, month(today)), nextMonth(today)),
                    new Use(values.questionsPerDay(), store.questions(owner, today), nextDay(today)));
        });
    }

    /** The account as it is sealed; refuses one that is missing or unreadable. */
    private Account account(UUID owner) {
        return accounts.sealed(owner).orElseThrow(LimitProblems::accountUnreadable);
    }

    /** Whether the limits apply to the account. */
    private static boolean limited(Account account) {
        return switch (account.tier()) {
            case Account.TIER_ORDINARY -> true;
            // Story 10.4: the sample library's reserved account counts against no user.
            case Account.TIER_ALLOWLISTED, Account.TIER_RESERVED -> false;
            default -> throw LimitProblems.accountUnreadable();
        };
    }

    /** A refusal that counts as an event of the account (Story 9.8). */
    private ApiException refused(Account account, UUID file, Settings.Reading values, String limit, long value,
                                 long used, ApiException problem) {
        events.limitRefused(account, limit, file, values);
        return logged(account.id(), limit, value, used, problem);
    }

    private static ApiException logged(UUID owner, String limit, long value, long used, ApiException problem) {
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
