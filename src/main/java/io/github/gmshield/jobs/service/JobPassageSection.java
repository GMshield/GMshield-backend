package io.github.gmshield.jobs.service;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * The section of its material a passage belongs to, as a job's handler serves it to the worker (internal contract
 * 1.39.0), or its chapter (1.42.0): the id asked, then the run's passages in reading order, its own among them.
 * {@code toString} names the id and the count only.
 */
public record JobPassageSection(UUID id, List<JobPassage> passages) {

    public JobPassageSection {
        Objects.requireNonNull(id, "id");
        passages = List.copyOf(passages);
    }

    @Override
    public String toString() {
        return "JobPassageSection[id=" + id + ", passages=" + passages.size() + "]";
    }
}
