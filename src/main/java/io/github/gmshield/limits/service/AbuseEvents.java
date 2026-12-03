package io.github.gmshield.limits.service;

import io.github.gmshield.accounts.service.Account;
import io.github.gmshield.accounts.service.AccountBlocks;
import io.github.gmshield.accounts.service.Accounts;
import io.github.gmshield.accounts.service.AutomaticBlock;
import io.github.gmshield.limits.data.AbuseEventStore;
import io.github.gmshield.limits.data.AbuseEventStore.Kind;
import io.github.gmshield.shared.service.Ids;
import io.github.gmshield.shared.service.OwnerContext;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Counts what an ordinary, active account does past its limits and blocks it at a threshold (Story 9.8): actions a limit
 * refused, rejected files, and minutes with requests over its own rate. Counting never disturbs the request: it runs after
 * the caller's transaction ended, committed or not (at once without one), and a failure is logged only.
 */
@Service
public class AbuseEvents {

    private static final Logger log = LoggerFactory.getLogger(AbuseEvents.class);

    private final AbuseEventStore store;
    private final Settings settings;
    private final Accounts accounts;
    private final AccountBlocks blocks;
    private final ObjectProvider<PlatformTransactionManager> transactions;
    private final Clock clock;
    /** The accounts being blocked now: a second event of one does not wait for the first, holding its connection. */
    private final Set<UUID> blocking = ConcurrentHashMap.newKeySet();

    AbuseEvents(AbuseEventStore store, Settings settings, Accounts accounts, AccountBlocks blocks,
                ObjectProvider<PlatformTransactionManager> transactions, ObjectProvider<Clock> clock) {
        this.store = store;
        this.settings = settings;
        this.accounts = accounts;
        this.blocks = blocks;
        this.transactions = transactions;
        this.clock = clock.getIfAvailable(Clock::systemUTC);
    }

    /**
     * A limit refused an action of this account, as it was read for that refusal. {@code file} is the file it was about,
     * counted once; null when nothing identifies it. {@code values} are those that refused it, so the event is judged by the
     * same reading and needs no second connection while the caller's is still held (many refusals at once would otherwise
     * wait for each other until the pool gives up).
     */
    void limitRefused(Account account, String limit, UUID file, Settings.Reading values) {
        String subject = (file == null ? Ids.newId() : file).toString();
        Instant now = now();
        afterTransaction(Kind.LIMIT, account.id(), () -> counts(account) ? Optional.of(values.threshold(Kind.LIMIT)) : Optional.empty(),
                subject, limit, now);
    }

    /** A file of this version (one file or one set of photos) was rejected. */
    public void fileRejected(UUID accountId, UUID versionId) {
        Instant now = now();
        afterTransaction(Kind.UPLOAD, accountId, () -> threshold(Kind.UPLOAD, accountId), versionId.toString(), null, now);
    }

    /** The account's own request rate refused a request. */
    void rateRefused(UUID accountId) {
        Instant now = now();
        String minute = Long.toString(now.truncatedTo(ChronoUnit.MINUTES).getEpochSecond() / 60);
        afterTransaction(Kind.RATE, accountId, () -> store.counted(Kind.RATE, accountId, minute)
                ? Optional.empty() : threshold(Kind.RATE, accountId), minute, null, now);
    }

    /** {@code counts} answers the threshold in force, or nothing for an account that is not counted. */
    private void afterTransaction(Kind kind, UUID accountId, Supplier<Optional<AbuseSettings.Threshold>> counts,
                                  String subject, String limit, Instant now) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            count(kind, accountId, counts, subject, limit, now);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                count(kind, accountId, counts, subject, limit, now);
            }
        });
    }

    private void count(Kind kind, UUID accountId, Supplier<Optional<AbuseSettings.Threshold>> counts, String subject,
                       String limit, Instant now) {
        try {
            AbuseSettings.Threshold threshold = counts.get().orElse(null);
            if (threshold == null) {
                return;
            }
            AbuseEventStore.Count counted = store.count(kind, accountId, subject, limit, now, threshold.window(),
                    AutomaticBlock.EVENTS);
            if (counted.added() && counted.total() >= threshold.count()) {
                block(kind, accountId, counted);
            }
        } catch (RuntimeException failed) {
            log.atWarn().setCause(failed).addKeyValue("accountId", accountId).addKeyValue("kind", word(kind))
                    .log("limit.event_failed");
        }
    }

    private void block(Kind kind, UUID accountId, AbuseEventStore.Count counted) {
        if (!blocking.add(accountId)) {
            return;
        }
        try {
            blocks.blockAutomatically(accountId, new AutomaticBlock.Reason(word(kind), counted.total(),
                    counted.last().stream().map(event -> new AutomaticBlock.Event(event.at(), event.limit())).toList()));
        } finally {
            blocking.remove(accountId);
        }
    }

    private static boolean counts(Account account) {
        return account.active() && Account.TIER_ORDINARY.equals(account.tier());
    }

    /** Reads the account and the threshold in a transaction of its own: the caller's may have only just ended. */
    private Optional<AbuseSettings.Threshold> threshold(Kind kind, UUID accountId) {
        return OwnerContext.current().isPresent() ? read(kind, accountId)
                : OwnerContext.callAs(accountId, () -> read(kind, accountId));
    }

    private Optional<AbuseSettings.Threshold> read(Kind kind, UUID accountId) {
        TransactionTemplate reading = new TransactionTemplate(transactions.getObject());
        reading.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        reading.setReadOnly(true);
        return Objects.requireNonNull(reading.execute(status -> accounts.sealed(accountId).filter(AbuseEvents::counts)
                .map(account -> settings.read().threshold(kind))),
                "a read answers");
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MILLIS);
    }

    private static String word(Kind kind) {
        return kind.name().toLowerCase(Locale.ROOT);
    }
}
