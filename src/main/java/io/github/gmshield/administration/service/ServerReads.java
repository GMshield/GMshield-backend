package io.github.gmshield.administration.service;

import io.github.gmshield.jobs.service.JobCounts;
import io.github.gmshield.limits.service.ServerFigures;
import io.github.gmshield.limits.service.UsageFigures;
import org.springframework.stereotype.Service;

/** The server as administrators read it (Story 9.5): numbers of the whole installation. */
@Service
public class ServerReads {

    private final JobCounts jobs;
    private final ServerFigures server;
    private final UsageFigures usage;

    ServerReads(JobCounts jobs, ServerFigures server, UsageFigures usage) {
        this.jobs = jobs;
        this.server = server;
        this.usage = usage;
    }

    /** The server now; the disk or the memory is null when it cannot be read. */
    public record State(JobCounts.Counts jobs, ServerFigures.Disk disk, ServerFigures.Memory memory, long costNanos) {
    }

    public State state() {
        return new State(jobs.ingestion(), server.disk().orElse(null), server.memory().orElse(null),
                usage.installationCostNanos());
    }
}
