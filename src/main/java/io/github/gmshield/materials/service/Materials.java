package io.github.gmshield.materials.service;

import io.github.gmshield.materials.data.MaterialStore;
import io.github.gmshield.materials.data.CurrentVersion;
import io.github.gmshield.jobs.service.Jobs;
import io.github.gmshield.library.service.Library;
import io.github.gmshield.limits.service.UsageLimits;
import io.github.gmshield.materials.data.MaterialRow;
import io.github.gmshield.materials.data.MaterialSystemRow;
import io.github.gmshield.materials.data.PageRangeRow;
import io.github.gmshield.materials.data.PageViewRow;
import io.github.gmshield.materials.data.PassageRow;
import io.github.gmshield.materials.data.StepRow;
import io.github.gmshield.materials.data.UploadRow;
import io.github.gmshield.materials.data.UploadStorage;
import io.github.gmshield.materials.data.VersionFileRow;
import io.github.gmshield.materials.data.VersionRow;
import io.github.gmshield.shared.service.OwnerContext;
import io.github.gmshield.vault.service.Binding;
import io.github.gmshield.vault.service.FileStore;
import io.github.gmshield.vault.service.Vault;
import java.io.IOException;
import java.io.OutputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The owner's materials as the interface shows them (Story 1.14): each with its name, decrypted, and the state of its
 * current version, which is the material's state; while that version is {@code uploading}, the upload's progress too;
 * from Story 1.15, its pages once the page total is known and the failure code of a failed version; from Story 1.16,
 * the pages done are the pages its chain gave an outcome; from Story 1.17, the pages of each layer and how many of them
 * have an outcome, and the pages of each outcome, all derived here from the recorded ranges; and {@code reading}, the
 * layer of the pages of the step whose job is offered or running, from its page range and the layer ranges (a held step,
 * or one over every text file of its version, reads no page: Story 1.18). The backend never reads a stage name and
 * names no phase: the frontend chooses the words. From Story 1.18, a passage with its material, section path, page
 * and text ({@link #passage}), and a version's outline ({@link #outline}), decrypted, for their owner only. From Story
 * 1.19, one page of a material on a {@link Ground} ({@link #page}): its picture's size, its lines or text, and its
 * passages' places, and the picture itself ({@link #picture}), streamed piece by piece. From Story 1.20, each
 * material's {@code actions} (those of {@value #ACCEPT}, {@value #REPROCESS}, {@value #RETRY} and {@value #DISCARD}
 * its current version allows now: {@link #actions}, the one place of that rule), the quality report of a version that
 * needs review or is ready ({@link #report}), each page's outcome, an unreadable page with no view answered as one with
 * nothing on it, and only passages of a {@code ready} version.
 * From Story 3.1, the list of a system's materials ({@link #listOfSystem}): those attached to it and those of its
 * campaigns. From Story 3.3, each material's version, size and where it belongs ({@link Belonging}: only ready places,
 * names decrypted, read for a whole page at once), every material when no state is given, and a list leaves out a
 * material that belongs somewhere but whose every place is being deleted. From Story 3.4 a material has several
 * versions: everything above reads its current version ({@link MaterialStore#current}: the newest one that is not
 * {@code discarded}, or the newest one when every version is), and a material whose {@code ready} version is not its
 * current one shows that version as {@link Serving}. Everything acts for the owner of the work
 * ({@link OwnerContext}): another owner's material reads like an unknown one. Nothing here logs a name.
 */
@Service
public class Materials {

    /** Every state a version may be in, as the tables write them. */
    public static final Set<String> STATES = Set.of("uploading", "waiting", "processing", "needs_review", "ready",
            "superseded", "failed", "discarded");
    static final String FAILED = "failed";
    static final String READY = "ready";
    static final String SUPERSEDED = "superseded";
    /** The GM's actions on a material's current version (Story 1.20), in the order the interface shows them. */
    public static final String ACCEPT = "accept";
    public static final String REPROCESS = "reprocess";
    public static final String RETRY = "retry";
    public static final String DISCARD = "discard";
    public static final List<String> ACTIONS = List.of(ACCEPT, REPROCESS, RETRY, DISCARD);
    /** The formats an original is served in (Story 8.6). */
    public static final String ORIGINAL_PDF = "pdf";
    public static final String ORIGINAL_TXT = "txt";
    public static final String ORIGINAL_MARKDOWN = "markdown";
    /** The states whose original is never served (Story 8.6). */
    private static final Set<String> NOT_SERVED = Set.of(SUPERSEDED, "discarded");

    /** The report's warnings (Story 1.20): facts the backend derives, each with a count. */
    public static final String PAGES_UNREADABLE = "report.pages_unreadable";
    public static final String PAGES_UNOPENED = "report.pages_unopened";
    public static final String OUTLINE_EMPTY = "report.outline_empty";
    /** Story 4.2: the pages whose records could not be read (a records step failed for good). */
    public static final String RECORDS_UNREAD = "report.records_unread";
    /** The core types' keys in their fixed order (Story 4.1), the order of the report's records by type. */
    static final List<String> CORE_ORDER = List.of("rule", "spell", "item", "creature", "character_sheet", "encounter",
            "dungeon", "note");
    public static final int DEFAULT_LIMIT = 20;
    public static final int MAX_LIMIT = 50;
    /** The furthest position a list page may start at (a page's {@code offset}): far past any library. */
    public static final int MAX_OFFSET = 100_000;

    private final MaterialStore materials;
    private final UploadStorage uploads;
    private final Vault vault;
    private final ObjectProvider<PlatformTransactionManager> transactions;
    private final JobsInProgress inProgress;
    private final Library library;
    private final FileStore files;
    private final IngestionSettings settings;
    private final ExtractedRecords records;
    private final UsageLimits limits;

    /** Those of these jobs of the bound owner that are offered or running ({@link Jobs#inProgress}). */
    @FunctionalInterface
    interface JobsInProgress {
        Set<UUID> of(Collection<UUID> jobIds);
    }

    @Autowired
    Materials(MaterialStore materials, UploadStorage uploads, Vault vault, FileStore files, Jobs jobs, Library library,
              IngestionSettings settings, ExtractedRecords records, UsageLimits limits,
              ObjectProvider<PlatformTransactionManager> transactions) {
        this(materials, uploads, vault, files, jobs::inProgress, library, settings, records, limits, transactions);
    }

    /**
     * {@code library}: the campaigns of a system ({@link Library#campaignIdsOf}, Story 3.1) and the places a material
     * belongs to ({@link Library#places}, Story 3.3). {@code records}: the counts of a version's records by type for
     * its report (Story 4.2). {@code limits}: whether a failed version's pages fit in its account's month, for its
     * retry (Story 9.3).
     */
    Materials(MaterialStore materials, UploadStorage uploads, Vault vault, FileStore files, JobsInProgress inProgress,
              Library library, IngestionSettings settings, ExtractedRecords records, UsageLimits limits,
              ObjectProvider<PlatformTransactionManager> transactions) {
        this.library = library;
        this.limits = limits;
        this.records = records;
        this.settings = settings;
        this.materials = materials;
        this.uploads = uploads;
        this.vault = vault;
        this.files = files;
        this.inProgress = inProgress;
        this.transactions = transactions;
    }

    /** An unfinished upload: its id, the bytes verified and stored, its length and when it expires. */
    public record Upload(UUID id, long offset, long length, Instant expiresAt) {
    }

    /**
     * An image set still uploading (Story 1.21): its id (its version's) and its images in order. Each image has its
     * place, its upload, its state ({@code open}, {@code complete} or {@code failed}), the bytes verified of its length,
     * its expiry, and, while it is not complete, its file name (to resume it or name it); a failed one has its reason.
     */
    public record ImageSet(UUID id, List<SetImage> images) {
    }

    /** One image of a set still uploading. {@code toString} names no file. */
    public record SetImage(int position, UUID uploadId, String name, String state, long offset, long length,
                           Instant expiresAt, String failure) {
        @Override
        public String toString() {
            return "SetImage[position=" + position + ", state=" + state + "]";
        }
    }

    /**
     * Pages of the version's page total that have an outcome (Stories 1.15 and 1.16); from Story 1.17, the pages with a
     * text layer and with an image only ({@code text}, {@code image}: those of them with an outcome, of all of them),
     * the pages read directly, read by OCR and unreadable, and {@code reading}: {@value PageRangeRow#TEXT} or
     * {@value PageRangeRow#IMAGE} when the pages of the step in progress all have that layer, else null.
     */
    public record Pages(int done, int total, Count text, Count image, int readDirectly, int readByOcr, int unreadable,
                        String reading) {

        /** The pages of the total alone: before any layer or outcome is recorded. */
        public Pages(int done, int total) {
            this(done, total, Count.NONE, Count.NONE, 0, 0, 0, null);
        }

        /** The counts with no step in progress. */
        public Pages(int done, int total, Count text, Count image, int readDirectly, int readByOcr, int unreadable) {
            this(done, total, text, image, readDirectly, readByOcr, unreadable, null);
        }
    }

    /** Pages of a kind that have an outcome, of all the pages of that kind. */
    public record Count(int done, int total) {
        public static final Count NONE = new Count(0, 0);
    }

    /**
     * A material: {@code kind} may be null, {@code upload} is there only while the state is {@code uploading},
     * {@code pages} once the page total is known, and {@code failure} (a code) only when the state is {@code failed};
     * {@code actions}, the GM's actions its current version allows now (Story 1.20), in {@link #ACTIONS} order; from
     * Story 1.21, {@code imageSet} only while an image set is uploading (then {@code upload} is null). From Story 3.3,
     * its {@code version} (a change of where it belongs names it), {@code size} (the current version's bytes, null until
     * known) and where it {@code belongs}. From Story 3.4, {@code serving}: its {@code ready} version while that is
     * not its current one (a new version is being processed), else null. From Story 3.4 part B, {@code superseded}:
     * its superseded versions, newest first (one whose removal is recorded is discarded already, so never among them).
     * From Story 8.6, {@code original}: the cleaned original {@link #original} serves (its format and size), or null
     * when none is served; only the answer for one material ({@link #find}) carries it, a list row has null.
     */
    public record Material(UUID id, String name, String state, String kind, Upload upload, Pages pages,
                           String failure, List<String> actions, ImageSet imageSet, long version, Long size,
                           Belonging belonging, Serving serving, List<Superseded> superseded, OriginalFile original) {

        public Material {
            superseded = superseded == null ? List.of() : List.copyOf(superseded);
        }

        /** A material with no other version serving, none superseded and no original. */
        public Material(UUID id, String name, String state, String kind, Upload upload, Pages pages, String failure,
                        List<String> actions, ImageSet imageSet, long version, Long size, Belonging belonging) {
            this(id, name, state, kind, upload, pages, failure, actions, imageSet, version, size, belonging, null,
                    List.of(), null);
        }

        @Override
        public String toString() {
            return "Material[id=" + id + ", state=" + state + ", version=" + version + "]";
        }
    }

    /**
     * The {@code ready} version of a material that keeps serving while a newer one is processed (Story 3.4): its page
     * total (null when not known) and its size in bytes (null when not known).
     */
    public record Serving(Integer pages, Long size) {
    }

    /**
     * A superseded version of a material (Story 3.4 part B), which the GM may remove: its id, when it was created, its
     * page total (null when not known) and its size in bytes (null when not known).
     */
    public record Superseded(UUID id, Instant createdAt, Integer pages, Long size) {
    }

    /** A system a material belongs to, or a campaign's system (Story 3.3): its id and its name, decrypted. */
    public record Place(UUID id, String name) {
        @Override
        public String toString() {
            return "Place[id=" + id + "]";
        }
    }

    /** A campaign a material belongs to (Story 3.3): its id, its name and its system. */
    public record CampaignPlace(UUID id, String name, Place system) {
        @Override
        public String toString() {
            return "CampaignPlace[id=" + id + ", system=" + system + "]";
        }
    }

    /**
     * Where a material belongs (Story 3.3): its campaign (null when none), or its systems (empty when none), the ready
     * ones only. A material uploaded with neither has both empty.
     */
    public record Belonging(CampaignPlace campaign, List<Place> systems) {
        public static final Belonging NOWHERE = new Belonging(null, List.of());
    }

    /**
     * A passage of a material's version (Story 1.18): its material (id and name), version, section path (outermost
     * first), page and text. {@code toString} names ids and the page only.
     */
    public record Passage(UUID id, UUID materialId, String materialName, UUID versionId, List<String> sectionPath,
                          int page, String text) {
        @Override
        public String toString() {
            return "Passage[id=" + id + ", versionId=" + versionId + ", page=" + page + "]";
        }
    }

    /** One section of a version's outline (Story 1.18): its heading's level and title, and the page it starts on. */
    public record Section(int level, String title, int page) {
        @Override
        public String toString() {
            return "Section[level=" + level + ", page=" + page + "]";
        }
    }

    /**
     * The ground a page is served on (Story 1.19, AD-11): {@link #REVIEW}, the owner reviewing a version, serves the
     * material's current version while it is {@code needs_review} or {@code ready}. Epics 2 and 3 add their grounds.
     */
    public enum Ground {
        REVIEW("review", Set.of(IngestionSteps.NEEDS_REVIEW, "ready"));

        private final String word;
        private final Set<String> states;

        Ground(String word, Set<String> states) {
            this.word = word;
            this.states = states;
        }

        /** The ground of this word; empty for a missing or unknown one. */
        public static Optional<Ground> of(String word) {
            for (Ground ground : values()) {
                if (ground.word.equals(word)) {
                    return Optional.of(ground);
                }
            }
            return Optional.empty();
        }

        boolean serves(VersionRow version) {
            return states.contains(version.state());
        }
    }

    /** A picture's size in pixels. */
    public record PictureSize(int width, int height) {
    }

    /** A text line of a picture page and its box, {@code [left, top, right, bottom]} as fractions of the picture. */
    public record Line(String text, List<Double> box) {
        @Override
        public String toString() {
            return "Line[box=" + box + "]";
        }
    }

    /** A passage's place on its page: its boxes (a picture page), or its range in the page's text (a text page). */
    public record PagePassage(UUID id, List<List<Double>> boxes, List<Integer> range) {
    }

    /**
     * One page of a version (Story 1.19): its number and the version's page total, its picture's size and its lines
     * (a PDF page), or its text (a text page: {@code picture} and {@code text} null otherwise, {@code lines} empty),
     * and the places of the passages on it, in reading order; from Story 1.20 its outcome (null when it has none). An
     * unreadable page with no view has no picture, no lines, no text and no passages. {@code toString} names numbers
     * only.
     */
    public record VersionPage(int page, int pageTotal, PictureSize picture, List<Line> lines, String text,
                              List<PagePassage> passages, String outcome) {
        @Override
        public String toString() {
            return "VersionPage[page=" + page + ", pageTotal=" + pageTotal + "]";
        }
    }

    /** A page's picture as the file store holds it: WebP, streamed one decrypted piece at a time. */
    public final class Picture {
        private final UUID owner;
        private final UUID fileId;
        private final long size;
        private final int pieces;

        Picture(VersionFileRow file) {
            this.owner = file.ownerId();
            this.fileId = file.fileId();
            this.size = file.sizeBytes();
            this.pieces = file.pieceCount();
        }

        public long size() {
            return size;
        }

        public void writeTo(OutputStream out) throws IOException {
            for (int index = 0; index < pieces; index++) {
                out.write(files.readPiece(owner, fileId, index));
            }
        }

        @Override
        public String toString() {
            return "Picture[fileId=" + fileId + ", size=" + size + "]";
        }
    }

    /**
     * The cleaned original a material serves for download (Story 8.6): its format ({@value #ORIGINAL_PDF},
     * {@value #ORIGINAL_TXT} or {@value #ORIGINAL_MARKDOWN}) and its size in bytes.
     */
    public record OriginalFile(String format, long sizeBytes) {
    }

    /**
     * A material's cleaned original (Story 8.6), as the file store holds it: streamed one decrypted piece (4 MiB) at a
     * time, never whole in memory, with its format, media type and the file name it is saved under. {@code toString}
     * names ids, the format and the size only.
     */
    public final class Original {
        private final UUID owner;
        private final UUID fileId;
        private final long size;
        private final int pieces;
        private final String format;
        private final String fileName;

        Original(VersionFileRow file, String format, String fileName) {
            this.owner = file.ownerId();
            this.fileId = file.fileId();
            this.size = file.sizeBytes();
            this.pieces = file.pieceCount();
            this.format = format;
            this.fileName = fileName;
        }

        public long size() {
            return size;
        }

        /** {@value #ORIGINAL_PDF}, {@value #ORIGINAL_TXT} or {@value #ORIGINAL_MARKDOWN}. */
        public String format() {
            return format;
        }

        public UUID fileId() {
            return fileId;
        }

        /** The media type the original is served as. */
        public String mediaType() {
            return switch (format) {
                case ORIGINAL_TXT -> "text/plain;charset=utf-8";
                case ORIGINAL_MARKDOWN -> "text/markdown;charset=utf-8";
                default -> "application/pdf";
            };
        }

        /** The name the file is saved under: the material's name with its format's extension, never twice. */
        public String fileName() {
            return fileName;
        }

        /** Writes the original, one piece at a time; a piece missing (a deletion meanwhile) fails mid-stream. */
        public void writeTo(OutputStream out) throws IOException {
            for (int index = 0; index < pieces; index++) {
                out.write(files.readPiece(owner, fileId, index));
            }
        }

        @Override
        public String toString() {
            return "Original[fileId=" + fileId + ", format=" + format + ", size=" + size + "]";
        }
    }

    /** A run of pages, {@code firstPage} to {@code lastPage} inclusive. */
    public record PageRun(int firstPage, int lastPage) {
    }

    /** A fact of the quality report (Story 1.20): its code ({@link #PAGES_UNREADABLE}, ...) and its count. */
    public record Warning(String code, int count) {
    }

    /** How many records of one core type a version has (Story 4.2): the type's key and the count, never 0. */
    public record RecordCount(String type, long count) {
    }

    /**
     * The quality report of a version (Story 1.20): its outline in reading order, its unreadable pages as runs, and
     * its warnings. The counts are the material's {@link Pages}. From Story 4.2, its records by type, in the core
     * types' order, each type with at least one.
     */
    public record Report(List<Section> outline, List<PageRun> unreadable, List<Warning> warnings,
                         List<RecordCount> records) {
        @Override
        public String toString() {
            return "Report[sections=" + outline.size() + ", unreadable=" + unreadable.size() + ", records="
                    + records.size() + "]";
        }
    }

    /**
     * One page of materials, the cursor of the next one (null when this is the last), and how many materials the list
     * has in all for the same states (and system). The total counts a material whose every place is being deleted,
     * which a page leaves out, until that deletion is done.
     */
    public record Page(List<Material> items, UUID nextCursor, long total) {
    }

    /**
     * The owner's materials whose current version is in one of {@code states} (from Story 3.3, in any state when it is
     * null), newest first, after the material {@code cursor} when it is given, at most {@code limit} (1 to
     * {@value #MAX_LIMIT}). A material whose every place is being deleted is left out (a page may then be shorter).
     */
    public Page list(Collection<String> states, UUID cursor, int limit) {
        return list(states, cursor, 0, limit);
    }

    /**
     * As {@link #list(Collection, UUID, int)}, from a position instead of a cursor when {@code offset} is above zero:
     * the materials after the {@code offset} newest ones (0 to {@value #MAX_OFFSET}), so a client can show numbered
     * pages. A cursor and an offset together are refused.
     */
    public Page list(Collection<String> states, UUID cursor, int offset, int limit) {
        checkList(states, cursor, offset, limit);
        Set<String> in = statesOrAll(states);
        return reading(() -> page(offset > 0 ? materials.currentFrom(in, offset, limit + 1)
                : materials.currentIn(in, cursor, limit + 1), limit, materials.currentCount(in)));
    }

    /**
     * As {@link #list}, only the materials of the owner's system {@code systemId} (Story 3.1): those attached to it, and
     * those of its campaigns. Empty for an unknown system or another owner's.
     */
    public Optional<Page> listOfSystem(Collection<String> states, UUID systemId, UUID cursor, int limit) {
        return listOfSystem(states, systemId, cursor, 0, limit);
    }

    /** As {@link #listOfSystem(Collection, UUID, UUID, int)}, from a position when {@code offset} is above zero. */
    public Optional<Page> listOfSystem(Collection<String> states, UUID systemId, UUID cursor, int offset, int limit) {
        checkList(states, cursor, offset, limit);
        Set<String> in = statesOrAll(states);
        return reading(() -> library.campaignIdsOf(systemId).map(campaigns -> page(
                offset > 0 ? materials.currentAttachedFrom(in, systemId, campaigns, offset, limit + 1)
                        : materials.currentAttached(in, systemId, campaigns, cursor, limit + 1),
                limit, materials.currentAttachedCount(in, systemId, campaigns))));
    }

    private static void checkList(Collection<String> states, UUID cursor, int offset, int limit) {
        if ((states != null && (states.isEmpty() || !STATES.containsAll(states))) || limit < 1 || limit > MAX_LIMIT
                || offset < 0 || offset > MAX_OFFSET || (offset > 0 && cursor != null)) {
            throw new IllegalArgumentException("materials.list_invalid");
        }
    }

    private static Set<String> statesOrAll(Collection<String> states) {
        return states == null ? STATES : Set.copyOf(states);
    }

    private Page page(List<CurrentVersion> found, int limit, long total) {
        List<CurrentVersion> page = found.size() > limit ? found.subList(0, limit) : found;
        UUID next = found.size() > limit ? page.getLast().material().id() : null;
        return new Page(views(page, true), next, total);
    }

    /**
     * A material as the data export lists it (Story 8.6 part B): its view (as a list row shows it), its current
     * version's format, and the cleaned original {@link #original} serves (null for none).
     */
    record Listed(Material material, String format, OriginalFile original) {
    }

    /** One page of {@link Listed} materials, and the cursor of the next (null on the last). */
    record ListedPage(List<Listed> items, UUID nextCursor) {
    }

    /**
     * Every material of the owner in any state, newest first as {@link #list} pages them, after the material
     * {@code cursor} when it is given, at most {@code limit} (1 to {@value #MAX_LIMIT}), each with its format and the
     * original it serves: one read of the original's file per material of the page (Story 8.6 part B, the data
     * export, which runs in the background). A material whose every place is being deleted is left out.
     */
    ListedPage listedWithOriginals(UUID cursor, int limit) {
        checkList(null, cursor, 0, limit);
        return reading(() -> {
            List<CurrentVersion> found = materials.currentIn(STATES, cursor, limit + 1);
            List<CurrentVersion> page = found.size() > limit ? found.subList(0, limit) : found;
            UUID next = found.size() > limit ? page.getLast().material().id() : null;
            Map<UUID, Material> shown = views(page, true).stream()
                    .collect(Collectors.toMap(Material::id, Function.identity()));
            List<Listed> items = new ArrayList<>(page.size());
            for (CurrentVersion row : page) {
                Material material = shown.get(row.material().id());
                if (material != null) {
                    items.add(new Listed(material, row.version().format(), servedOriginal(row)
                            .map(served -> new OriginalFile(served.format(), served.file().sizeBytes())).orElse(null)));
                }
            }
            return new ListedPage(items, next);
        });
    }

    /** The owner's material with this id; empty for an unknown id or another owner's. */
    public Optional<Material> find(UUID id) {
        return reading(() -> materials.current(id).map(found -> views(List.of(found), false).getFirst()));
    }

    /**
     * The cleaned original of the owner's material (Story 8.6), as ingestion stored it ({@code version_file} role
     * {@value VersionFileRow#ORIGINAL}): a PDF with its active content removed, a text or Markdown file unchanged, or
     * the one PDF assembled from an image set. It is the current version's when that version has one, else the newest
     * {@code ready} version's; never a superseded or discarded version's. Empty for an unknown material, another
     * owner's, or one with neither. The transaction only finds the file: the pieces are read as they are written,
     * after it.
     */
    public Optional<Original> original(UUID materialId) {
        return reading(() -> materials.current(materialId).flatMap(current -> servedOriginal(current)
                .map(found -> new Original(found.file(), found.format(), originalName(name(current.material()),
                        found.format())))));
    }

    /** The original a material serves, with its format: the file and the version it belongs to. */
    private record ServedOriginal(VersionFileRow file, String format) {
    }

    private Optional<ServedOriginal> servedOriginal(CurrentVersion current) {
        Optional<ServedOriginal> own = servedOriginal(current.version());
        if (own.isPresent()) {
            return own;
        }
        List<VersionRow> ready = materials.readyOf(List.of(current.material().id()));
        return ready.isEmpty() ? Optional.empty() : servedOriginal(ready.getLast());
    }

    private Optional<ServedOriginal> servedOriginal(VersionRow version) {
        String format = originalFormat(version.format());
        if (format == null || NOT_SERVED.contains(version.state())) {
            return Optional.empty();
        }
        return materials.versionFiles(version.id(), Set.of(VersionFileRow.ORIGINAL)).stream().findFirst()
                .map(file -> new ServedOriginal(file, format));
    }

    /**
     * The format a version's cleaned original is served in: a PDF and an image set (assembled into one PDF) as
     * {@value #ORIGINAL_PDF}, text and Markdown as themselves; null for any other format.
     */
    static String originalFormat(String versionFormat) {
        if (versionFormat == null) {
            return null;
        }
        return switch (versionFormat) {
            case "pdf", Format.IMAGES -> ORIGINAL_PDF;
            case "txt" -> ORIGINAL_TXT;
            case "markdown" -> ORIGINAL_MARKDOWN;
            default -> null;
        };
    }

    /**
     * The name an original is saved under: the material's name with the format's extension ({@code pdf}, {@code txt}
     * or {@code md}), which is not added again when the name already ends with it (in any case; {@code .markdown}
     * counts for Markdown).
     */
    static String originalName(String name, String format) {
        String base = name == null || name.isBlank() ? "original" : name.strip();
        String lower = base.toLowerCase(java.util.Locale.ROOT);
        return switch (format) {
            case ORIGINAL_TXT -> lower.endsWith(".txt") ? base : base + ".txt";
            case ORIGINAL_MARKDOWN -> lower.endsWith(".md") || lower.endsWith(".markdown") ? base : base + ".md";
            default -> lower.endsWith(".pdf") ? base : base + ".pdf";
        };
    }

    private String name(MaterialRow material) {
        return vault.decryptText(new Binding(Uploads.MATERIAL, Uploads.FIELD_NAME, material.id(), material.ownerId()),
                material.name());
    }

    /**
     * The owner's passage with this id; empty for an unknown id or another owner's, and from Story 1.20 for a passage of
     * a version that is not {@code ready}: nothing of a version the GM has not accepted reaches a later feature. From
     * Story 2.2 it is not public: another module reads passages for a campaign only through {@link ScopeReads}.
     */
    Optional<Passage> passage(UUID id) {
        return reading(() -> materials.findPassage(id).flatMap(row -> materials.findVersion(row.versionId())
                .filter(version -> READY.equals(version.state()))
                .flatMap(version -> materials.findMaterial(version.materialId()))
                .map(material -> passage(row, material))));
    }

    private Passage passage(PassageRow row, MaterialRow material) {
        Passages.Place place = Passages.place(vault.decrypt(Passages.place(row.id(), row.ownerId()), row.place()));
        return new Passage(row.id(), material.id(),
                vault.decryptText(new Binding(Uploads.MATERIAL, Uploads.FIELD_NAME, material.id(), material.ownerId()),
                        material.name()),
                row.versionId(), place.sectionPath(), row.page(),
                vault.decryptText(Passages.text(row.id(), row.ownerId()), row.text()));
    }

    /**
     * The outline of the owner's version with this id, its sections in reading order; empty for an unknown version,
     * another owner's, or one whose passages are not recorded yet.
     */
    public Optional<List<Section>> outline(UUID versionId) {
        return reading(() -> materials.findOutline(versionId).map(row -> Passages.outline(
                        vault.decrypt(Passages.outline(row.id(), row.ownerId()), row.outline())).stream()
                .map(entry -> new Section(entry.level(), entry.title(), entry.page())).toList()));
    }

    /**
     * The quality report of the owner's material (Story 1.20): its current version's, while that version needs review
     * or is ready; empty for an unknown material, another owner's, or a version in any other state. The warnings:
     * {@value #PAGES_UNREADABLE} (the unreadable pages), {@value #PAGES_UNOPENED} (those of them with no page view: their
     * reading crashed) and {@value #OUTLINE_EMPTY} (no section was found), each only when it holds; from Story 4.2,
     * {@value #RECORDS_UNREAD} (the pages of its records steps that failed for good), and its records by type.
     */
    public Optional<Report> report(UUID materialId) {
        return reading(() -> materials.current(materialId).map(CurrentVersion::version)
                .filter(version -> REVIEWED.contains(version.state())).map(version -> {
                    List<Section> outline = materials.findOutline(version.id()).map(row -> Passages.outline(
                                    vault.decrypt(Passages.outline(row.id(), row.ownerId()), row.outline())).stream()
                            .map(entry -> new Section(entry.level(), entry.title(), entry.page())).toList())
                            .orElse(List.of());
                    List<PageRun> unreadable = runs(materials.pageOutcomes(List.of(version.id())).stream()
                            .filter(range -> PageRangeRow.UNREADABLE.equals(range.value()))
                            .sorted(Comparator.comparingInt(PageRangeRow::firstPage)).toList());
                    int pages = unreadable.stream().mapToInt(run -> run.lastPage() - run.firstPage() + 1).sum();
                    int opened = unreadable.stream().mapToInt(run -> materials.pagesWithView(version.id(),
                            run.firstPage(), run.lastPage()).size()).sum();
                    List<Warning> warnings = new java.util.ArrayList<>();
                    if (pages > 0) {
                        warnings.add(new Warning(PAGES_UNREADABLE, pages));
                    }
                    if (pages > opened) {
                        warnings.add(new Warning(PAGES_UNOPENED, pages - opened));
                    }
                    if (outline.isEmpty()) {
                        warnings.add(new Warning(OUTLINE_EMPTY, 0));
                    }
                    int unread = materials.steps(version.id()).stream().filter(StepRow::recordsUnread)
                            .mapToInt(step -> step.lastPage() - step.firstPage() + 1).sum();
                    if (unread > 0) {
                        warnings.add(new Warning(RECORDS_UNREAD, unread));
                    }
                    return new Report(outline, unreadable, List.copyOf(warnings), recordCounts(version.id()));
                }));
    }

    /** A version's records by type (Story 4.2), in the core types' order, then the other keys; none: left out. */
    private List<RecordCount> recordCounts(UUID versionId) {
        Map<String, Long> counts = records.countsByType(List.of(versionId));
        // The core types in their fixed order, then (Story 4.4 part B) the other keys alphabetically.
        List<RecordCount> found = new ArrayList<>(CORE_ORDER.stream()
                .filter(type -> counts.getOrDefault(type, 0L) > 0).map(type -> new RecordCount(type, counts.get(type)))
                .toList());
        counts.keySet().stream().filter(type -> !CORE_ORDER.contains(type) && counts.get(type) > 0).sorted()
                .forEach(type -> found.add(new RecordCount(type, counts.get(type))));
        return List.copyOf(found);
    }

    /** The states whose report and pages the GM reads (Story 1.20). */
    static final Set<String> REVIEWED = Set.of(IngestionSteps.NEEDS_REVIEW, READY);

    /** Ranges by first page as runs of consecutive pages: adjacent or overlapping ranges become one. */
    static List<PageRun> runs(List<PageRangeRow> ranges) {
        List<PageRun> runs = new java.util.ArrayList<>();
        for (PageRangeRow range : ranges) {
            PageRun last = runs.isEmpty() ? null : runs.getLast();
            if (last != null && last.lastPage() >= range.firstPage() - 1) {
                runs.set(runs.size() - 1, new PageRun(last.firstPage(), Math.max(last.lastPage(), range.lastPage())));
            } else {
                runs.add(new PageRun(range.firstPage(), range.lastPage()));
            }
        }
        return List.copyOf(runs);
    }

    /**
     * Page {@code page} of the owner's material on {@code ground}: empty for an unknown material or another owner's,
     * a current version the ground does not serve, a page outside 1 to the page total, or a page with no page view
     * unless it is unreadable (its reading crashed: Story 1.20), which is a page with nothing on it.
     */
    public Optional<VersionPage> page(UUID materialId, int page, Ground ground) {
        return reading(() -> served(materialId, page, ground).flatMap(version -> versionPage(version, page)));
    }

    /** The picture of that page, as {@link #page} finds it; empty also for a page with no picture. */
    public Optional<Picture> picture(UUID materialId, int page, Ground ground) {
        return reading(() -> served(materialId, page, ground).flatMap(version -> versionPicture(version, page)));
    }

    /** The material's current version when the ground serves it and the page is one of its pages. */
    private Optional<VersionRow> served(UUID materialId, int page, Ground ground) {
        return materials.current(materialId).map(CurrentVersion::version).filter(ground::serves)
                .filter(version -> hasPage(version, page));
    }

    /** Whether {@code page} is one of the version's pages: 1 to its page total, once that is known. */
    static boolean hasPage(VersionRow version, int page) {
        return version.pageTotal() != null && page >= 1 && page <= version.pageTotal();
    }

    /**
     * Page {@code page} of a version already found to be served, in the caller's read (also {@link ScopeReads}, Story
     * 2.7): its view, or an unreadable page with no view as one with nothing on it; empty for a page with no view
     * otherwise.
     */
    Optional<VersionPage> versionPage(VersionRow version, int page) {
        String outcome = materials.outcomesWithin(version.id(), page, page).stream().findFirst()
                .map(PageRangeRow::value).orElse(null);
        return materials.findPageView(version.id(), page).map(view -> versionPage(version, view, outcome))
                .or(() -> PageRangeRow.UNREADABLE.equals(outcome) ? Optional.of(new VersionPage(page,
                        version.pageTotal(), null, List.of(), null, List.of(), outcome)) : Optional.empty());
    }

    /** The picture of page {@code page} of a version already found to be served; empty for a page with none. */
    Optional<Picture> versionPicture(VersionRow version, int page) {
        return materials.findPageView(version.id(), page).filter(PageViewRow::hasPicture)
                .flatMap(view -> materials.versionFile(version.id(), view.pictureFileId()))
                .filter(file -> VersionFileRow.PICTURE.equals(file.role())).map(Picture::new);
    }

    private VersionPage versionPage(VersionRow version, PageViewRow view, String outcome) {
        PageViews.Content content = PageViews.content(vault.decrypt(PageViews.content(view.id(), view.ownerId()),
                view.content()));
        List<PagePassage> passages = materials.passagesOnPage(version.id(), view.page()).stream().map(row -> {
            Passages.Place place = Passages.place(vault.decrypt(Passages.place(row.id(), row.ownerId()), row.place()));
            return new PagePassage(row.id(), place.boxes(), place.range());
        }).toList();
        List<Line> lines = content.lines().stream().map(line -> new Line(line.text(), line.box())).toList();
        return new VersionPage(view.page(), version.pageTotal(),
                view.hasPicture() ? new PictureSize(view.width(), view.height()) : null, lines, content.text(),
                passages, outcome);
    }

    /**
     * The materials as the interface shows them, with every read done once for all of them. {@code listed}: a material
     * that belongs somewhere but whose every place is being deleted is left out.
     */
    private List<Material> views(List<CurrentVersion> found, boolean listed) {
        UUID owner = OwnerContext.require();
        Map<UUID, Belonging> belongings = belongings(found.stream().map(CurrentVersion::material).toList());
        List<CurrentVersion> rows = listed
                ? found.stream().filter(row -> belongings.containsKey(row.material().id())).toList() : found;
        List<UUID> uploading = rows.stream().map(CurrentVersion::version)
                .filter(version -> Uploads.UPLOADING.equals(version.state())).map(version -> version.id()).toList();
        // A plain upload's one open row; a set's members are grouped apart, by version (Story 1.21).
        Map<UUID, UploadRow> open = uploads.joined().openForVersions(owner, uploading).stream()
                .filter(row -> !row.member())
                .collect(Collectors.toMap(UploadRow::versionId, Function.identity(), (first, second) -> first));
        Map<UUID, List<UploadRow>> sets = uploads.joined().membersOf(owner, uploading).stream()
                .collect(Collectors.groupingBy(UploadRow::versionId));
        List<UUID> counted = rows.stream().map(CurrentVersion::version).filter(version -> version.pageTotal() != null)
                .map(version -> version.id()).toList();
        // One read per kind of range for all the listed versions; the counts are derived here.
        Map<UUID, List<PageRangeRow>> layers = byVersion(materials.pageLayers(counted));
        Map<UUID, List<PageRangeRow>> outcomes = byVersion(materials.pageOutcomes(counted));
        // The step in progress: the version's unended steps, then which of their jobs are offered or running.
        // A held step has no job, and one over every text file or (Story 4.2) over passages reads no page: none is ever
        // in progress here.
        List<StepRow> unended = counted.isEmpty() ? List.of() : materials.unendedSteps(counted).stream()
                .filter(step -> step.jobId() != null && !step.inputTexts() && !step.inputPassages()).toList();
        Set<UUID> running = unended.isEmpty() ? Set.of()
                : inProgress.of(unended.stream().map(StepRow::jobId).toList());
        Map<UUID, List<StepRow>> current = unended.stream().filter(step -> running.contains(step.jobId()))
                .collect(Collectors.groupingBy(StepRow::versionId));
        // Story 3.4: the ready version that keeps serving, for the materials whose current version is another one.
        List<UUID> replacing = rows.stream().filter(row -> !READY.equals(row.version().state()))
                .map(row -> row.material().id()).toList();
        Map<UUID, VersionRow> serving = materials.readyOf(replacing).stream()
                .collect(Collectors.toMap(VersionRow::materialId, Function.identity(), (first, second) -> second));
        // Story 3.4 part B: the superseded versions of every listed material, newest first, in one read.
        Map<UUID, List<Superseded>> superseded = materials.supersededOf(rows.stream()
                        .map(row -> row.material().id()).toList()).stream()
                .collect(Collectors.groupingBy(VersionRow::materialId, java.util.LinkedHashMap::new,
                        Collectors.mapping(version -> new Superseded(version.id(), version.createdAt(),
                                version.pageTotal(), version.sizeBytes()), Collectors.toList())));
        // Story 8.6: the original served, for the answer of one material only (a list row has null: no read per row).
        Map<UUID, OriginalFile> originals = new java.util.HashMap<>();
        if (!listed) {
            rows.forEach(row -> servedOriginal(row).ifPresent(served -> originals.put(row.material().id(),
                    new OriginalFile(served.format(), served.file().sizeBytes()))));
        }
        return rows.stream().map(row -> {
            UploadRow upload = Uploads.UPLOADING.equals(row.version().state()) ? open.get(row.version().id()) : null;
            Integer total = row.version().pageTotal();
            Pages pages = total == null ? null : pages(total, layers.getOrDefault(row.version().id(), List.of()),
                    outcomes.getOrDefault(row.version().id(), List.of()),
                    current.getOrDefault(row.version().id(), List.of()));
            return new Material(row.material().id(), name(row.material()),
                    row.version().state(), row.material().kind(),
                    upload == null ? null : new Upload(upload.id(), upload.offset(), upload.length(), upload.expiresAt()),
                    pages, FAILED.equals(row.version().state()) ? row.version().failureCode() : null,
                    actions(row.version().state(), pages == null ? 0 : pages.unreadable(),
                            IngestionSteps.retryCheck(materials, uploads, settings, limits,
                                    row.version()) == IngestionSteps.RetryCheck.ALLOWED),
                    imageSet(row.version(), sets.get(row.version().id())), row.material().version(),
                    row.version().sizeBytes(), belongings.getOrDefault(row.material().id(), Belonging.NOWHERE),
                    serving(serving.get(row.material().id())),
                    superseded.getOrDefault(row.material().id(), List.of()), originals.get(row.material().id()));
        }).toList();
    }

    private static Serving serving(VersionRow ready) {
        return ready == null ? null : new Serving(ready.pageTotal(), ready.sizeBytes());
    }

    /**
     * Where each of these materials belongs (Story 3.3), from one read of their systems and one read of the library:
     * the ready places only. A material that belongs somewhere but none of whose places is ready (every one is being
     * deleted) is left out of the map.
     */
    Map<UUID, Belonging> belongings(List<MaterialRow> rows) {
        return belongings(materials, library, rows);
    }

    /** {@link #belongings(List)} from these stores, for a service that has no {@link Materials} (Story 3.4). */
    static Map<UUID, Belonging> belongings(MaterialStore materials, Library library, List<MaterialRow> rows) {
        if (rows.isEmpty()) {
            return Map.of();
        }
        Map<UUID, List<UUID>> systemsOf = materials.systemsOf(rows.stream().map(MaterialRow::id).toList()).stream()
                .collect(Collectors.groupingBy(MaterialSystemRow::materialId, java.util.LinkedHashMap::new,
                        Collectors.mapping(MaterialSystemRow::systemId, Collectors.toList())));
        Set<UUID> campaignIds = rows.stream().map(MaterialRow::campaignId).filter(java.util.Objects::nonNull)
                .collect(Collectors.toSet());
        Set<UUID> systemIds = systemsOf.values().stream().flatMap(List::stream).collect(Collectors.toSet());
        Library.Places places = library.places(campaignIds, systemIds);
        Map<UUID, Belonging> found = new java.util.HashMap<>();
        for (MaterialRow row : rows) {
            List<UUID> attached = systemsOf.getOrDefault(row.id(), List.of());
            Library.Campaign campaign = row.campaignId() == null ? null : places.campaigns().get(row.campaignId());
            List<Place> systems = attached.stream().map(places.systems()::get).filter(java.util.Objects::nonNull)
                    .map(system -> new Place(system.id(), system.name())).toList();
            boolean somewhere = row.campaignId() != null || !attached.isEmpty();
            if (!somewhere || campaign != null || !systems.isEmpty()) {
                found.put(row.id(), new Belonging(campaign == null ? null : new CampaignPlace(campaign.id(),
                        campaign.name(), new Place(campaign.system().id(), campaign.system().name())), systems));
            }
        }
        return found;
    }

    /** A version's image set while it uploads (Story 1.21); null for any other version. */
    private ImageSet imageSet(VersionRow version, List<UploadRow> members) {
        if (members == null || members.isEmpty() || !Uploads.UPLOADING.equals(version.state())) {
            return null;
        }
        return new ImageSet(version.id(), members.stream().map(member -> new SetImage(member.position(),
                member.id(), UploadRow.COMPLETE.equals(member.state()) || member.name() == null ? null
                : vault.decryptText(Uploads.memberName(member.id(), member.ownerId()), member.name()),
                member.state(), member.offset(), member.length(), member.expiresAt(), member.failureCode())).toList());
    }

    /**
     * The GM's actions a version allows now (Story 1.20), in {@link #ACTIONS} order: {@value #ACCEPT} while it needs
     * review, {@value #REPROCESS} while it needs review with an unreadable page, {@value #RETRY} while it is failed and
     * would be retried ({@code retryable}: {@link IngestionSteps#retryCheck}), and {@value #DISCARD}
     * while it needs review or is failed; all of them on the material's current version. {@value #REPROCESS} is in
     * place while the version needs review ({@link IngestionSteps#reprocess}); from Story 3.4 it is also offered while
     * the version is {@code ready}, and then reads a new version of the material from the ready one's cleaned original
     * ({@link IngestionSteps#reprocessAccepted}): a {@code ready} version is never reprocessed nor discarded in place
     * (AD-15).
     */
    static List<String> actions(String state, int unreadable, boolean retryable) {
        if (IngestionSteps.NEEDS_REVIEW.equals(state)) {
            return unreadable > 0 ? List.of(ACCEPT, REPROCESS, DISCARD) : List.of(ACCEPT, DISCARD);
        }
        if (READY.equals(state)) {
            return List.of(REPROCESS);
        }
        if (FAILED.equals(state)) {
            return retryable ? List.of(RETRY, DISCARD) : List.of(DISCARD);
        }
        return List.of();
    }

    private static Map<UUID, List<PageRangeRow>> byVersion(List<PageRangeRow> ranges) {
        return ranges.stream().collect(Collectors.groupingBy(PageRangeRow::versionId, Collectors.collectingAndThen(
                Collectors.toList(), found -> found.stream().sorted(Comparator.comparingInt(PageRangeRow::firstPage))
                        .toList())));
    }

    /**
     * A version's pages from its layer and outcome ranges, each list by first page with no page twice: the pages of
     * each outcome, and for each layer its pages and those of them that any outcome covers.
     */
    static Pages pages(int total, List<PageRangeRow> layers, List<PageRangeRow> outcomes) {
        return pages(total, layers, outcomes, List.of());
    }

    /** {@link #pages(int, List, List)}, with the version's steps whose jobs are offered or running. */
    static Pages pages(int total, List<PageRangeRow> layers, List<PageRangeRow> outcomes, List<StepRow> current) {
        List<PageRangeRow> text = valued(layers, PageRangeRow.TEXT);
        List<PageRangeRow> image = valued(layers, PageRangeRow.IMAGE);
        return new Pages(sum(outcomes), total, new Count(covered(text, outcomes), sum(text)),
                new Count(covered(image, outcomes), sum(image)), sum(valued(outcomes, PageRangeRow.READ_DIRECTLY)),
                sum(valued(outcomes, PageRangeRow.READ_BY_OCR)), sum(valued(outcomes, PageRangeRow.UNREADABLE)),
                reading(layers, current));
    }

    /**
     * The one layer of every page of the steps in progress: null when there is none, when one has no pages (clean),
     * when a page has no layer yet (triage), or when their layers differ.
     */
    static String reading(List<PageRangeRow> layers, List<StepRow> current) {
        if (current.isEmpty()) {
            return null;
        }
        Set<String> found = new HashSet<>();
        for (StepRow step : current) {
            if (step.firstPage() == null || step.lastPage() == null) {
                return null;
            }
            int first = step.firstPage();
            int last = step.lastPage();
            int covering = 0;
            for (PageRangeRow layer : layers) {
                int from = Math.max(first, layer.firstPage());
                int to = Math.min(last, layer.lastPage());
                if (from <= to) {
                    covering += to - from + 1;
                    found.add(layer.value());
                }
            }
            if (covering < last - first + 1) {
                return null;
            }
        }
        return found.size() == 1 ? found.iterator().next() : null;
    }

    private static List<PageRangeRow> valued(List<PageRangeRow> ranges, String value) {
        return ranges.stream().filter(range -> value.equals(range.value())).toList();
    }

    private static int sum(List<PageRangeRow> ranges) {
        return ranges.stream().mapToInt(PageRangeRow::pages).sum();
    }

    /** The pages of {@code ranges} that {@code covering} also holds; both by first page, neither with a page twice. */
    private static int covered(List<PageRangeRow> ranges, List<PageRangeRow> covering) {
        int pages = 0;
        int start = 0;
        for (PageRangeRow range : ranges) {
            while (start < covering.size() && covering.get(start).lastPage() < range.firstPage()) {
                start++;
            }
            for (int index = start; index < covering.size() && covering.get(index).firstPage() <= range.lastPage();
                 index++) {
                PageRangeRow other = covering.get(index);
                pages += Math.min(range.lastPage(), other.lastPage()) - Math.max(range.firstPage(), other.firstPage())
                        + 1;
            }
        }
        return pages;
    }

    /** One read-only transaction for the reads of one answer. */
    private <T> T reading(Supplier<T> read) {
        OwnerContext.require();
        TransactionTemplate template = new TransactionTemplate(transactions.getObject());
        template.setReadOnly(true);
        return template.execute(status -> read.get());
    }
}
