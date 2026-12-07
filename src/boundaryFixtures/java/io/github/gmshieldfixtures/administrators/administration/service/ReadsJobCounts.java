package io.github.gmshieldfixtures.administrators.administration.service;

import io.github.gmshieldfixtures.administrators.jobs.service.JobCounts;

/** Fixture: allowed (Story 9.5). */
public class ReadsJobCounts {

    public String read(JobCounts source) {
        return "" + source.read().waiting();
    }
}
