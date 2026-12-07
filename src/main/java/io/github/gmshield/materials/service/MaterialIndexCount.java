package io.github.gmshield.materials.service;

import io.github.gmshield.jobs.service.IndexedSources;
import io.github.gmshield.jobs.service.Jobs;
import io.github.gmshield.materials.data.IndexChangeRow;
import io.github.gmshield.materials.data.IndexStore;
import io.github.gmshield.materials.data.MaterialStore;
import io.github.gmshield.materials.data.StaleIndexes;
import io.github.gmshield.materials.data.VersionRow;
import io.github.gmshield.shared.service.OwnerContext;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * The material versions an index count compares (Story 10.6 part A, {@link IndexedSources} of kind {@value #KIND}). A
 * version is complete when it is {@code ready} or {@code superseded} (a superseded version keeps its points), records an
 * index recipe, and has no unended index change. It should hold one point per passage row, and one per record a records
 * run of it would read now ({@link ExtractedRecords#firstPages}: a deleted record is not one).
 *
 * <p>{@link #recount}, with the version locked: unless it is no longer complete, or an index change of it ended after the
 * count was created, a version short of passage points gets a new set of index changes ({@link IndexChanges#start}),
 * and one short of record points only its records runs again ({@link IndexChanges#reconcile} under its own recipe, the
 * path a records run that failed for good takes). More points than expected changes nothing. Lines name ids and counts.
 */
@Service
class MaterialIndexCount implements IndexedSources {

    static final String KIND = "version";
    private static final Set<String> INDEXED = Set.of(Materials.READY, Materials.SUPERSEDED);
    private static final Logger log = LoggerFactory.getLogger(MaterialIndexCount.class);

    private final StaleIndexes stale;
    private final MaterialStore materials;
    private final IndexStore index;
    private final IndexChanges changes;
    private final ExtractedRecords records;
    private final Jobs jobs;

    MaterialIndexCount(StaleIndexes stale, MaterialStore materials, IndexStore index, IndexChanges changes,
                       ExtractedRecords records, Jobs jobs) {
        this.stale = stale;
        this.materials = materials;
        this.index = index;
        this.changes = changes;
        this.records = records;
        this.jobs = jobs;
    }

    @Override
    public String kind() {
        return KIND;
    }

    @Override
    public List<UUID> owners(String recipe) {
        return stale.indexedOwners();
    }

    @Override
    public List<UUID> complete(String recipe) {
        return materials.indexedVersions().stream().map(VersionRow::id).filter(id -> !changes.pending(id)).toList();
    }

    @Override
    public Recount recount(UUID source, Instant since, long passages, long recordPoints) {
        UUID owner = OwnerContext.require();
        // The lock orders this with an accept, a discard, a reconcile, a retry and an index change's completion; the
        // version and its index changes are read again after it.
        Optional<VersionRow> locked = materials.lockVersion(source)
                .filter(version -> INDEXED.contains(version.state()) && version.indexRecipe() != null);
        List<IndexChangeRow> set = index.changes(source);
        List<UUID> jobIds = set.stream().map(IndexChangeRow::jobId).toList();
        if (locked.isEmpty() || !jobs.unended(jobIds).isEmpty() || jobs.endedSince(jobIds, since)) {
            log.atInfo().addKeyValue("ownerId", owner).addKeyValue("versionId", source)
                    .log("index.count_version_skipped");
            return Recount.SKIPPED;
        }
        VersionRow version = locked.get();
        long expectedPassages = materials.countPassages(source, 0, Integer.MAX_VALUE);
        long expectedRecords = records.firstPages(source).size();
        Recount outcome;
        int created = 0;
        if (passages < expectedPassages) {
            created = changes.start(version);
            outcome = Recount.INDEXED_AGAIN;
        } else if (recordPoints < expectedRecords) {
            created = changes.reconcile(version, version.indexRecipe());
            // reconcile replaces the whole set when no passages run reports the version's recipe (a version with no
            // passage, for one): then it was indexed again, not only its records.
            outcome = passagesIndexed(set, version.indexRecipe()) ? Recount.RECORDS_AGAIN : Recount.INDEXED_AGAIN;
        } else {
            outcome = Recount.PRESENT;
        }
        log.atInfo().addKeyValue("ownerId", owner).addKeyValue("versionId", source).addKeyValue("passages", passages)
                .addKeyValue("expectedPassages", expectedPassages).addKeyValue("records", recordPoints)
                .addKeyValue("expectedRecords", expectedRecords).addKeyValue("outcome", outcome)
                .addKeyValue("jobs", created).log("index.count_version");
        return outcome;
    }

    /** Whether {@link IndexChanges#reconcile} keeps this set's passages runs, as it decides it. */
    private static boolean passagesIndexed(List<IndexChangeRow> set, String recipe) {
        List<IndexChangeRow> passagesRuns = set.stream().filter(row -> !row.records()).toList();
        return !passagesRuns.isEmpty() && passagesRuns.stream().allMatch(row -> recipe.equals(row.recipe()));
    }
}
