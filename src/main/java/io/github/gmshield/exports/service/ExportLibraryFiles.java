package io.github.gmshield.exports.service;

import io.github.gmshield.accounts.service.Account;
import io.github.gmshield.accounts.service.Accounts;
import io.github.gmshield.knowledge.service.CoreRecordTypes;
import io.github.gmshield.knowledge.service.Ontology;
import io.github.gmshield.knowledge.service.RecordRelations;
import io.github.gmshield.knowledge.service.Records;
import io.github.gmshield.knowledge.service.Terms;
import io.github.gmshield.library.service.Language;
import io.github.gmshield.library.service.Library;
import io.github.gmshield.materials.service.MaterialNames;
import io.github.gmshield.scope.service.CampaignScopes;
import io.github.gmshield.scope.service.ScopeSettings;
import io.github.gmshield.shared.service.OwnerContext;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.IntFunction;
import org.springframework.stereotype.Component;

/**
 * The files of a data export that hold what the user typed in besides their artifacts and questions (Story 8.6 part C,
 * for LGPD portability), for the owner of the work ({@link OwnerContext}); {@link ExportArchive} writes them into the
 * archive. Every list is read a page at a time; nothing is written anywhere but the archive, and nothing here logs.
 *
 * <ul>
 *   <li>{@code account.json}: the username, the email address, the sign-in methods ({@code password}, {@code google}),
 *       the tier, and the stored language and theme (null until chosen). Never a password hash, a Google id, a seal or
 *       a key.</li>
 *   <li>{@code systems.json}: every system with its name, edition and description, its record types that came from an
 *       approved proposal (never the core types) and its terms, each with the material it came from.</li>
 *   <li>{@code campaigns.json}: every campaign, archived ones included, with its system, party size and level, and its
 *       scope settings (which tiers are on, whether the model may answer from its own knowledge, which materials are
 *       off).</li>
 *   <li>{@code records.json}: every record read from a book that the user corrected, as corrected, with the type it was
 *       first read as and when it was corrected. Never an uncorrected record.</li>
 * </ul>
 *
 * It also names, for {@code artifacts.json}, the record each artifact overrides.
 */
@Component
class ExportLibraryFiles {

    private final Accounts accounts;
    private final Ontology ontology;
    private final Terms terms;
    private final Records records;
    private final RecordRelations relations;
    private final CampaignScopes scopes;
    private final MaterialNames materialNames;

    ExportLibraryFiles(Accounts accounts, Ontology ontology, Terms terms, Records records, RecordRelations relations,
                       CampaignScopes scopes, MaterialNames materialNames) {
        this.accounts = accounts;
        this.ontology = ontology;
        this.terms = terms;
        this.records = records;
        this.relations = relations;
        this.scopes = scopes;
        this.materialNames = materialNames;
    }

    // --- account.json

    /**
     * {@code account.json}: one object, the owner's account as the Account page shows it, without any credential. An
     * owner with no account fails the pass, like any read that fails.
     */
    void accountJson(OutputStream out) throws IOException {
        Account account = accounts.byId(OwnerContext.require())
                .orElseThrow(() -> new IllegalStateException("export.account_not_found"));
        Map<String, Object> item = new LinkedHashMap<>();
        List<String> methods = new ArrayList<>();
        if (account.hasPassword()) {
            methods.add("password");
        }
        if (account.googleId() != null) {
            methods.add("google");
        }
        item.put("username", account.username());
        item.put("email", account.email());
        item.put("signInMethods", methods);
        item.put("tier", account.tier());
        item.put("language", account.language());
        item.put("theme", account.theme());
        out.write(ExportArchive.JSON.writeValueAsBytes(item));
        out.write('\n');
    }

    // --- systems.json

