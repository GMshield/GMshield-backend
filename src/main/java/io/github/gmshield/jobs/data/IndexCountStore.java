package io.github.gmshield.jobs.data;

import java.util.List;
import java.util.UUID;

/**
 * {@code index_count_source} (Story 10.6 part A), the input of an {@code index.count} job: the sources it lists, in
 * order. Not a library table, like {@code job}: every statement names the owner, and joins the caller's transaction.
 * A row goes with its job ({@code on delete cascade}) or once the job ended ({@link #deleteOf}).
 */
public interface IndexCountStore {

    /** Records the sources of {@code owner}'s new job, in the caller's transaction. */
    void insert(List<IndexCountSourceRow> rows);

    /** The sources of {@code owner}'s job {@code jobId}, by position; empty for another owner's or an unknown job. */
    List<IndexCountSourceRow> of(UUID jobId, UUID owner);

    /** Deletes the sources of {@code owner}'s job {@code jobId}; answers how many went. */
    int deleteOf(UUID jobId, UUID owner);
}
