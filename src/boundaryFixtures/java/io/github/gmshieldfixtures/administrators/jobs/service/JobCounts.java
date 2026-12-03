package io.github.gmshieldfixtures.administrators.jobs.service;

/** Fixture: the one class of jobs an administration may use (Story 9.5). */
public class JobCounts {

    /** What it answers. */
    public record Counts(long waiting) {
    }

    public Counts read() {
        return new Counts(0);
    }
}
