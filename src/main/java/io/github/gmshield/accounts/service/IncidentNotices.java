package io.github.gmshield.accounts.service;

import io.github.gmshield.accounts.data.AccountRow;
import io.github.gmshield.accounts.data.GuardStore;
import io.github.gmshield.accounts.data.IncidentNoticeRow;
import io.github.gmshield.accounts.data.IncidentNoticeStore;
import io.github.gmshield.audit.service.AuditLog;
import io.github.gmshield.library.service.Language;
import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.shared.service.ApiProblem;
import io.github.gmshield.shared.service.Ids;
import io.github.gmshield.shared.service.OwnerContext;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Security-incident notices (Story 10.3). An administrator publishes one in pt-BR and en; every signed-in screen shows it
 * until it is withdrawn. At most one is shown, and none is ever edited: it is withdrawn and another one published.
 * Publishing, sending and withdrawing are each one transaction under the lock of tier changes, where the actor is checked
 * again (sending and withdrawing lock the notice's row first, so they never hold the tier lock while a mail is handed
 * over), with its audit entry ({@value #AUDIT_PUBLISHED}, {@value #AUDIT_MAIL_STARTED}, {@value #AUDIT_WITHDRAWN}); the
 * details hold ids, counts and flags, never the text.
 *
 * <p><b>Mail.</b> On request the notice is also mailed, in the account's stored language (pt-BR followed by en without
 * one), to the confirmed accounts, active or blocked, with an id up to the highest one when sending starts (ids sort by
 * creation). {@link #sendRound} (every {@code gmshield.accounts.incident-mail-every}) hands at most {@value #ROUND} mails
 * straight to the {@link MailTransport}, each in a transaction of its own that locks the notice's row: the progress is
 * stored after each mail, so a restart goes on from the last account handled, and a withdrawal waits for at most one
 * mail. Each mail is reserved through the {@link Guard} first ({@link Guard#mayMailIncident}): it counts toward the day
 * total and waits while the incident share of it is used. A failed delivery gives its place in the day back and is
 * retried after a back-off ({@link #BACK_OFF}: 5 minutes after the first failed round, 30 after the second); after
 * {@value #MAX_ATTEMPTS} failed rounds it counts as failed and sending moves on, so one outage costs few accounts. An account that is gone, unconfirmed,
 * being deleted or unreadable is skipped and not counted as sent; one whose address changed gets it at the new one. Once
 * every account is handled, {@value #AUDIT_MAIL_FINISHED} is audited with the counts. Logs carry ids and counts only.
 */
@Service
public class IncidentNotices {

    static final String AUDIT_PUBLISHED = "incident.published";
    static final String AUDIT_MAIL_STARTED = "incident.mail_started";
    static final String AUDIT_MAIL_FINISHED = "incident.mail_finished";
    static final String AUDIT_WITHDRAWN = "incident.withdrawn";
    /** The most mails one round hands over. */
    static final int ROUND = 20;
    /** The failed rounds after which a mail counts as failed. */
    static final int MAX_ATTEMPTS = 3;
    /** The wait before the next round of a failed mail, after its first and its second failed round. */
    static final List<Duration> BACK_OFF = List.of(Duration.ofMinutes(5), Duration.ofMinutes(30));
    /** The characters of each text. */
    public static final int MAX_LENGTH = 500;
    public static final String FIELD_PT_BR = "textPtBr";
    public static final String FIELD_EN = "textEn";
    /** The states of the mailing a view shows ({@link Mail#state}). */
    public static final String STATE_SENDING = "sending";
    public static final String STATE_WAITING = "waiting";
    public static final String STATE_FINISHED = "finished";
    public static final String STATE_STOPPED = "stopped";
    private static final String REFUSED = "incident.refused";
    private static final String NOTICE_ID = "noticeId";
    private static final Logger log = LoggerFactory.getLogger(IncidentNotices.class);

    private final IncidentNoticeStore store;
    private final Accounts accounts;
    private final AccountMails mails;
    private final Guard guard;
    private final MailTransport transport;
    private final AuditLog audit;
    private final ObjectProvider<PlatformTransactionManager> transactions;
    private final Clock clock;

    IncidentNotices(IncidentNoticeStore store, Accounts accounts, AccountMails mails, Guard guard, MailTransport transport,
                    AuditLog audit, ObjectProvider<PlatformTransactionManager> transactions, ObjectProvider<Clock> clock) {
        this.store = store;
        this.accounts = accounts;
        this.mails = mails;
        this.guard = guard;
        this.transport = transport;
        this.audit = audit;
        this.transactions = transactions;
        this.clock = clock.getIfAvailable(Clock::systemUTC);
    }

    /** A notice as shown: its texts, when it was published and withdrawn (null while shown), and its mailing (null: none). */
    public record Notice(UUID id, String textPtBr, String textEn, Instant publishedAt, Instant withdrawnAt, Mail mail) {
        @Override
        public String toString() {
            return "Notice[id=" + id + "]";
        }
    }

    /**
     * The mailing of a notice: {@value #STATE_SENDING}, {@value #STATE_WAITING} (for the day total or a failed delivery's
     * back-off; it goes on {@code continuesBy} at the earliest), {@value #STATE_FINISHED} or {@value #STATE_STOPPED}; the
     * accounts it reaches (at least those sent and failed), those sent and failed; when it started and ended.
     */
    public record Mail(String state, int total, int sent, int failed, Instant continuesBy, Instant startedAt,
                       Instant endedAt) {
    }

    /** The notice shown now, for any signed-in account. */
    public Optional<Notice> shown() {
        return store.shown().map(this::view);
    }

    /** The notice published last, shown or withdrawn, with its mailing, for administrators. */
    public Optional<Notice> latest() {
        return store.latest().map(this::view);
    }

    /**
     * Publishes a notice and, when {@code mail}, starts its mailing. {@code request.invalid} (400, {@code params.field})
     * for a text that is empty, longer than {@value #MAX_LENGTH} characters or holds a line break or another control
     * character; {@code request.notice_published} (409) while another one is shown; {@code request.not_found} when the
     * actor is no longer an administrator.
     */
    public Notice publish(UUID actorId, String textPtBr, String textEn, boolean mail) {
        String checkedPtBr = checked(FIELD_PT_BR, textPtBr);
        String checkedEn = checked(FIELD_EN, textEn);
        return inTransaction(actorId, () -> {
            AdministratorChecks.actorUnderLock(accounts, actorId, null, REFUSED);
            IncidentNoticeRow row = IncidentNoticeRow.published(Ids.newId(), checkedPtBr, checkedEn, now(), actorId);
            if (store.shown().isPresent() || !store.insert(row)) {
                throw refused(actorId, null, "notice_published", AccountProblems.NOTICE_PUBLISHED);
            }
            audit.appendBy(actorId, AUDIT_PUBLISHED, null, Map.of(NOTICE_ID, row.id(), "mail", mail));
            log.atInfo().addKeyValue("actorId", actorId).addKeyValue(NOTICE_ID, row.id()).log("incident.published");
            return view(mail ? startMail(actorId, row) : row);
        });
    }

    /**
     * Starts mailing the notice {@code id}. {@code request.notice_not_sendable} (409) when it was mailed already or
     * withdrawn; {@code request.not_found} for an unknown notice or an actor no longer an administrator.
     */
    public Notice mail(UUID actorId, UUID id) {
        return inTransaction(actorId, () -> {
            // The row first, then the tier lock, as withdraw does: never the tier lock while a mail holds the row.
            IncidentNoticeRow row = store.lock(id).orElseThrow(() -> refused(actorId, id, "no_notice", notFound()));
            AdministratorChecks.actorUnderLock(accounts, actorId, null, REFUSED);
            if (!row.shown() || !IncidentNoticeRow.MAIL_NONE.equals(row.mailState())) {
                throw refused(actorId, id, "not_sendable", AccountProblems.NOTICE_NOT_SENDABLE);
            }
            return view(startMail(actorId, row));
        });
    }

    /**
     * Withdraws the notice {@code id}: it leaves every screen, and the mails not sent yet are stopped. One withdrawn
     * already stays as it is, not audited again. {@code request.not_found} for an unknown notice or an actor no longer an
     * administrator.
     */
    public void withdraw(UUID actorId, UUID id) {
        inTransaction(actorId, () -> {
            // The row first, then the tier lock, as mail does: never the tier lock while a mail holds the row.
            IncidentNoticeRow row = store.lock(id).orElseThrow(() -> refused(actorId, id, "no_notice", notFound()));
            AdministratorChecks.actorUnderLock(accounts, actorId, null, REFUSED);
            if (!row.shown()) {
                return row;
            }
            Instant now = now();
            boolean stopped = IncidentNoticeRow.MAIL_SENDING.equals(row.mailState());
            IncidentNoticeRow withdrawn = row.withdrawn(now, actorId);
            if (stopped) {
                withdrawn = withdrawn.mailEnded(IncidentNoticeRow.MAIL_STOPPED, now);
            }
            store.update(withdrawn);
            audit.appendBy(actorId, AUDIT_WITHDRAWN, null,
                    Map.of(NOTICE_ID, id, "sent", row.mailSent(), "mailStopped", stopped));
            log.atInfo().addKeyValue("actorId", actorId).addKeyValue(NOTICE_ID, id).addKeyValue("sent", row.mailSent())
                    .log("incident.withdrawn");
            return withdrawn;
        });
    }

    /**
     * One round of every notice being mailed: at most {@value #ROUND} accounts handled, one transaction each; it ends
     * early when the day total waits, a delivery fails or nobody is left. A failure is logged and the next round goes on.
     */
    public void sendRound() {
        List<UUID> sending;
        try {
            sending = store.sending();
        } catch (RuntimeException failure) {
            log.atWarn().addKeyValue("errorType", failure.getClass().getName()).log("incident.mail_round_failed");
            return;
        }
        for (UUID id : sending) {
            try {
                // The notice's id as the owner: the transactions need one, and it holds no library.
                OwnerContext.runAs(id, () -> round(id));
            } catch (RuntimeException failure) {
                log.atWarn().addKeyValue(NOTICE_ID, id).addKeyValue("errorType", failure.getClass().getName())
                        .log("incident.mail_round_failed");
            }
        }
    }

    private enum Step { SENT, SKIPPED, FAILED, WAITING, DONE }

    private void round(UUID id) {
        for (int handled = 0; handled < ROUND; handled++) {
            Step step = Objects.requireNonNull(new TransactionTemplate(transactions.getObject())
                    .execute(status -> step(id)), "a step ends");
            if (step != Step.SENT && step != Step.SKIPPED) {
                return;
            }
        }
    }

    /** Handles the next account of the notice's mailing under the row's lock, and stores the progress. */
    private Step step(UUID id) {
        Optional<IncidentNoticeRow> locked = store.lock(id)
                .filter(row -> row.shown() && IncidentNoticeRow.MAIL_SENDING.equals(row.mailState()));
        if (locked.isEmpty()) {
            return Step.DONE;
        }
        IncidentNoticeRow row = locked.get();
        Instant now = now();
        if (row.mailWaitUntil() != null && clock.instant().isBefore(row.mailWaitUntil())) {
            return Step.WAITING;
        }
        List<AccountRow> next = accounts.recipientsAfter(row.mailCursor(), row.mailUpTo(), 1);
        if (next.isEmpty()) {
            store.update(row.mailEnded(IncidentNoticeRow.MAIL_FINISHED, now));
            audit.append(AUDIT_MAIL_FINISHED, null, Map.of(NOTICE_ID, id, "total", row.mailTotal(), "sent", row.mailSent(),
                    "failed", row.mailFailed()));
            log.atInfo().addKeyValue(NOTICE_ID, id).addKeyValue("total", row.mailTotal())
                    .addKeyValue("sent", row.mailSent()).addKeyValue("failed", row.mailFailed())
                    .log("incident.mail_finished");
            return Step.DONE;
        }
        AccountRow recipientRow = next.getFirst();
        Optional<Account> recipient = accounts.recipient(recipientRow);
        if (recipient.isEmpty()) {
            store.update(row.progressed(recipientRow.id(), row.mailSent(), row.mailFailed(), 0, null));
            return Step.SKIPPED;
        }
        GuardStore.Reservation reservation = guard.mayMailIncident();
        if (!reservation.isReserved()) {
            store.update(row.progressed(row.mailCursor(), row.mailSent(), row.mailFailed(), row.mailAttempts(),
                    reservation.room()));
            log.atInfo().addKeyValue(NOTICE_ID, id).addKeyValue("sent", row.mailSent()).log("incident.mail_waiting");
            return Step.WAITING;
        }
        Account account = recipient.get();
        OutgoingMail mail = mails.incident(account.email(), account.username(),
                Language.fromTag(account.language()).orElse(null), row.textPtBr(), row.textEn());
        try {
            transport.deliver(mail);
        } catch (RuntimeException failed) {
            guard.releaseIncidentMail(reservation.member());
            int attempts = row.mailAttempts() + 1;
            log.atWarn().addKeyValue("kind", mail.kind()).addKeyValue(NOTICE_ID, id).addKeyValue("attempts", attempts)
                    .addKeyValue("failure", failed.getClass().getSimpleName()).log("mail.failed");
            store.update(attempts >= MAX_ATTEMPTS
                    ? row.progressed(recipientRow.id(), row.mailSent(), row.mailFailed() + 1, 0, null)
                    : row.progressed(row.mailCursor(), row.mailSent(), row.mailFailed(), attempts,
                            now.plus(BACK_OFF.get(attempts - 1))));
            return Step.FAILED;
        }
        store.update(row.progressed(recipientRow.id(), row.mailSent() + 1, row.mailFailed(), 0, null));
        return Step.SENT;
    }

    /** Starts the mailing of a row in the caller's transaction, audited; the recipients are fixed here. */
    private IncidentNoticeRow startMail(UUID actorId, IncidentNoticeRow row) {
        UUID upTo = accounts.highestId().orElse(actorId);
        int total = (int) Math.min(Integer.MAX_VALUE, accounts.countRecipients(upTo));
        IncidentNoticeRow started = row.mailStarted(now(), actorId, upTo, total);
        store.update(started);
        audit.appendBy(actorId, AUDIT_MAIL_STARTED, null, Map.of(NOTICE_ID, row.id(), "total", total));
        log.atInfo().addKeyValue("actorId", actorId).addKeyValue(NOTICE_ID, row.id()).addKeyValue("total", total)
                .log("incident.mail_started");
        return started;
    }

    private Notice view(IncidentNoticeRow row) {
        Mail mail = null;
        if (!IncidentNoticeRow.MAIL_NONE.equals(row.mailState())) {
            boolean waiting = IncidentNoticeRow.MAIL_SENDING.equals(row.mailState()) && row.mailWaitUntil() != null
                    && row.mailWaitUntil().isAfter(clock.instant());
            String state = switch (row.mailState()) {
                case IncidentNoticeRow.MAIL_FINISHED -> STATE_FINISHED;
                case IncidentNoticeRow.MAIL_STOPPED -> STATE_STOPPED;
                default -> waiting ? STATE_WAITING : STATE_SENDING;
            };
            // An account confirmed after sending started, with an id up to the last one, is mailed too.
            int total = Math.max(row.mailTotal(), row.mailSent() + row.mailFailed());
            mail = new Mail(state, total, row.mailSent(), row.mailFailed(),
                    waiting ? row.mailWaitUntil() : null, row.mailStartedAt(), row.mailFinishedAt());
        }
        return new Notice(row.id(), row.textPtBr(), row.textEn(), row.publishedAt(), row.withdrawnAt(), mail);
    }

    /**
     * The text stripped, or {@code request.invalid} naming the field: empty, over {@value #MAX_LENGTH} characters, or with
     * a line break or another control character. It stays plain text: nothing in it is ever read as markup.
     */
    static String checked(String field, String text) {
        String stripped = text == null ? "" : text.strip();
        int length = stripped.codePointCount(0, stripped.length());
        boolean plain = stripped.codePoints().noneMatch(point -> Character.getType(point) == Character.CONTROL
                || point == '\u2028' || point == '\u2029');
        if (length < 1 || length > MAX_LENGTH || !plain) {
            throw new ApiException(ApiProblem.forStatus(HttpStatus.BAD_REQUEST.value())
                    .withParams(Map.<String, Object>of("field", field, "min", 1, "max", MAX_LENGTH)));
        }
        return stripped;
    }

    private <T> T inTransaction(UUID actorId, Supplier<T> work) {
        return OwnerContext.callAs(actorId, () -> Objects.requireNonNull(
                new TransactionTemplate(transactions.getObject()).execute(status -> work.get()), "a change answers"));
    }

    private static ApiException refused(UUID actorId, UUID noticeId, String reason, ApiProblem problem) {
        log.atInfo().addKeyValue("actorId", actorId).addKeyValue(NOTICE_ID, noticeId).addKeyValue("reason", reason)
                .log(REFUSED);
        return new ApiException(problem);
    }

    private static ApiProblem notFound() {
        return ApiProblem.forStatus(HttpStatus.NOT_FOUND.value());
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}
