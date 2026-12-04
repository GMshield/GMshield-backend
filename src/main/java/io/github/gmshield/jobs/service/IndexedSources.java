package io.github.gmshield.jobs.service;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * The sources whose points the index count compares (Story 10.6 part A, AD-30), one kind per feature module that keeps
 * index sources ({@code materials}: a material version; {@code artifacts}: an artifact), a Spring bean each. This
 * module depends on no feature module: {@link IndexCount} lists and compares them only through this port. Ids and counts
 * only, never content.
 */
public interface IndexedSources {

    /** What one source of the kind holds, compared with the points the worker counted. */
    enum Recount {
        /** Every expected point is there (more is fine): nothing created. */
        PRESENT,
        /** No longer complete, or an index change of it ended after the count was created: nothing created. */
        SKIPPED,
        /** Passage points (or, for an artifact, its one point) were missing: a new set of index jobs. */
        INDEXED_AGAIN,
        /** Only record points were missing: its records runs again. */
        RECORDS_AGAIN
    }

    /** The word naming the kind in an index count's rows: {@code [a-z]{1,16}}, one per bean. */
    String kind();

    /**
     * The owners, of every owner, that may hold a complete source of this kind, in a read of its own: ids only, for the
     * count that then visits each one as that owner. {@code recipe} is the worker's last stated one; a kind may use it
     * or not (an artifact is complete only under it, a material version under whatever recipe it records).
     */
    List<UUID> owners(String recipe);

    /**
     * The bound owner's complete sources of this kind, as the kind defines them ({@code recipe} as for
     * {@link #owners}), in the caller's transaction, in a stable order: their ids, as the worker's points name them in
     * {@code source}.
     */
    List<UUID> complete(String recipe);

    /**
     * Compares the bound owner's source with the points the worker counted ({@code passages}: points without a record
     * type; {@code records}: a record's or an artifact's points), in the caller's transaction, with the source locked:
     * unless it is no longer complete, or an index change of it ended after {@code since} (when the count was created),
     * a source with fewer points than it should hold gets new index jobs through its module's own paths.
     */
    Recount recount(UUID source, Instant since, long passages, long records);
}
