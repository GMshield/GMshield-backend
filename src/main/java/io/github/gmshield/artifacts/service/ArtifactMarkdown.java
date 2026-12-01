package io.github.gmshield.artifacts.service;

import io.github.gmshield.knowledge.service.Ontology;
import io.github.gmshield.library.service.Language;
import io.github.gmshield.library.service.Library;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * One artifact version as Markdown, for the data export (Story 8.6 part B): exactly what the Markdown export of one
 * artifact writes ({@code ExportText.markdown}, Story 5.7): the name, the record type's name, the fields in the order
 * written, the content, then the sources, every value escaped so it shows as text. It goes through neither
 * {@link ArtifactExports}' gate nor its page limit: Markdown is never paged. Nothing here reads more than the record
 * types' names of the campaign's system, nor logs.
 */
@Service
public class ArtifactMarkdown {

    private final Library library;
    private final Ontology ontology;

    ArtifactMarkdown(Library library, Ontology ontology) {
        this.library = library;
        this.ontology = ontology;
    }

    /**
     * The names of the record types of the owner's campaign {@code campaignId}'s system by key, as the interface shows
     * them: a core type's in {@code language}, an approved type's as stored; empty when the campaign is not readable.
     */
    public Map<String, String> typeNames(UUID campaignId, Language language) {
        return Map.copyOf(ArtifactExports.typeNames(library, ontology, campaignId, Objects.requireNonNull(language)));
    }

    /**
     * The artifact {@code artifact} (one of its versions, as {@link Artifacts#get(UUID, UUID, Integer)} answers it) as
     * one UTF-8 Markdown text, its type named by {@code types} (a key's own text when unknown) and its sources' words in
     * {@code language}.
     */
    public static String markdown(Artifacts.Artifact artifact, Map<String, String> types, Language language) {
        ExportLabels labels = ExportLabels.of(Objects.requireNonNull(language));
        ExportSheet sheet = ArtifactExports.sheet(artifact, types, labels);
        return new String(ExportText.markdown(List.of(sheet), labels), StandardCharsets.UTF_8);
    }
}
