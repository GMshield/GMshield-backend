package io.github.gmshield.accounts.service;

import io.github.gmshield.accounts.data.GuardStore;
import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.vault.service.Vault;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/**
 * Slows down guessing and message abuse (Story 8.5), with counters in Redis ({@link GuardStore}) under
 * {@code gmshield:guard:}. The thresholds are {@link GuardSettings}; below, the defaults.
 *
 * <p><b>Guessing.</b> A password sign-in counts on two keys: the login as typed, stripped and lower-cased, as
 * {@code vault.tokenHash("guard-login", login)} whether or not it names an account (so a username and an address are
 * separate counters, and a 429 never links an address to an account), and the client address. A current password on
 * the Account page counts on the account's own key ({@code sign-in:account:<id>}), which only those checks read. At 5
 * or more counted attempts, the next one is refused until {@code last + 1 min x 2^(count - 5)} (at most the forget-after
 * time): it neither checks the password nor counts. Check and count are one atomic step, so attempts sent at once
 * cannot pass the threshold together. Success undoes its own count: it clears the login key (or the account key) and
 * gives back its unit on the address key, so one owned account cannot reset an address. A successful recovery reset
 * clears the account's key and both of its login keys. A key is forgotten 24 h after its last count.
 *
 * <p><b>Requests.</b> Every sign-up and recovery request counts per client address, each kind on its own key, with the
 * same waits, checked and counted atomically; one refused for its input gives its unit back.
 *
 * <p><b>Mails.</b> Each address gets at most 3 mails per hour, counted from its first; a further mail is not sent
 * (logged {@code mail.limited} by kind) and the answer is unchanged. A flow whose mail carries a link reserves the mail
 * first ({@link #mayMail}) and saves the link only when it may go, so the last link sent keeps working. The notices of a
 * change already made (password changed, email changed, Google linked) are exempt from that limit but count toward the
 * day total. Once 400 mails went out in the last 24 h, the requests that mail (sign-up, "Enviar de novo", recovery,
 * email change) are refused before any lookup, until the oldest mail leaves the window, and any other mail but a notice
 * is held back.
 *
 * <p><b>Incident notices</b> (Story 10.3) count toward the same day total, but only while it holds fewer than
 * {@link GuardSettings#incidentMailsPerDay} (300) mails, so the rest stays free for the mails of accounts; they have no
 * limit per address ({@link #mayMailIncident}).
 *
 * <p>A refusal is {@code request.too_many_attempts} or {@code request.mail_limit} (429) with
 * {@code params.retryAfterSeconds}; it comes before anything that reveals an account. Without a client address only the
 * address counters are skipped. Keys hold ids or keyed hashes only, and the log ids, kinds and counts only.
 */
@Service
public class Guard {

    /** The requests counted per client address. */
    public static final String SIGN_UP = "sign-up";
    public static final String RECOVERY = "recovery";
    static final Duration DAY = Duration.ofHours(24);
    /** The notices of a change already made: exempt from the per-address limit. */
    static final Set<String> NOTICES =
            Set.of(OutgoingMail.PASSWORD_CHANGED, OutgoingMail.EMAIL_CHANGED, OutgoingMail.GOOGLE_LINKED);
    static final String LOGIN_PURPOSE = "guard-login";
    static final String ADDRESS_PURPOSE = "guard-address";
    static final String MAIL_PURPOSE = "guard-mail";
    private static final Set<String> REQUESTS = Set.of(SIGN_UP, RECOVERY);
    private static final Logger log = LoggerFactory.getLogger(Guard.class);

    private final GuardStore store;
    private final GuardSettings settings;
    private final Vault vault;
    private final Clock clock;

    Guard(GuardStore store, GuardSettings settings, Vault vault, ObjectProvider<Clock> clock) {
        this.store = store;
        this.settings = settings;
        this.vault = vault;
        this.clock = clock.getIfAvailable(Clock::systemUTC);
    }

    /**
     * The keys of one counted sign-in attempt, the login's and the client address's when there is one, and when it was
     * counted.
     */
    public record Attempt(String login, String address, Instant at) {
        @Override
        public String toString() {
            return "Attempt[hidden]";
        }
    }

