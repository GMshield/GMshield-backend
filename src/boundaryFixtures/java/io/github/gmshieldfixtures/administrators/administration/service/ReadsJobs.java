package io.github.gmshieldfixtures.administrators.administration.service;

import io.github.gmshieldfixtures.administrators.jobs.service.Jobs;

/** Fixture: forbidden (Story 9.5). */
public class ReadsJobs {

    public String read(Jobs source) {
        return source.read();
    }
}
