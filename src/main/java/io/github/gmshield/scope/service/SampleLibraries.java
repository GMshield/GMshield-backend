package io.github.gmshield.scope.service;

import io.github.gmshield.library.service.Language;
import io.github.gmshield.library.service.Library;
import io.github.gmshield.materials.service.ExtractedRecords;
import io.github.gmshield.materials.service.RecordTypeKeys;
import io.github.gmshield.materials.service.ScopeReads;
import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.shared.service.ApiProblem;
import io.github.gmshield.shared.service.OwnerContext;
import java.text.Collator;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The sample library as a user opens it (Story 10.4). {@link #open} creates once, or chooses, the user's sample
 * campaign ({@link Library#openSample}), and refuses with {@value #UNAVAILABLE_CODE} (409), creating nothing, while the
 * library is not set up (no reserved system, or none of its materials is ready). {@link #system}, {@link #records} and
 * {@link #record} read the sample library's materials, record types and records for the user's sample system (only that
 * one: any other id is not found), each read under the reserved owner in a read-only transaction of its own, as
 * {@link Scopes} reads the sample tier; nothing of the sample library can be changed through them. Logs carry ids and
 * counts only.
 */
@Service
public class SampleLibraries {

    /** The code of a sample library that is not set up yet. */
    public static final String UNAVAILABLE_CODE = "request.sample_unavailable";
    static final ApiProblem UNAVAILABLE = ApiProblem.of(409, ApiProblem.CATEGORY_REQUEST, "sample_unavailable",
            "Sample library unavailable");
    private static final Logger log = LoggerFactory.getLogger(SampleLibraries.class);

    private final Library library;
    private final ScopeReads reads;
    private final ExtractedRecords records;
    private final RecordTypeKeys recordTypeKeys;
    private final ObjectProvider<PlatformTransactionManager> transactions;

    SampleLibraries(Library library, ScopeReads reads, ExtractedRecords records, RecordTypeKeys recordTypeKeys,
                    ObjectProvider<PlatformTransactionManager> transactions) {
        this.library = library;
        this.reads = reads;
        this.records = records;
        this.recordTypeKeys = recordTypeKeys;
        this.transactions = transactions;
    }

    /** A material of the sample library, by its name. */
    public record Material(UUID id, String name) {
        @Override
        public String toString() {
            return "Material[id=" + id + "]";
        }
    }

    /** A record type of the sample library's system, with how many of its records the ready materials hold. */
    public record RecordType(String key, String name, boolean core, long records) {
        @Override
        public String toString() {
            return "RecordType[key=" + RecordTypeKeys.logged(key) + ", records=" + records + "]";
        }
    }

    /** The user's sample system as its page shows it: its campaign, the library's materials and record types. */
    public record SampleSystem(UUID systemId, UUID campaignId, List<Material> materials, List<RecordType> recordTypes) {
    }

    /** One record of a list: its name, its material's name and its first page. */
    public record RecordSummary(UUID id, String name, String materialName, int page) {
        @Override
        public String toString() {
            return "RecordSummary[id=" + id + ", page=" + page + "]";
        }
    }

    /** A page of one record type's records, with the total. */
    public record RecordPage(RecordType type, List<RecordSummary> items, long total) {
    }

    /** One place a record was read from. */
    public record Reference(UUID versionId, UUID materialId, String materialName, List<String> sectionPath, int page,
                            List<UUID> passageIds) {
        @Override
        public String toString() {
            return "Reference[versionId=" + versionId + ", page=" + page + "]";
        }
    }

    /** A field of a record. */
    public record Field(String name, String value) {
        @Override
        public String toString() {
            return "Field";
        }
    }

    /** One record of the sample library, read-only. */
    public record SampleRecord(UUID id, String name, RecordType type, List<Field> fields, List<Reference> references) {
        @Override
        public String toString() {
            return "SampleRecord[id=" + id + ", fields=" + fields.size() + ", references=" + references.size() + "]";
        }
    }

    /**
     * Whether the sample library is set up: its reserved system exists and holds at least one ready material.
     */
    public boolean available() {
        return library.sampleSource().map(source -> !asSample(source,
                () -> reads.readySourcesOfSystem(source.systemId())).isEmpty()).orElse(false);
    }

    /**
     * The owner's sample campaign, created once or chosen, as the class says; {@value #UNAVAILABLE_CODE} (409) while the
     * library is not set up.
     */
    public Library.Campaign open(Language language) {
        UUID owner = OwnerContext.require();
        if (!available()) {
            log.atInfo().addKeyValue("ownerId", owner).log("sample_library.unavailable");
            throw new ApiException(UNAVAILABLE);
        }
        return library.openSample(language);
    }

    /** The user's sample system {@code systemId} with the library's materials and record types; empty for any other. */
    public Optional<SampleSystem> system(UUID systemId) {
        Optional<Library.SampleSource> source = sampleOf(systemId);
        if (source.isEmpty()) {
            return Optional.empty();
        }
        UUID campaignId = library.sampleCampaign().filter(campaign -> campaign.system().id().equals(systemId))
                .map(Library.Campaign::id).orElse(null);
        SampleSystem found = asSample(source.get(), () -> {
            List<ScopeReads.ReadySource> ready = reads.readySourcesOfSystem(source.get().systemId());
            Set<UUID> materialIds = ready.stream().map(ScopeReads.ReadySource::materialId)
                    .collect(Collectors.toCollection(java.util.LinkedHashSet::new));
            List<Material> materials = reads.materialLabels(materialIds).stream()
                    .map(label -> new Material(label.id(), label.name())).toList();
            return new SampleSystem(systemId, campaignId, materials, typesOf(source.get(), ready));
        });
        log.atInfo().addKeyValue("systemId", systemId).addKeyValue("materials", found.materials().size())
                .addKeyValue("recordTypes", found.recordTypes().size()).log("sample_library.system_read");
        return Optional.of(found);
    }

    /**
     * A page of the records of the type {@code key} of the sample library, alphabetical by name (case and accents
     * ignored first, then by id), for the user's sample system {@code systemId}; empty for any other system or a key the
     * library's system has no type for.
     */
    public Optional<RecordPage> records(UUID systemId, String key, int offset, int limit) {
        Optional<Library.SampleSource> source = sampleOf(systemId);
        if (source.isEmpty() || !RecordTypeKeys.valid(key)) {
            return Optional.empty();
        }
        Optional<RecordPage> page = asSample(source.get(), () -> {
            List<ScopeReads.ReadySource> ready = reads.readySourcesOfSystem(source.get().systemId());
            Optional<RecordType> type = typesOf(source.get(), ready).stream()
                    .filter(one -> one.key().equals(key)).findFirst();
            if (type.isEmpty()) {
                return Optional.<RecordPage>empty();
            }
            Map<UUID, UUID> materialOf = materialOf(ready);
            Map<UUID, String> names = materialNames(ready);
            Collator collator = Collator.getInstance(Locale.ROOT);
            collator.setStrength(Collator.PRIMARY);
            List<ExtractedRecords.Listed> listed = records.ofType(materialOf.keySet(), key).stream()
                    .sorted(Comparator.comparing(ExtractedRecords.Listed::name, collator)
                            .thenComparing(ExtractedRecords.Listed::id)).toList();
            List<RecordSummary> items = listed.stream().skip(offset).limit(limit)
                    .map(one -> new RecordSummary(one.id(), one.name(),
                            names.getOrDefault(materialOf.get(one.versionId()), ""), one.firstPage())).toList();
            return Optional.of(new RecordPage(type.get(), items, listed.size()));
        });
        log.atInfo().addKeyValue("systemId", systemId).addKeyValue("recordType", RecordTypeKeys.logged(key))
                .addKeyValue("found", page.isPresent())
                .addKeyValue("records", page.map(found -> found.items().size()).orElse(0))
                .log("sample_library.records_read");
        return page;
    }

    /**
     * One record of the sample library with its fields and references (one per version, section path and page, in page
     * order), for the user's sample system {@code systemId}; empty for any other system or a record that is not one of
     * the library's ready materials' of one of its system's types.
     */
    public Optional<SampleRecord> record(UUID systemId, UUID recordId) {
        return sampleOf(systemId).flatMap(source -> read(source, recordId));
    }

    /**
     * One record of the sample library as {@link #record} reads it, for the owner's sample campaign {@code campaignId}
     * (an answer's or a search's record); empty for any other campaign.
     */
    public Optional<SampleRecord> recordInCampaign(UUID campaignId, UUID recordId) {
        Objects.requireNonNull(recordId, "recordId");
        OwnerContext.require();
        return library.campaign(campaignId).filter(campaign -> campaign.system().sample())
                .flatMap(campaign -> library.sampleSource()).flatMap(source -> read(source, recordId));
    }

    private Optional<SampleRecord> read(Library.SampleSource source, UUID recordId) {
        Optional<SampleRecord> found = asSample(source, () -> {
            List<ScopeReads.ReadySource> ready = reads.readySourcesOfSystem(source.systemId());
            Map<UUID, UUID> materialOf = materialOf(ready);
            Optional<ExtractedRecords.Located> located = records.located(List.of(recordId)).stream()
                    .filter(record -> materialOf.containsKey(record.versionId())).findFirst();
            if (located.isEmpty()) {
                return Optional.<SampleRecord>empty();
            }
            Optional<RecordType> type = typesOf(source, ready).stream()
                    .filter(one -> one.key().equals(located.get().type())).findFirst();
            Optional<ExtractedRecords.Content> content = records.read(List.of(recordId)).stream().findFirst();
            if (type.isEmpty() || content.isEmpty()) {
                return Optional.<SampleRecord>empty();
            }
            Map<String, Reference> references = new LinkedHashMap<>();
            reads.places(located.get().passageIds(), materialOf.keySet()).stream()
                    .sorted(Comparator.comparingInt(ScopeReads.Place::page))
                    .forEach(place -> references.merge(place.versionId() + "|" + place.page() + "|"
                            + String.join("\u0000", place.sectionPath()), new Reference(place.versionId(),
                            place.materialId(), place.materialName(), place.sectionPath(), place.page(),
                            List.of(place.passageId())), (one, more) -> new Reference(one.versionId(),
                            one.materialId(), one.materialName(), one.sectionPath(), one.page(),
                            concat(one.passageIds(), more.passageIds()))));
            return Optional.of(new SampleRecord(recordId, content.get().name(), type.get(), content.get().fields()
                    .stream().map(field -> new Field(field.name(), field.value())).toList(),
                    List.copyOf(references.values())));
        });
        log.atInfo().addKeyValue("recordId", recordId).addKeyValue("found", found.isPresent())
                .log("sample_library.record_read");
        return found;
    }

    private static List<UUID> concat(List<UUID> one, List<UUID> more) {
        List<UUID> all = new ArrayList<>(one);
        all.addAll(more);
        return List.copyOf(all);
    }

    /** The record types of the library's system, core first in their order, then by name, with their counts. */
    private List<RecordType> typesOf(Library.SampleSource source, List<ScopeReads.ReadySource> ready) {
        Map<String, Long> counts = ready.isEmpty() ? Map.of()
                : records.countsByType(ready.stream().map(ScopeReads.ReadySource::versionId).toList());
        List<RecordType> types = new ArrayList<>();
        for (RecordTypeKeys.Named named : recordTypeKeys.named(source.systemId())) {
            boolean core = RecordTypeKeys.CORE.contains(named.key());
            types.add(new RecordType(named.key(), named.name(), core, counts.getOrDefault(named.key(), 0L)));
        }
        types.sort(Comparator.comparing((RecordType type) -> type.core() ? RecordTypeKeys.CORE.indexOf(type.key())
                : RecordTypeKeys.CORE.size()).thenComparing(RecordType::name, String.CASE_INSENSITIVE_ORDER));
        return List.copyOf(types);
    }

    private static Map<UUID, UUID> materialOf(List<ScopeReads.ReadySource> ready) {
        Map<UUID, UUID> materialOf = new HashMap<>();
        ready.forEach(source -> materialOf.put(source.versionId(), source.materialId()));
        return materialOf;
    }

    private Map<UUID, String> materialNames(List<ScopeReads.ReadySource> ready) {
        Map<UUID, String> names = new HashMap<>();
        reads.materialLabels(ready.stream().map(ScopeReads.ReadySource::materialId).distinct().toList())
                .forEach(label -> names.put(label.id(), label.name()));
        return names;
    }

    /** The sample library's source when {@code systemId} is the owner's sample system; empty for any other. */
    private Optional<Library.SampleSource> sampleOf(UUID systemId) {
        Objects.requireNonNull(systemId, "systemId");
        OwnerContext.require();
        return library.system(systemId).filter(Library.GameSystem::sample).flatMap(system -> library.sampleSource());
    }

    /** {@code read} as the reserved owner in a read-only transaction of its own, as {@link Scopes} reads the sample. */
    private <T> T asSample(Library.SampleSource source, Supplier<T> read) {
        return OwnerContext.callAsSampleOwner(source.ownerId(), () -> {
            TransactionTemplate template = new TransactionTemplate(transactions.getObject());
            template.setReadOnly(true);
            template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            return Objects.requireNonNull(template.execute(status -> read.get()), "sample_library.read");
        });
    }
}
