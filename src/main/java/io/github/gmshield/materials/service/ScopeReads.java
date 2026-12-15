package io.github.gmshield.materials.service;

import io.github.gmshield.jobs.service.Jobs;
import io.github.gmshield.library.service.Library;
import io.github.gmshield.materials.data.IndexChangeRow;
import io.github.gmshield.materials.data.IndexStore;
import io.github.gmshield.materials.data.MaterialRow;
import io.github.gmshield.materials.data.MaterialStore;
import io.github.gmshield.materials.data.PassageRow;
import io.github.gmshield.materials.data.VersionRow;
import io.github.gmshield.shared.service.OwnerContext;
import io.github.gmshield.vault.service.Binding;
import io.github.gmshield.vault.service.Vault;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.modulith.NamedInterface;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The library reads a campaign's scope is made of (Story 2.2, AD-9): outside {@code materials}, the one way to read
 * library items for a campaign, and only the {@code scope} module may use it ({@code ModuleBoundaryTest}). Every read
 * acts for the owner of the work ({@link OwnerContext}), in a read transaction (the caller's, when there is one), so
 * another owner's item reads exactly like an unknown one.
 *
 * <ul>
 *   <li>{@link #readyOfCampaign} and {@link #readyOfSystem}: the ids of the {@code ready} versions of the materials of a
 *       campaign ({@code material.campaign_id}), or that belong to a game system ({@code material_system}).</li>
 *   <li>{@link #readySourcesOfCampaign}, {@link #readySourcesOfSystem} and {@link #readySourcesOfOwner} (Story 3.5):
 *       the same {@code ready} versions, and every {@code ready} version of the owner, each with its material, so the
 *       resolver can switch single materials off and work out the other tier. {@link #materialLabels}: the names
 *       (decrypted), creation times and places (as {@link Materials#belongings} reads them) of the owner's materials.</li>
 *   <li>{@link #pendingPassages}: the ids of the passages of these versions that are not indexed: their index change
 *       has not ended ({@link IndexChanges#unended}), or its job failed ({@link IndexChanges#failed}; a failed run stays
 *       in the keyword fallback until a retry indexes it). A cancelled run is neither. The unended runs' passages
 *       come first, then the failed runs'.</li>
 *   <li>{@link #indexing}: how many passages of these versions are still waiting for search, that is the distinct
 *       passages in the runs of their index changes that have not ended. Counted with one count query per run's
 *       ordinal range (overlapping runs merged first), so no passage id or text is read; nothing pending is empty. A
 *       failed run is not counted here.</li>
 *   <li>{@link #failed} (indexing at worker start): how many passages of these versions are in runs whose job failed,
 *       counted the same way, and whether a retry of one of them remains (fewer than
 *       {@link IndexChangeRow#MAX_RETRIES} retries); none is empty. These three read passages runs only: a records
 *       run (Story 4.2 part B), pending or failed, changes none of them (no keyword fallback for records).</li>
 *   <li>{@link #unindexedRecordRuns} (Story 4.3 part B): the records runs of these versions whose index change has not
 *       ended or whose job failed, by page: their records are not searchable yet, so a search's exact-name records
 *       leave them out, as the index does.</li>
 *   <li>{@link #passages}: passages by id, checked before anything is decrypted: every id must be a passage of the
 *       owner, of one of the given versions, and that version {@code ready}; otherwise nothing is read.</li>
 *   <li>{@link #sections} (internal contract 1.39.0): the sections these passages belong to ({@link SectionRun}),
 *       checked as {@link #passages} checks them; {@link #chapters} (1.42.0) the same under the chapter's larger
 *       limits.</li>
 *   <li>{@link #places} (Story 2.5): where cited passages stand, filtered rather than refused: a passage that is not
 *       the owner's, not of one of the given versions, or of a version that is not {@code ready} is left out. Only
 *       the place (section path) and the material's name are decrypted, never a passage's text.</li>
 *   <li>{@link #removedVersions} (Story 2.5): which of these versions are gone, {@code discarded}, pending removal, or
 *       of a material that is gone.</li>
 *   <li>{@link #versionPage} and {@link #versionPicture} (Story 2.7): one page of a given version of a given material,
 *       and its picture, as the review ground serves a page ({@link Materials#versionPage}), for a version that is not
 *       removed ({@link #removedVersions}) and is {@code ready} or {@code superseded}: the version a stored reference
 *       names, even when it is no longer the newest. A page outside 1 to the page total is not served.</li>
 * </ul>
 *
 * Nothing here logs; a text or a section title never leaves but in {@link Passage}, whose {@code toString} names ids.
 */
@Service
@NamedInterface("service")
public class ScopeReads {

    private final MaterialStore materials;
    private final IndexStore index;
    private final Vault vault;
    private final Function<Collection<UUID>, Set<UUID>> unendedJobs;
    private final Function<Collection<UUID>, Set<UUID>> failedJobs;
    private final ObjectProvider<PlatformTransactionManager> transactions;
    private final Materials pages;
    private final Library library;
    /** The states of a version a stored reference may still open (Story 2.7). */
    private static final Set<String> CITED = Set.of(Materials.READY, Materials.SUPERSEDED);

    /** A passage read for a scope: its id, its version (its source), section path (outermost first), page and text. */
    @NamedInterface("service")
    public record Passage(UUID id, UUID versionId, List<String> sectionPath, int page, String text) {
        @Override
        public String toString() {
            return "Passage[id=" + id + ", versionId=" + versionId + ", page=" + page + "]";
        }
    }

    /**
     * The section a passage belongs to (internal contract 1.39.0), or its chapter (1.42.0): the passage's id, then the
     * run's passages in reading order, its own among them. {@code toString} names the id and the count only.
     */
    @NamedInterface("service")
    public record Section(UUID id, List<Passage> passages) {
        public Section {
            passages = List.copyOf(passages);
        }

        @Override
        public String toString() {
            return "Section[id=" + id + ", passages=" + passages.size() + "]";
        }
    }

    /**
     * Where a cited passage stands (Story 2.5): its id, its version and material, the material's name, its section path
     * (outermost first) and its page. {@code toString} names ids and the page only.
     */
    @NamedInterface("service")
    public record Place(UUID passageId, UUID versionId, UUID materialId, String materialName, List<String> sectionPath,
                        int page) {
        public Place {
            sectionPath = List.copyOf(sectionPath);
        }

        @Override
        public String toString() {
            return "Place[passageId=" + passageId + ", versionId=" + versionId + ", page=" + page + "]";
        }
    }

    /**
     * One page of a version (Story 2.7), as {@link Materials.VersionPage} has it: its number and the version's page
     * total, its picture's size (both null for a page with no picture), its lines or its text, its passages' places in
     * reading order, and its outcome. {@code toString} names numbers only.
     */
    @NamedInterface("service")
    public record VersionPage(int page, int pageTotal, Integer pictureWidth, Integer pictureHeight, List<PageLine> lines,
                              String text, List<PagePlace> passages, String outcome) {
        public VersionPage {
            lines = List.copyOf(lines);
            passages = List.copyOf(passages);
        }

        @Override
        public String toString() {
            return "VersionPage[page=" + page + ", pageTotal=" + pageTotal + "]";
        }
    }

    /** How many passages of some versions are still waiting for search: {@code remaining >= 1}. */
    @NamedInterface("service")
    public record Indexing(int remaining) {
        public Indexing {
            if (remaining < 1) {
                throw new IllegalArgumentException("materials.indexing_invalid");
            }
        }
    }

    /**
     * How many passages of some versions are in runs whose job failed: {@code passages >= 1}, and whether a retry of one
     * of these runs remains.
     */
    @NamedInterface("service")
    public record IndexingFailure(int passages, boolean retrying) {
        public IndexingFailure {
            if (passages < 1) {
                throw new IllegalArgumentException("materials.indexing_failure_invalid");
            }
        }
    }

    /** A {@code ready} version and its material (Story 3.5). */
    @NamedInterface("service")
    public record ReadySource(UUID versionId, UUID materialId) {
    }

    /**
     * A material's name and when it was made (Story 3.5), and where it belongs as the scope panel names it (null when
     * nowhere, or its every place is being deleted). {@code toString} names the id only.
     */
    @NamedInterface("service")
    public record MaterialLabel(UUID id, String name, java.time.Instant createdAt, PlaceLabel place) {
        @Override
        public String toString() {
            return "MaterialLabel[id=" + id + "]";
        }
    }

    /**
     * Where a material belongs, in one name (the scope panel): its campaign ({@code campaign} true), else one of its
     * systems. {@code toString} never prints the name.
     */
    @NamedInterface("service")
    public record PlaceLabel(boolean campaign, String name) {
        @Override
        public String toString() {
            return "PlaceLabel[campaign=" + campaign + "]";
        }
    }

    /** A text line of a picture page and its box, {@code [left, top, right, bottom]} as fractions of the picture. */
    @NamedInterface("service")
    public record PageLine(String text, List<Double> box) {
        @Override
        public String toString() {
            return "PageLine[box=" + box + "]";
        }
    }

    /** A passage's place on its page: its boxes (a picture page), or its code-point range (a text page). */
    @NamedInterface("service")
    public record PagePlace(UUID id, List<List<Double>> boxes, List<Integer> range) {
    }

    /** A page's picture: WebP, streamed one decrypted piece at a time. */
    @NamedInterface("service")
    public static final class PagePicture {
        private final Materials.Picture picture;

        PagePicture(Materials.Picture picture) {
            this.picture = picture;
        }

        public long size() {
            return picture.size();
        }

        public void writeTo(OutputStream out) throws IOException {
            picture.writeTo(out);
        }

        @Override
        public String toString() {
            return "PagePicture[size=" + picture.size() + "]";
        }
    }

    @Autowired
    ScopeReads(MaterialStore materials, IndexStore index, Vault vault, Jobs jobs,
               ObjectProvider<PlatformTransactionManager> transactions, Materials pages, Library library) {
        this(materials, index, vault, jobs::unended, jobs::failed, transactions, pages, library);
    }

    /**
     * {@code pages} may be null where no page is read (it then answers no page); {@code library} where no place is read
     * (every label then has none).
     */
    ScopeReads(MaterialStore materials, IndexStore index, Vault vault, Function<Collection<UUID>, Set<UUID>> unendedJobs,
               Function<Collection<UUID>, Set<UUID>> failedJobs, ObjectProvider<PlatformTransactionManager> transactions,
               Materials pages, Library library) {
        this.materials = materials;
        this.index = index;
        this.vault = vault;
        this.unendedJobs = unendedJobs;
        this.failedJobs = failedJobs;
        this.transactions = transactions;
        this.pages = pages;
        this.library = library;
    }

    /** The ids of the owner's {@code ready} versions of the campaign's materials, oldest first. */
    public List<UUID> readyOfCampaign(UUID campaignId) {
        return reading(() -> ids(materials.readyOfCampaign(campaignId)));
    }

    /** The ids of the owner's {@code ready} versions of the materials that belong to the game system, oldest first. */
    public List<UUID> readyOfSystem(UUID systemId) {
        return reading(() -> ids(materials.readyOfSystem(systemId)));
    }

    /** The owner's {@code ready} versions of the campaign's materials, each with its material, oldest first. */
    public List<ReadySource> readySourcesOfCampaign(UUID campaignId) {
        return reading(() -> sources(materials.readyOfCampaign(campaignId)));
    }

    /** The owner's {@code ready} versions of the game system's materials, each with its material, oldest first. */
    public List<ReadySource> readySourcesOfSystem(UUID systemId) {
        return reading(() -> sources(materials.readyOfSystem(systemId)));
    }

    /** Every {@code ready} version of the owner, each with its material, oldest first. */
    public List<ReadySource> readySourcesOfOwner() {
        return reading(() -> sources(materials.readyOfOwner()));
    }

    /**
     * The owner's materials with these ids, each once with its name decrypted, in the order given; an id that is not
     * the owner's material is left out. Each is placed where {@link Materials#belongings} says it belongs (the ready
     * places, names decrypted): its campaign, else {@code preferredSystem} when it is attached to it, else its oldest
     * system.
     */
    public List<MaterialLabel> materialLabels(Collection<UUID> materialIds, UUID preferredSystem) {
        return labels(materialIds, preferredSystem, true);
    }

    /** {@link #materialLabels(Collection, UUID)} without the places (each {@code null}), read only where none is shown. */
    public List<MaterialLabel> materialLabels(Collection<UUID> materialIds) {
        return labels(materialIds, null, false);
    }

    private List<MaterialLabel> labels(Collection<UUID> materialIds, UUID preferredSystem, boolean placed) {
        if (materialIds.isEmpty()) {
            return List.of();
        }
        return reading(() -> {
            List<MaterialRow> rows = new ArrayList<>();
            for (UUID id : new LinkedHashSet<>(materialIds)) {
                materials.findMaterial(id).ifPresent(rows::add);
            }
            Map<UUID, Materials.Belonging> belongings = library == null || !placed ? Map.of()
                    : Materials.belongings(materials, library, rows);
            return rows.stream().map(row -> new MaterialLabel(row.id(),
                    vault.decryptText(new Binding(Uploads.MATERIAL, Uploads.FIELD_NAME, row.id(), row.ownerId()),
                            row.name()), row.createdAt(), placeOf(belongings.get(row.id()), preferredSystem)))
                    .toList();
        });
    }

    private static PlaceLabel placeOf(Materials.Belonging belonging, UUID preferredSystem) {
        if (belonging == null) {
            return null;
        }
        if (belonging.campaign() != null) {
            return new PlaceLabel(true, belonging.campaign().name());
        }
        return belonging.systems().stream().filter(system -> system.id().equals(preferredSystem)).findFirst()
                .or(() -> belonging.systems().stream().findFirst())
                .map(system -> new PlaceLabel(false, system.name())).orElse(null);
    }

    private static List<ReadySource> sources(List<VersionRow> versions) {
        Set<UUID> seen = new HashSet<>();
        return versions.stream().filter(version -> seen.add(version.id()))
                .map(version -> new ReadySource(version.id(), version.materialId())).toList();
    }

    /**
     * The ids of the owner's passages of these versions whose ordinal falls in the run of an index change that has not
     * ended, then those in a run whose job failed (each id once): each part by version as given, then by ordinal. Runs
     * still being indexed come first, so failed runs never crowd them out of a capped list.
     */
    public List<UUID> pendingPassages(Collection<UUID> versionIds) {
        return reading(() -> {
            Set<UUID> versions = new LinkedHashSet<>(versionIds);
            List<UUID> pending = new ArrayList<>();
            for (UUID versionId : versions) {
                for (int[] range : merged(passageRuns(IndexChanges.unended(index, unendedJobs, versionId)))) {
                    pending.addAll(materials.passageIds(versionId, range[0], range[1]));
                }
            }
            for (UUID versionId : versions) {
                for (int[] range : merged(passageRuns(IndexChanges.failed(index, failedJobs, versionId)))) {
                    pending.addAll(materials.passageIds(versionId, range[0], range[1]));
                }
            }
            return List.copyOf(new LinkedHashSet<>(pending));
        });
    }

    /**
     * How many of the owner's passages of these versions are still waiting for search, as the class says; empty when
     * none is.
     */
    public Optional<Indexing> indexing(Collection<UUID> versionIds) {
        if (versionIds.isEmpty()) {
            return Optional.empty();
        }
        return reading(() -> {
            long remaining = 0;
            for (UUID versionId : new LinkedHashSet<>(versionIds)) {
                for (int[] range : merged(passageRuns(IndexChanges.unended(index, unendedJobs, versionId)))) {
                    remaining += materials.countPassages(versionId, range[0], range[1]);
                }
            }
            return remaining == 0 ? Optional.<Indexing>empty()
                    : Optional.of(new Indexing(Math.toIntExact(remaining)));
        });
    }

    /**
     * How many of the owner's passages of these versions are in runs whose job failed, and whether a retry remains, as
     * the class says; empty when there is none.
     */
    public Optional<IndexingFailure> failed(Collection<UUID> versionIds) {
        if (versionIds.isEmpty()) {
            return Optional.empty();
        }
        return reading(() -> {
            long passages = 0;
            boolean retrying = false;
            for (UUID versionId : new LinkedHashSet<>(versionIds)) {
                List<IndexChangeRow> runs = passageRuns(IndexChanges.failed(index, failedJobs, versionId));
                retrying |= runs.stream().anyMatch(run -> run.retries() < IndexChangeRow.MAX_RETRIES);
                for (int[] range : merged(runs)) {
                    passages += materials.countPassages(versionId, range[0], range[1]);
                }
            }
            return passages == 0 ? Optional.<IndexingFailure>empty()
                    : Optional.of(new IndexingFailure(Math.toIntExact(passages), retrying));
        });
    }

    /**
     * A records run of a version that is not indexed (Story 4.3 part B): its index change has not ended, or its job
     * failed. It covers the version's records whose first page is within {@code firstPage} to {@code lastPage}.
     */
    @NamedInterface("service")
    public record RecordRun(UUID versionId, int firstPage, int lastPage) {

        /** Whether a record of the version with this first page is in the run. */
        public boolean covers(UUID version, int page) {
            return versionId.equals(version) && page >= firstPage && page <= lastPage;
        }
    }

    /**
     * The owner's records runs of these versions whose index change has not ended or whose job failed, as the class
     * says; each version as given, then by first page.
     */
    public List<RecordRun> unindexedRecordRuns(Collection<UUID> versionIds) {
        if (versionIds.isEmpty()) {
            return List.of();
        }
        return reading(() -> {
            List<RecordRun> runs = new ArrayList<>();
            for (UUID versionId : new LinkedHashSet<>(versionIds)) {
                List<IndexChangeRow> open = new ArrayList<>(IndexChanges.unended(index, unendedJobs, versionId));
                open.addAll(IndexChanges.failed(index, failedJobs, versionId));
                open.stream().filter(IndexChangeRow::records).sorted(Comparator.comparingInt(
                        IndexChangeRow::firstOrdinal)).forEach(run -> runs.add(new RecordRun(versionId,
                        run.firstOrdinal(), run.lastOrdinal())));
            }
            return List.copyOf(runs);
        });
    }

    /**
     * The passages runs among these: a records run (Story 4.2 part B), pending or failed, changes neither the keyword
     * fallback nor the GM's notices.
     */
    private static List<IndexChangeRow> passageRuns(List<IndexChangeRow> runs) {
        return runs.stream().filter(run -> !run.records()).toList();
    }

    /**
     * The ordinal ranges of these runs, overlapping or touching ones merged, by first ordinal: a passage is counted
     * once even if two runs were ever to cover it ({@code IndexChanges} cuts a version's runs apart).
     */
    private static List<int[]> merged(List<IndexChangeRow> runs) {
        List<IndexChangeRow> sorted = runs.stream()
                .sorted(Comparator.comparingInt(IndexChangeRow::firstOrdinal)).toList();
        List<int[]> ranges = new ArrayList<>();
        for (IndexChangeRow run : sorted) {
            int[] last = ranges.isEmpty() ? null : ranges.getLast();
            if (last != null && run.firstOrdinal() <= last[1] + 1) {
                last[1] = Math.max(last[1], run.lastOrdinal());
            } else {
                ranges.add(new int[] {run.firstOrdinal(), run.lastOrdinal()});
            }
        }
        return ranges;
    }

    /**
     * The owner's passages with these ids, decrypted, in the order given, each once; empty, with nothing decrypted, when
     * any id is not a passage of the owner, not of one of {@code versionIds}, or of a version that is not {@code ready}.
     */
    public Optional<List<Passage>> passages(List<UUID> ids, Set<UUID> versionIds) {
        List<UUID> wanted = List.copyOf(new LinkedHashSet<>(ids));
        if (wanted.isEmpty()) {
            return Optional.of(List.of());
        }
        return reading(() -> checked(wanted, versionIds).map(found -> wanted.stream()
                .map(id -> decrypt(found.get(id))).toList()));
    }

    /**
     * The rows of the passages with these ids, by id; empty, with nothing decrypted, when any id is not a passage of
     * the owner, not of one of {@code versionIds}, or of a version that is not {@code ready}.
     */
    private Optional<Map<UUID, PassageRow>> checked(List<UUID> wanted, Set<UUID> versionIds) {
        Map<UUID, PassageRow> found = materials.findPassages(wanted).stream()
                .collect(Collectors.toMap(PassageRow::id, row -> row, (first, second) -> first));
        if (found.size() != wanted.size() || !found.keySet().containsAll(wanted)) {
            return Optional.empty();
        }
        Set<UUID> versions = found.values().stream().map(PassageRow::versionId).collect(Collectors.toSet());
        return versionIds.containsAll(versions) && versions.stream().allMatch(this::ready) ? Optional.of(found)
                : Optional.empty();
    }

    /**
     * The sections of the owner's passages with these ids (internal contract 1.39.0), in the order given, each id once:
     * the passages {@link SectionRun} says under {@link SectionRun.Limits#SECTION}, decrypted, in reading order, the
     * id's own among them. Empty, with nothing decrypted, exactly when {@link #passages} of the same ids is. Each
     * version is read in one query, of the ordinals within the limits' reach of one of its passages, and of those only
     * the passages the rule looks at are opened, each once whatever the ids it serves.
     */
    public Optional<List<Section>> sections(List<UUID> ids, Set<UUID> versionIds) {
        return runs(ids, versionIds, SectionRun.Limits.SECTION);
    }

    /**
     * The chapters of the owner's passages with these ids (internal contract 1.42.0): exactly {@link #sections}, under
     * {@link SectionRun.Limits#CHAPTER}.
     */
    public Optional<List<Section>> chapters(List<UUID> ids, Set<UUID> versionIds) {
        return runs(ids, versionIds, SectionRun.Limits.CHAPTER);
    }

    /** {@link #sections} or {@link #chapters}, as the limits say. */
    private Optional<List<Section>> runs(List<UUID> ids, Set<UUID> versionIds, SectionRun.Limits limits) {
        List<UUID> wanted = List.copyOf(new LinkedHashSet<>(ids));
        if (wanted.isEmpty()) {
            return Optional.of(List.of());
        }
        return reading(() -> checked(wanted, versionIds).map(found -> {
            Map<UUID, Map<Integer, Opened>> byVersion = new HashMap<>();
            found.values().stream().collect(Collectors.groupingBy(PassageRow::versionId)).forEach((version, hits) ->
                    byVersion.put(version, around(version, hits, limits.reach())));
            return wanted.stream().map(id -> section(found.get(id), byVersion, limits)).toList();
        }));
    }

    /** The passages of a version within {@code reach} ordinals of these ones, by ordinal, none opened yet. */
    private Map<Integer, Opened> around(UUID versionId, List<PassageRow> hits, int reach) {
        Set<Integer> ordinals = new TreeSet<>();
        for (PassageRow hit : hits) {
            for (int at = Math.max(0, hit.ordinal() - reach); at <= hit.ordinal() + reach; at++) {
                ordinals.add(at);
            }
        }
        Map<Integer, Opened> around = new HashMap<>();
        materials.passagesAt(versionId, ordinals).forEach(row -> around.put(row.ordinal(), new Opened(row)));
        return around;
    }

    private static Section section(PassageRow hit, Map<UUID, Map<Integer, Opened>> byVersion,
                                   SectionRun.Limits limits) {
        Map<Integer, Opened> pieces = byVersion.get(hit.versionId());
        SectionRun.Range run = SectionRun.of(hit.ordinal(), pieces::get, limits);
        return new Section(hit.id(), IntStream.rangeClosed(run.first(), run.last())
                .mapToObj(at -> pieces.get(at).passage()).toList());
    }

    /** A passage of a version read for its section or chapter, decrypted the first time the rule looks at it. */
    private final class Opened implements SectionRun.Piece {
        private final PassageRow row;
        private Passage passage;

        Opened(PassageRow row) {
            this.row = row;
        }

        Passage passage() {
            if (passage == null) {
                passage = decrypt(row);
            }
            return passage;
        }

        @Override
        public List<String> path() {
            return passage().sectionPath();
        }

        @Override
        public int length() {
            String text = passage().text();
            return text.codePointCount(0, text.length());
        }
    }

    /**
     * Where the owner's passages with these ids stand, in the order given, each once; an id that is not a passage of
     * the owner, not of one of {@code versionIds}, or of a version that is not {@code ready} is left out. No passage
     * text is decrypted.
     */
    public List<Place> places(List<UUID> ids, Set<UUID> versionIds) {
        List<UUID> wanted = ids.stream().filter(Objects::nonNull).distinct().toList();
        if (wanted.isEmpty() || versionIds.isEmpty()) {
            return List.of();
        }
        return reading(() -> {
            Map<UUID, PassageRow> found = materials.findPassages(wanted).stream()
                    .collect(Collectors.toMap(PassageRow::id, row -> row, (first, second) -> first));
            Map<UUID, Optional<MaterialRow>> materialOfVersion = new HashMap<>();
            Map<UUID, String> names = new HashMap<>();
            List<Place> places = new ArrayList<>();
            for (UUID id : wanted) {
                PassageRow row = found.get(id);
                if (row == null || !versionIds.contains(row.versionId())) {
                    continue;
                }
                Optional<MaterialRow> material = materialOfVersion.computeIfAbsent(row.versionId(), version ->
                        materials.findVersion(version).filter(candidate -> Materials.READY.equals(candidate.state()))
                                .flatMap(ready -> materials.findMaterial(ready.materialId())));
                if (material.isEmpty()) {
                    continue;
                }
                MaterialRow source = material.get();
                String name = names.computeIfAbsent(source.id(), key -> vault.decryptText(new Binding(Uploads.MATERIAL,
                        Uploads.FIELD_NAME, source.id(), source.ownerId()), source.name()));
                Passages.Place place = Passages.place(vault.decrypt(Passages.place(row.id(), row.ownerId()),
                        row.place()));
                places.add(new Place(row.id(), row.versionId(), source.id(), name, place.sectionPath(), row.page()));
            }
            return List.copyOf(places);
        });
    }

    /**
     * Which of these versions are removed for the owner: gone (or another owner's), {@code discarded}, with their
     * removal pending, or of a material that is gone.
     */
    public Set<UUID> removedVersions(Collection<UUID> versionIds) {
        if (versionIds.isEmpty()) {
            return Set.of();
        }
        return reading(() -> {
            Set<UUID> removed = new HashSet<>();
            for (UUID versionId : new LinkedHashSet<>(versionIds)) {
                if (removed(materials.findVersion(versionId).orElse(null))) {
                    removed.add(versionId);
                }
            }
            return Set.copyOf(removed);
        });
    }

    /**
     * Page {@code page} of the owner's version {@code versionId} of material {@code materialId}, as the class says;
     * empty when the version is not that material's, is removed or not {@code ready} or {@code superseded}, the page
     * is outside 1 to the page total, or it has no view (unless it is unreadable).
     */
    public Optional<VersionPage> versionPage(UUID materialId, UUID versionId, int page) {
        return reading(() -> cited(materialId, versionId, page).flatMap(version -> pages.versionPage(version, page))
                .map(ScopeReads::page));
    }

    /** The picture of that page, as {@link #versionPage} finds it; empty also for a page with no picture. */
    public Optional<PagePicture> versionPicture(UUID materialId, UUID versionId, int page) {
        return reading(() -> cited(materialId, versionId, page)
                .flatMap(version -> pages.versionPicture(version, page)).map(PagePicture::new));
    }

    private Optional<VersionRow> cited(UUID materialId, UUID versionId, int page) {
        if (pages == null || materialId == null || versionId == null) {
            return Optional.empty();
        }
        return materials.findVersion(versionId).filter(row -> !removed(row))
                .filter(row -> materialId.equals(row.materialId())).filter(row -> CITED.contains(row.state()))
                .filter(row -> Materials.hasPage(row, page));
    }

    /**
     * The removed rule (Story 2.5): gone (null: unknown or another owner's), discarded, pending removal, or of a
     * material that is gone.
     */
    private boolean removed(VersionRow version) {
        return version == null || version.removalPending() || Uploads.DISCARDED.equals(version.state())
                || materials.findMaterial(version.materialId()).isEmpty();
    }

    private static VersionPage page(Materials.VersionPage page) {
        return new VersionPage(page.page(), page.pageTotal(),
                page.picture() == null ? null : page.picture().width(),
                page.picture() == null ? null : page.picture().height(),
                page.lines().stream().map(line -> new PageLine(line.text(), line.box())).toList(), page.text(),
                page.passages().stream().map(place -> new PagePlace(place.id(), place.boxes(), place.range())).toList(),
                page.outcome());
    }

    private boolean ready(UUID versionId) {
        return materials.findVersion(versionId).map(VersionRow::state).filter(Materials.READY::equals).isPresent();
    }

    private Passage decrypt(PassageRow row) {
        Passages.Place place = Passages.place(vault.decrypt(Passages.place(row.id(), row.ownerId()), row.place()));
        return new Passage(row.id(), row.versionId(), place.sectionPath(), row.page(),
                vault.decryptText(Passages.text(row.id(), row.ownerId()), row.text()));
    }

    private static List<UUID> ids(List<VersionRow> versions) {
        return List.copyOf(new LinkedHashSet<>(versions.stream().map(VersionRow::id).toList()));
    }

    /** One read-only transaction (or the caller's) for the reads of one answer, as the bound owner. */
    private <T> T reading(Supplier<T> read) {
        OwnerContext.require();
        TransactionTemplate template = new TransactionTemplate(transactions.getObject());
        template.setReadOnly(true);
        return template.execute(status -> read.get());
    }
}
