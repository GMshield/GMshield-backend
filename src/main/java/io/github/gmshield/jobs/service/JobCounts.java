package io.github.gmshield.jobs.service;

import io.github.gmshield.jobs.data.JobStorage;
import io.github.gmshield.jobs.data.JobStore;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/** How many jobs there are, and nothing else about them: the one class of this module administrators may use (AD-30). */
@Service
public class JobCounts {

    /** How far back a failed job is counted. */
    static final Duration FAILED_WITHIN = Duration.ofDays(7);

    private final JobStorage storage;
    private final ObjectProvider<Clock> clock;

    JobCounts(JobStorage storage, ObjectProvider<Clock> clock) {
        this.storage = storage;
        this.clock = clock;
    }

    /** The jobs waiting (those offered included), running, and failed in the last 7 days. */
    public record Counts(long waiting, long running, long failed) {
    }

    /** The counts of the ingestion lane, of every account. */
    public Counts ingestion() {
        Instant since = clock.getIfAvailable(Clock::systemUTC).instant().minus(FAILED_WITHIN);
        String lane = Lane.INGESTION.code();
        JobStore jobs = storage.joined();
        return new Counts(jobs.count(lane, Set.of(JobState.WAITING, JobState.OFFERED)),
                jobs.count(lane, Set.of(JobState.RUNNING)), jobs.failedSince(lane, since));
    }
}
