package io.github.gmshield.jobs.data;

import java.util.UUID;

/**
 * One row of {@code index_count_source} (Story 10.6 part A): one source an {@code index.count} job lists, at its
 * position in the job's input, with the word of the module that keeps it ({@code version} or {@code artifact}). Ids
 * only.
 */
public record IndexCountSourceRow(UUID jobId, UUID ownerId, int position, String kind, UUID sourceId) {
}
