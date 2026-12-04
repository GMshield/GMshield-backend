package io.github.gmshield.accounts.data;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * The counters that slow down guessing and message abuse (Story 8.5), under {@code gmshield:guard:<subject>}. A subject
 * is built by the caller from lower-case words and an account id or the hex of a keyed hash; it never holds an
 * address, a login or an IP. Every check that counts is one atomic step, so attempts sent at once cannot pass the
 * threshold together.
 *
 * <ul>
 *   <li>Attempt counters: a count and the time of the last counted attempt, forgotten {@code forgetAfter} after it.</li>
 *   <li>Mail counters per address: a count that starts its window at the first mail ({@code INCR}, then
 *       {@code PEXPIRE NX}).</li>
 *   <li>The day window: the send times of every mail of the last 24 hours, as a sorted set.</li>
 * </ul>
 */
public interface GuardStore {

    /** Past this the doubling stops growing; the forget-after time caps the wait long before. */
    int MAX_DOUBLINGS = 30;

    /** An attempt counter: how many attempts count, and when the last one was. */
    record Failures(long count, Instant lastFailure) {
    }

    /** The mails of the window: how many, and when the oldest was sent (null when none). */
    record MailWindow(long count, Instant oldest) {
    }

    /** The thresholds an attempt is judged by. */
    record Limits(long threshold, Duration firstWait, Duration forgetAfter) {
    }

    /** What a mail's reservation decided. */
    enum MailVerdict {
        /** Counted toward the day (and the address's hour): it may go out. */
        RESERVED,
        /** The address had its mails of the hour: held back, not counted toward the day. */
        ADDRESS_FULL,
        /** The day total is reached: held back. */
        DAY_FULL
    }

    /** The counter of a subject, if one is kept. */
    Optional<Failures> failures(String subject);

    /**
     * In one atomic step: when any subject waits (at least {@code threshold} counted, and the last one less than the
     * wait ago), answers the longest wait and counts nothing; otherwise counts one attempt at {@code now} on every
     * subject, each kept {@code forgetAfter} from now, and answers empty.
     */
    Optional<Duration> attempt(List<String> subjects, Instant now, Limits limits);

    /**
     * Gives back one attempt of a subject counted at {@code countedAt}; none left forgets it. When no attempt was counted
     * since, the last time is set back to the epoch, so a give-back never starts a wait; otherwise it stays.
     */
    void release(String subject, Instant countedAt);

    /** Forgets the counter of a subject. */
    void clear(String subject);

    /** The mails sent after {@code since}; older ones are dropped first. */
    MailWindow mailsSince(Instant since);

    /**
     * In one atomic step, drops the mails sent at or before {@code now - day}; then, for a mail with an address subject,
     * holds it back when the day has {@code perDay} mails or the address's hour (counted from its first mail) passes
     * {@code perHour}; otherwise (and always for a notice, {@code subject} null) adds it to the day window.
     */
    MailVerdict reserveMail(String subject, Instant now, int perHour, int perDay);

    /**
     * In one atomic step (Story 10.3: the incident notices' share of the day), drops the mails sent at or before
     * {@code now - day}; then adds a mail to the day window while it holds fewer than {@code total} mails, and answers the
     * member it added; otherwise adds nothing and answers when the window will hold fewer than {@code total} again.
     */
    Reservation reserveMailBelow(Instant now, int total);

    /** Takes a mail {@link #reserveMailBelow} added out of the day window again (its delivery failed); none, nothing. */
    void releaseMail(String member);

    /** What {@link #reserveMailBelow} answered: the member added to the day window, or when the window has room. */
    record Reservation(String member, Instant room) {
        public static Reservation reserved(String member) {
            return new Reservation(member, null);
        }

        public static Reservation waitUntil(Instant room) {
            return new Reservation(null, room);
        }

        public boolean isReserved() {
            return member != null;
        }
    }

    /** The wait after {@code count} counted attempts: the first wait, doubled for each past the threshold, capped. */
    static Duration waitAfter(long count, Limits limits) {
        long doublings = Math.clamp(count - limits.threshold(), 0, MAX_DOUBLINGS);
        Duration wait = limits.firstWait().multipliedBy(1L << doublings);
        return wait.compareTo(limits.forgetAfter()) > 0 ? limits.forgetAfter() : wait;
    }
}