    /**
     * Before a password sign-in, in one atomic step: {@code request.too_many_attempts} while the login or the client
     * address waits; otherwise the attempt is counted on both and its keys answered, for {@link #signInSucceeded}.
     */
    public Attempt checkSignIn(String login, ClientAddress client) {
        String loginKey = loginSubject(login == null ? "" : login);
        String address = client == null ? null : "sign-in:address:" + addressHash(client);
        List<String> subjects = new ArrayList<>(List.of(loginKey));
        if (address != null) {
            subjects.add(address);
        }
        return new Attempt(loginKey, address, count("sign_in", subjects));
    }

    /** A failed password sign-in: it was counted already; logged. */
    public void signInFailed(Attempt attempt) {
        long count = store.failures(attempt.login()).map(GuardStore.Failures::count).orElse(0L);
        log.atInfo().addKeyValue("kind", "sign_in").addKeyValue("failures", count).log("guard.failed");
    }

    /** A sign-in with the right password: clears the login key and gives back its unit on the address key. */
    public void signInSucceeded(Attempt attempt) {
        store.clear(attempt.login());
        if (attempt.address() != null) {
            store.release(attempt.address(), attempt.at());
        }
    }

    /**
     * Before the current password is checked on the Account page, in one atomic step: {@code request.too_many_attempts}
     * while the account's key waits; otherwise the try is counted on it.
     */
    public void checkCurrentPassword(UUID accountId) {
        count("current_password", List.of(accountSubject(accountId)));
    }

    /** A wrong current password: it was counted already; logged. */
    public void currentPasswordFailed(UUID accountId) {
        long count = store.failures(accountSubject(accountId)).map(GuardStore.Failures::count).orElse(0L);
        log.atInfo().addKeyValue("accountId", accountId).addKeyValue("kind", "current_password")
                .addKeyValue("failures", count).log("guard.failed");
    }

    /** The right current password: clears the account key. */
    public void currentPasswordMatched(UUID accountId) {
        store.clear(accountSubject(accountId));
    }

    /** After a recovery reset: clears the account's key and the login keys of its username and address. */
    public void accountReset(Account account) {
        store.clear(accountSubject(account.id()));
        store.clear(loginSubject(account.username()));
        store.clear(loginSubject(account.email()));
    }

    /**
     * Before a sign-up or a recovery request, in one atomic step: {@code request.too_many_attempts} while the client
     * address waits; otherwise the request is counted on its kind's key, and when it was counted is answered (null
     * without an address), for {@link #requestRefused}.
     */
    public Instant checkRequest(String kind, ClientAddress client) {
        if (client == null) {
            return null;
        }
        return count(kind.replace('-', '_'), List.of(requestSubject(kind, client)));
    }

    /** A sign-up or recovery request counted at {@code countedAt} and refused for its input: its unit is given back. */
    public void requestRefused(String kind, ClientAddress client, Instant countedAt) {
        if (client != null && countedAt != null) {
            store.release(requestSubject(kind, client), countedAt);
        }
    }

    /**
     * Before a request that mails (sign-up, "Enviar de novo", recovery, email change), before any lookup:
     * {@code request.mail_limit} once the day total is reached, until the oldest mail leaves the window.
     */
    public void checkMailDay() {
        Instant now = clock.instant();
        GuardStore.MailWindow day = store.mailsSince(now.minus(DAY));
        if (day.count() < settings.mailsPerDay()) {
            return;
        }
        Instant free = day.oldest() == null ? now.plus(DAY) : day.oldest().plus(DAY);
        long wait = seconds(free.isAfter(now) ? Duration.between(now, free) : Duration.ofSeconds(1));
        log.atWarn().addKeyValue("kind", "mail_day").addKeyValue("retryAfterSeconds", wait).log("guard.refused");
        throw new ApiException(AccountProblems.mailLimit(wait));
    }

