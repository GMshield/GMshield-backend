package io.github.gmshield.artifacts.service;

import io.github.gmshield.artifacts.data.StaleArtifacts;
import io.github.gmshield.jobs.service.IndexedSources;
import io.github.gmshield.shared.service.OwnerContext;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * The artifacts an index count compares (Story 10.6 part A, {@link IndexedSources} of kind {@value #KIND}). An artifact
 * is complete when its newest version has an {@code artifact_index} row under the worker's current recipe, no index job
 * of it is unended and its campaign is still readable ({@link ArtifactIndexing#completeUnder}). It should hold one
 * point, a record's (the worker indexes it as a records run of one record): an artifact without it gets a new index job
 * ({@link ArtifactIndexing#recount}). Lines name ids and counts.
 */
@Service
class ArtifactIndexCount implements IndexedSources {

    static final String KIND = "artifact";
    private static final Logger log = LoggerFactory.getLogger(ArtifactIndexCount.class);

    private final StaleArtifacts stale;
    private final ArtifactIndexing indexing;

    ArtifactIndexCount(StaleArtifacts stale, ArtifactIndexing indexing) {
        this.stale = stale;
        this.indexing = indexing;
    }

    @Override
    public String kind() {
        return KIND;
    }

    @Override
    public List<UUID> owners(String recipe) {
        return stale.indexedOwners(recipe);
    }

    @Override
    public List<UUID> complete(String recipe) {
        return indexing.completeUnder(recipe);
    }

    @Override
    public Recount recount(UUID source, Instant since, long passages, long records) {
        Recount outcome = indexing.recount(source, since, records);
        log.atInfo().addKeyValue("ownerId", OwnerContext.require()).addKeyValue("artifactId", source)
                .addKeyValue("passages", passages).addKeyValue("records", records).addKeyValue("outcome", outcome)
                .log("index.count_artifact");
        return outcome;
    }
}