    /** {@code systems.json}: every system, each with its approved record types and its terms; answers how many. */
    long systemsJson(OutputStream out, List<Library.GameSystem> systems) throws IOException {
        ExportArchive.JsonList list = new ExportArchive.JsonList(out);
        long count = 0;
        for (Library.GameSystem system : systems) {
            Map<String, Object> head = new LinkedHashMap<>();
            head.put("id", system.id().toString());
            head.put("name", system.name());
            head.put("edition", system.edition());
            head.put("description", system.description());
            String headText = ExportArchive.JSON.writeValueAsString(head);
            list.open(headText.substring(0, headText.length() - 1) + ",\"recordTypes\":[");
            boolean[] any = {false};
            paged(offset -> ontology.recordTypes(system.id(), offset, Ontology.MAX_LIMIT)
                    .map(page -> new Paged<>(page.items(), page.total())), type -> {
                        if (type.core() == null) {
                            Map<String, Object> item = new LinkedHashMap<>();
                            item.put("id", type.id().toString());
                            item.put("name", type.name());
                            item.put("key", type.key());
                            item.put("origin", origin(type.origin()));
                            raw(list, any, item);
                        }
                    });
            list.raw(any[0] ? "\n],\"terms\":[" : "],\"terms\":[");
            any[0] = false;
            paged(offset -> terms.terms(system.id(), offset, Ontology.MAX_LIMIT)
                    .map(page -> new Paged<>(page.items(), page.total())), term -> {
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("id", term.id().toString());
                        item.put("name", term.name());
                        item.put("definition", term.definition());
                        item.put("aliases", term.aliases());
                        item.put("origin", origin(term.origin()));
                        raw(list, any, item);
                    });
            list.raw(any[0] ? "\n]}" : "]}");
            count++;
        }
        list.end();
        return count;
    }

    /** Where an approved record type or term came from: its material (null once the material was deleted). */
    private static Object origin(Ontology.Origin origin) {
        if (origin == null) {
            return null;
        }
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("material", origin.materialId() == null ? null
                : ExportArchive.place(origin.materialId(), origin.materialName()));
        return item;
    }

    // --- campaigns.json

    /** {@code campaigns.json}: every campaign, archived ones included, with its party and scope; answers how many. */
    long campaignsJson(OutputStream out, List<ExportArchive.CampaignRef> campaigns) throws IOException {
        ExportArchive.JsonList list = new ExportArchive.JsonList(out);
        for (ExportArchive.CampaignRef campaign : campaigns) {
            ScopeSettings settings = scopes.settings(campaign.id());
            Map<UUID, String> names = materialNames.names(settings.materialsOff());
            Map<String, Object> scope = new LinkedHashMap<>();
            scope.put("campaignTier", settings.campaignTier());
            scope.put("systemTier", settings.systemTier());
            scope.put("otherTier", settings.otherTier());
            scope.put("modelKnowledge", settings.modelKnowledge());
            scope.put("materialsOff", settings.materialsOff().stream().sorted()
                    .map(id -> ExportArchive.place(id, names.get(id))).toList());
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", campaign.id().toString());
            item.put("name", campaign.name());
            item.put("system", ExportArchive.place(campaign.systemId(), campaign.systemName()));
            item.put("archived", campaign.archived());
            item.put("partySize", campaign.partySize());
            item.put("partyLevel", campaign.partyLevel());
            item.put("scope", scope);
            list.add(item);
        }
        list.end();
        return campaigns.size();
    }

    // --- records.json

    /**
     * {@code records.json}: every record the user corrected, system by system, each once (a record of a material two
     * systems share goes under the first in the systems list, newest first); its type named in {@code language}.
     * Answers how many.
     */
    long recordsJson(OutputStream out, List<Library.GameSystem> systems, Language language) throws IOException {
        ExportArchive.JsonList list = new ExportArchive.JsonList(out);
        Set<UUID> written = new HashSet<>();
        for (Library.GameSystem system : systems) {
            Map<String, String> types = null;
            UUID cursor = null;
            do {
                Optional<Records.CorrectedPage> page = records.corrected(system.id(), cursor, ExportArchive.PAGE);
                if (page.isEmpty()) {
                    break;
                }
                for (Records.Corrected record : page.get().items()) {
                    if (!written.add(record.id())) {
                        continue;
                    }
                    if (types == null) {
                        types = typeNames(system.id(), language);
                    }
                    list.add(record(record, system, types));
                }
                cursor = page.get().nextCursor();
            } while (cursor != null);
        }
        list.end();
        return written.size();
    }

