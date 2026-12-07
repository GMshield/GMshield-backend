package io.github.gmshield.accounts.service;

import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * The thresholds of the guard (Story 8.5), Spring properties that the environment overrides ({@code application.yaml},
 * {@code gmshield.guard}): {@code failures-before-wait} counted attempts (per typed login and per client address for a
 * sign-in, per account for the Account page's current password) or requests per client address before a wait
 * ({@code GMSHIELD_GUARD_FAILURES_BEFORE_WAIT}, default 5); the first wait ({@code GMSHIELD_GUARD_FIRST_WAIT}, 1 min, at
 * least 1 ms), doubled with each further one; a counter is forgotten this long after its last count
 * ({@code GMSHIELD_GUARD_FORGET_AFTER}, 24 h, from 1 ms to 30 days); mails per address per hour
 * ({@code GMSHIELD_GUARD_MAILS_PER_ADDRESS_PER_HOUR}, 3); mails per rolling day ({@code GMSHIELD_GUARD_MAILS_PER_DAY},
 * 400, below Gmail's limit of about 500); of those, at most this many mails of incident notices (Story 10.3,
 * {@code GMSHIELD_GUARD_INCIDENT_MAILS_PER_DAY}, 300, from 1 to the day total), so the rest stays free for the mails of
 * accounts. A start with a value out of range is refused, naming the settings only.
 */
@Component
public class GuardSettings {

    static final int MAX_FAILURES_BEFORE_WAIT = 1000;
    static final int MAX_MAILS_PER_DAY = 2000;
    /** The shortest wait or memory that still counts: a shorter one would turn the limits off. */
    static final Duration MIN_DURATION = Duration.ofMillis(1);
    static final Duration MAX_FORGET_AFTER = Duration.ofDays(30);

    private final int failuresBeforeWait;
    private final Duration firstWait;
    private final Duration forgetAfter;
    private final int mailsPerAddressPerHour;
    private final int mailsPerDay;
    private final int incidentMailsPerDay;

    GuardSettings(@Value("${gmshield.guard.failures-before-wait:5}") int failuresBeforeWait,
                  @Value("${gmshield.guard.first-wait:1m}") Duration firstWait,
                  @Value("${gmshield.guard.forget-after:24h}") Duration forgetAfter,
                  @Value("${gmshield.guard.mails-per-address-per-hour:3}") int mailsPerAddressPerHour,
                  @Value("${gmshield.guard.mails-per-day:400}") int mailsPerDay,
                  @Value("${gmshield.guard.incident-mails-per-day:300}") int incidentMailsPerDay) {
        boolean valid = failuresBeforeWait >= 1 && failuresBeforeWait <= MAX_FAILURES_BEFORE_WAIT
                && atLeastOneMilli(firstWait) && atLeastOneMilli(forgetAfter) && firstWait.compareTo(forgetAfter) <= 0
                && forgetAfter.compareTo(MAX_FORGET_AFTER) <= 0
                && mailsPerAddressPerHour >= 1 && mailsPerAddressPerHour <= mailsPerDay
                && mailsPerDay <= MAX_MAILS_PER_DAY
                && incidentMailsPerDay >= 1 && incidentMailsPerDay <= mailsPerDay;
        if (!valid) {
            throw new IllegalStateException("setting.invalid: GMSHIELD_GUARD_FAILURES_BEFORE_WAIT,"
                    + " GMSHIELD_GUARD_FIRST_WAIT, GMSHIELD_GUARD_FORGET_AFTER, GMSHIELD_GUARD_MAILS_PER_ADDRESS_PER_HOUR,"
                    + " GMSHIELD_GUARD_MAILS_PER_DAY, GMSHIELD_GUARD_INCIDENT_MAILS_PER_DAY");
        }
        this.failuresBeforeWait = failuresBeforeWait;
        this.firstWait = firstWait;
        this.forgetAfter = forgetAfter;
        this.mailsPerAddressPerHour = mailsPerAddressPerHour;
        this.mailsPerDay = mailsPerDay;
        this.incidentMailsPerDay = incidentMailsPerDay;
    }

    public int failuresBeforeWait() {
        return failuresBeforeWait;
    }

    public Duration firstWait() {
        return firstWait;
    }

    public Duration forgetAfter() {
        return forgetAfter;
    }

    public int mailsPerAddressPerHour() {
        return mailsPerAddressPerHour;
    }

    public int mailsPerDay() {
        return mailsPerDay;
    }

    /** The mails of incident notices that may go out in a rolling day, counted in {@link #mailsPerDay} (Story 10.3). */
    public int incidentMailsPerDay() {
        return incidentMailsPerDay;
    }

    private static boolean atLeastOneMilli(Duration duration) {
        return duration != null && duration.compareTo(MIN_DURATION) >= 0;
    }
}