    /**
     * Reserves a mail of {@code kind} to {@code address} (see the class), in one atomic step: true when it may go out,
     * counted toward the day total. A notice always may; any other mail not at the day total, nor past the address's
     * limit for the hour. A mail that may not is logged {@code mail.limited} by its kind and must not be sent, nor its
     * link saved.
     */
    public boolean mayMail(String address, String kind) {
        String subject = NOTICES.contains(kind) ? null
                : "mail:" + hex(vault.tokenHash(MAIL_PURPOSE, address == null ? "" : address.strip().toLowerCase(Locale.ROOT)));
        GuardStore.MailVerdict verdict = store.reserveMail(subject, clock.instant(), settings.mailsPerAddressPerHour(),
                settings.mailsPerDay());
        if (verdict == GuardStore.MailVerdict.RESERVED) {
            return true;
        }
        log.atInfo().addKeyValue("kind", kind)
                .addKeyValue("limit", verdict == GuardStore.MailVerdict.DAY_FULL ? "day" : "address").log("mail.limited");
        return false;
    }

    /**
     * Reserves one mail of an incident notice (Story 10.3), in one atomic step: when it may go out, counted toward the day
     * total, the reservation's member, to give back with {@link #releaseIncidentMail} when the delivery fails; otherwise,
     * while the day already holds the incident share of mails, when it will have room (logged {@code mail.limited}).
     */
    public GuardStore.Reservation mayMailIncident() {
        GuardStore.Reservation reservation = store.reserveMailBelow(clock.instant(), settings.incidentMailsPerDay());
        if (!reservation.isReserved()) {
            log.atInfo().addKeyValue("kind", OutgoingMail.INCIDENT).addKeyValue("limit", "incident_day")
                    .log("mail.limited");
        }
        return reservation;
    }

    /**
     * Gives back the place of an incident mail whose delivery failed, so an outage does not use up the day's share. A
     * failure to give it back is logged and leaves the place counted until the window drops it.
     */
    public void releaseIncidentMail(String member) {
        try {
            store.releaseMail(member);
        } catch (RuntimeException failure) {
            log.atWarn().addKeyValue("kind", OutgoingMail.INCIDENT).addKeyValue("errorType", failure.getClass().getName())
                    .log("mail.release_failed");
        }
    }

    /** Checks and counts an attempt on its keys, or refuses it with the wait; answers when it was counted. */
    private Instant count(String kind, List<String> subjects) {
        Instant now = clock.instant();
        Optional<Duration> wait = store.attempt(subjects, now, limits());
        if (wait.isPresent()) {
            long seconds = seconds(wait.get());
            log.atInfo().addKeyValue("kind", kind).addKeyValue("retryAfterSeconds", seconds).log("guard.refused");
            throw new ApiException(AccountProblems.tooManyAttempts(seconds));
        }
        return now;
    }

    private GuardStore.Limits limits() {
        return new GuardStore.Limits(settings.failuresBeforeWait(), settings.firstWait(), settings.forgetAfter());
    }

    /** The wait after {@code count} counted attempts (see {@link GuardStore#waitAfter}). */
    Duration waitAfter(long count) {
        return GuardStore.waitAfter(count, limits());
    }

    private String loginSubject(String login) {
        return "sign-in:login:" + hex(vault.tokenHash(LOGIN_PURPOSE, login.strip().toLowerCase(Locale.ROOT)));
    }

    private String requestSubject(String kind, ClientAddress client) {
        if (!REQUESTS.contains(kind)) {
            throw new IllegalArgumentException("not a counted request");
        }
        return kind + ":address:" + addressHash(client);
    }

    private String addressHash(ClientAddress client) {
        return hex(vault.tokenHash(ADDRESS_PURPOSE, client.counted()));
    }

    private static String accountSubject(UUID accountId) {
        return "sign-in:account:" + accountId;
    }

    /** Whole seconds, rounded up, at least 1. */
    static long seconds(Duration wait) {
        long millis = wait.toMillis();
        return Math.max(1, (millis + 999) / 1000);
    }

    private static String hex(byte[] hash) {
        return HexFormat.of().formatHex(hash);
    }
}