    private static Map<String, Object> record(Records.Corrected record, Library.GameSystem system,
                                              Map<String, String> types) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", record.id().toString());
        item.put("name", record.name());
        item.put("system", ExportArchive.place(system.id(), system.name()));
        item.put("recordType", record.recordType());
        item.put("recordTypeName", types.getOrDefault(record.recordType(), record.recordType()));
        item.put("fields", record.fields().stream().map(field -> ExportArchive.field(field.name(), field.value()))
                .toList());
        item.put("extractedType", record.extractedType());
        item.put("extractedTypeName", record.extractedType() == null ? null
                : types.getOrDefault(record.extractedType(), record.extractedType()));
        item.put("correctedAt", ExportArchive.iso(record.correctedAt()));
        item.put("references", record.references().stream().map(reference -> {
            Map<String, Object> where = new LinkedHashMap<>();
            where.put("materialName", reference.materialName());
            where.put("sectionPath", reference.sectionPath());
            where.put("page", reference.page());
            return where;
        }).toList());
        return item;
    }

    /** The system's record types' names by key, a core type's in {@code language}. */
    private Map<String, String> typeNames(UUID systemId, Language language) throws IOException {
        boolean portuguese = language == Language.PT_BR;
        Map<String, String> names = new HashMap<>();
        paged(offset -> ontology.recordTypes(systemId, offset, Ontology.MAX_LIMIT)
                .map(page -> new Paged<>(page.items(), page.total())), type -> names.put(type.key(),
                        type.core() == null ? type.name()
                                : CoreRecordTypes.shownName(type.core(), portuguese).orElse(type.name())));
        for (String key : CoreRecordTypes.KEYS) {
            names.computeIfAbsent(key, core -> CoreRecordTypes.shownName(core, portuguese).orElse(core));
        }
        return names;
    }

    // --- overrides, for artifacts.json

    /**
     * The record each of these artifacts of the campaign overrides, by artifact id, as {@code {id, name}}; an artifact
     * that overrides nothing is left out.
     */
    Map<UUID, Map<String, Object>> overrides(UUID campaignId, Collection<UUID> artifactIds) {
        if (artifactIds.isEmpty()) {
            return Map.of();
        }
        Map<UUID, Map<String, Object>> found = new HashMap<>();
        relations.overrides(campaignId, artifactIds).forEach((artifactId, recordId) -> found.put(artifactId,
                ExportArchive.place(recordId, relations.mark(campaignId, artifactId)
                        .filter(mark -> mark.recordId().equals(recordId)).map(RecordRelations.Mark::name)
                        .orElse(null))));
        return found;
    }

    // --- paging

    /** One page of an offset-paged list, and how many it has in all. */
    private record Paged<T>(List<T> items, long total) {
    }

    /** A consumer that may throw an {@link IOException}. */
    @FunctionalInterface
    private interface Each<T> {
        void accept(T item) throws IOException;
    }

    /** Every item of an offset-paged list, page by page, up to {@link Ontology#MAX_OFFSET}. */
    private static <T> void paged(IntFunction<Optional<Paged<T>>> read, Each<T> each) throws IOException {
        int offset = 0;
        while (offset <= Ontology.MAX_OFFSET) {
            Optional<Paged<T>> page = read.apply(offset);
            if (page.isEmpty() || page.get().items().isEmpty()) {
                return;
            }
            for (T item : page.get().items()) {
                each.accept(item);
            }
            offset += page.get().items().size();
            if (offset >= page.get().total()) {
                return;
            }
        }
    }

    /** Writes one item of a list that {@link ExportArchive.JsonList#raw} writes, after a comma when not the first. */
    private static void raw(ExportArchive.JsonList list, boolean[] any, Map<String, Object> item) throws IOException {
        list.raw((any[0] ? ",\n" : "\n") + ExportArchive.JSON.writeValueAsString(item));
        any[0] = true;
    }
}
