package io.github.gmshield.accounts.data;

import java.time.Instant;
import java.util.UUID;

/**
 * One row of {@code incident_notice} (Story 10.3): a security-incident notice in pt-BR and en, who published it and when,
 * whether and when it was withdrawn, and its mailing: the state ({@value #MAIL_NONE}, {@value #MAIL_SENDING},
 * {@value #MAIL_FINISHED}, {@value #MAIL_STOPPED}), who started it and when, the highest account id it reaches, the last
 * account handled, the counts, the failed rounds of the next account and when the day total has room again. Its
 * {@code toString} shows ids, the state and the counts, never the texts.
 */
public record IncidentNoticeRow(
        UUID id, String textPtBr, String textEn, Instant publishedAt, UUID publishedBy, Instant withdrawnAt,
        UUID withdrawnBy, String mailState, Instant mailStartedAt, UUID mailStartedBy, UUID mailUpTo, UUID mailCursor,
        int mailTotal, int mailSent, int mailFailed, int mailAttempts, Instant mailWaitUntil, Instant mailFinishedAt) {

    public static final String MAIL_NONE = "none";
    public static final String MAIL_SENDING = "sending";
    public static final String MAIL_FINISHED = "finished";
    public static final String MAIL_STOPPED = "stopped";

    /** A notice just published, not withdrawn, never mailed. */
    public static IncidentNoticeRow published(UUID id, String textPtBr, String textEn, Instant at, UUID by) {
        return new IncidentNoticeRow(id, textPtBr, textEn, at, by, null, null, MAIL_NONE, null, null, null, null, 0, 0, 0,
                0, null, null);
    }

    /** Whether it is shown: not withdrawn. */
    public boolean shown() {
        return withdrawnAt == null;
    }

    /** A copy whose mailing started at {@code at} by {@code by}, to {@code total} accounts up to {@code upTo}. */
    public IncidentNoticeRow mailStarted(Instant at, UUID by, UUID upTo, int total) {
        return new IncidentNoticeRow(id, textPtBr, textEn, publishedAt, publishedBy, withdrawnAt, withdrawnBy, MAIL_SENDING,
                at, by, upTo, null, total, 0, 0, 0, null, null);
    }

    /** A copy with this progress. */
    public IncidentNoticeRow progressed(UUID cursor, int sent, int failed, int attempts, Instant waitUntil) {
        return new IncidentNoticeRow(id, textPtBr, textEn, publishedAt, publishedBy, withdrawnAt, withdrawnBy, mailState,
                mailStartedAt, mailStartedBy, mailUpTo, cursor, mailTotal, sent, failed, attempts, waitUntil,
                mailFinishedAt);
    }

    /** A copy whose mailing ended at {@code at} in {@code state} (finished or stopped). */
    public IncidentNoticeRow mailEnded(String state, Instant at) {
        return new IncidentNoticeRow(id, textPtBr, textEn, publishedAt, publishedBy, withdrawnAt, withdrawnBy, state,
                mailStartedAt, mailStartedBy, mailUpTo, mailCursor, mailTotal, mailSent, mailFailed, mailAttempts, null, at);
    }

    /** A copy withdrawn at {@code at} by {@code by}. */
    public IncidentNoticeRow withdrawn(Instant at, UUID by) {
        return new IncidentNoticeRow(id, textPtBr, textEn, publishedAt, publishedBy, at, by, mailState, mailStartedAt,
                mailStartedBy, mailUpTo, mailCursor, mailTotal, mailSent, mailFailed, mailAttempts, mailWaitUntil,
                mailFinishedAt);
    }

    @Override
    public String toString() {
        return "IncidentNoticeRow[id=" + id + ", shown=" + shown() + ", mailState=" + mailState + ", total=" + mailTotal
                + ", sent=" + mailSent + ", failed=" + mailFailed + ", attempts=" + mailAttempts + "]";
    }
}
