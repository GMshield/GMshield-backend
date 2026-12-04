package io.github.gmshield.materials.service;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.modulith.NamedInterface;

/**
 * The records a version's ingestion extracts (Story 4.2), as this module hands them over: the {@code knowledge} module
 * implements it, because {@code knowledge} depends on {@code materials} and never the reverse. Every call acts for the
 * owner of the work ({@code OwnerContext}) and joins the caller's transaction, which must exist; another owner's
 * version has no records. A record's name and fields are encrypted where they are stored.
 *
 * <p>Whatever replaces or removes a version's passages removes its records first ({@link #removeVersion}), in the same
 * transaction: a record links to the passages it was read from.
 *
 * <p>Story 4.3 part B: a campaign's search reads records through {@link #located}, {@link #named} and {@link #names},
 * for the {@code scope} module, which checks them against the campaign's scope. Whether a version is {@code ready} and
 * allowed is the caller's check, never this port's. Story 4.3 part C: an answer reads the name and fields of the
 * records it was handed or cited through {@link #read}, once the {@code scope} module has checked their ids.
 *
 * <p>Story 4.5: a record's limits ({@link #MAX_NAME}, {@link #MAX_FIELDS}, {@link #MAX_FIELD_NAME} and
 * {@link #MAX_FIELD_VALUE}, in code points) hold for an extraction's report and for the GM's correction alike; and a
 * version that reprocessing created takes over, at its acceptance, the corrections of the version it replaces
 * ({@link #carryCorrections}).
 *
 * <p>Story 4.5 part B: a record the GM deleted stays as a tombstone, and no read here answers it, except
 * {@link #located(Collection, Reach)} and {@link #read(Collection, Reach)} with {@link Reach#ALL} (an answer's read of
 * the records its search found, whose index may still hold the point) and {@link #deleted}. The index inputs
 * ({@link #firstPages}, {@link #readRange}) never take one, so its point is never written again;
 * {@link #pointsRemoved} records that its point is gone; and {@link #carryCorrections} carries tombstones over too.
 */
@NamedInterface("service")
public interface ExtractedRecords {

    /** Which records a read by id answers (Story 4.5 part B). */
    @NamedInterface("service")
    enum Reach {
        /** Live records only: never one the GM deleted. */
        LIVE,
        /** Every record, deleted ones too, whatever their index point (an answer's read of what its search found). */
        ALL
    }

    /** A record's name: non-blank, at most this many code points. */
    int MAX_NAME = 200;
    /** A record's fields: at most this many. */
    int MAX_FIELDS = 64;
    /** A field's name: non-blank, at most this many code points. */
    int MAX_FIELD_NAME = 200;
    /** A field's value: non-blank, at most this many code points. */
    int MAX_FIELD_VALUE = 8_000;

    /** A record's field: a name and a value, both non-blank. {@code toString} names neither. */
    @NamedInterface("service")
    record Field(String name, String value) {
        @Override
        public String toString() {
            return "Field";
        }
    }

    /**
     * One extracted record: its core type's key ({@code rule}, {@code spell} or {@code item}), its name, its fields in
     * order, the ids of the passages it was read from (at least one, each a passage of the version), and the lowest page
     * of those passages. {@code toString} names no content.
     */
    @NamedInterface("service")
    record Extracted(String type, String name, List<Field> fields, List<UUID> passageIds, int firstPage) {
        @Override
        public String toString() {
            return "Extracted[type=" + type + ", fields=" + fields.size() + ", passages=" + passageIds.size()
                    + ", firstPage=" + firstPage + "]";
        }
    }

    /**
     * One stored record as the index reads it (Story 4.2 part B): its id, its core type's key, its first page, its name
     * and its fields in order, decrypted. {@code toString} names no content.
     */
    @NamedInterface("service")
    record Stored(UUID id, String type, int firstPage, String name, List<Field> fields) {
        @Override
        public String toString() {
            return "Stored[id=" + id + ", type=" + type + ", firstPage=" + firstPage + ", fields=" + fields.size() + "]";
        }
    }

    /**
     * The version's records whose first page is within {@code firstPage} to {@code lastPage} become {@code records}, in
     * that order (a records step's report, Story 4.2: the same step reported again replaces its records, never adds to
     * them). Answers how many records went.
     */
    int replaceRange(UUID versionId, int firstPage, int lastPage, List<Extracted> records);

    /** Removes every record of the version, with its links to passages; safe to repeat. Answers how many went. */
    int removeVersion(UUID versionId);

    /** How many records each of these versions' records has by core type key; a type with none is left out. */
    Map<String, Long> countsByType(Collection<UUID> versionIds);

    /** A live record as a list shows it (Story 10.4: the sample library's records): its id, version, type, page, name. */
    @NamedInterface("service")
    record Listed(UUID id, UUID versionId, String type, int firstPage, String name) {
        @Override
        public String toString() {
            return "Listed[id=" + id + ", versionId=" + versionId + ", type=" + type + ", firstPage=" + firstPage + "]";
        }
    }

    /**
     * Every live record of the owner's versions with these ids whose type key is {@code type} (Story 10.4), its name
     * decrypted, in no particular order (the caller sorts them by name).
     */
    List<Listed> ofType(Collection<UUID> versionIds, String type);

    /**
     * The first page of each of the version's records, one entry per record, by first page then ordinal (how the index
     * cuts its records runs, Story 4.2 part B); empty for a version with none.
     */
    List<Integer> firstPages(UUID versionId);

    /**
     * The version's records whose first page is within {@code firstPage} to {@code lastPage}, decrypted, in the order of
     * {@link #firstPages} (one records run's input, Story 4.2 part B). Only the index job's input reads them.
     */
    List<Stored> readRange(UUID versionId, int firstPage, int lastPage);

    /**
     * Where a stored record stands (Story 4.3 part B): its id, its version, its core type's key, its first page and the
     * ids of every passage it links to, in order. {@code toString} names ids and numbers only.
     */
    @NamedInterface("service")
    record Located(UUID id, UUID versionId, String type, int firstPage, List<UUID> passageIds) {
        public Located {
            passageIds = List.copyOf(passageIds);
        }

        @Override
        public String toString() {
            return "Located[id=" + id + ", versionId=" + versionId + ", type=" + type + ", firstPage=" + firstPage
                    + ", passages=" + passageIds.size() + "]";
        }
    }

    /**
     * The live records with these ids, in the order given, each once; an id that is not one of the owner's live records
     * is left out. Nothing is decrypted.
     */
    default List<Located> located(Collection<UUID> ids) {
        return located(ids, Reach.LIVE);
    }

    /** As {@link #located(Collection)}, the records {@code reach} takes (Story 4.5 part B). */
    List<Located> located(Collection<UUID> ids, Reach reach);

    /**
     * The ids among these of the owner's records the GM deleted (Story 4.5 part B), whatever their point; nothing is
     * decrypted.
     */
    Set<UUID> deleted(Collection<UUID> ids);

    /**
     * The records of these versions whose name equals {@code name} once both are in their unique form (trimmed, NFC,
     * lower case in the root locale: {@code library.service.Library#uniqueForm}), found by an equality on the name's
     * keyed fingerprint, never by a text search; by id. A record stored before V37 has no fingerprint and never
     * matches. Nothing is decrypted.
     */
    List<Located> named(Collection<UUID> versionIds, String name);

    /**
     * The decrypted names of the owner's live records with these ids; an unknown id, another owner's or a deleted one is
     * left out.
     */
    Map<UUID, String> names(Collection<UUID> ids);

    /**
     * One stored record as an answer reads it (Story 4.3 part C): its id, its version, its core type's key, its first
     * page, its name and its fields in order, decrypted. {@code toString} names no content.
     */
    @NamedInterface("service")
    record Content(UUID id, UUID versionId, String type, int firstPage, String name, List<Field> fields) {
        public Content {
            fields = List.copyOf(fields);
        }

        @Override
        public String toString() {
            return "Content[id=" + id + ", versionId=" + versionId + ", type=" + type + ", firstPage=" + firstPage
                    + ", fields=" + fields.size() + "]";
        }
    }

    /**
     * The live records with these ids, decrypted, in the order given, each once; an id that is not one of the owner's
     * live records is left out. The caller checks the ids against what it may read before it calls this.
     */
    default List<Content> read(Collection<UUID> ids) {
        return read(ids, Reach.LIVE);
    }

    /** As {@link #read(Collection)}, the records {@code reach} takes (Story 4.5 part B). */
    List<Content> read(Collection<UUID> ids, Reach reach);

    /**
     * The index points of the owner's deleted records with these ids are removed (Story 4.5 part B, an
     * {@code index.record_removal} job's completion). A live record, one already
     * marked or an unknown id is left as it is. Answers how many were marked.
     */
    int pointsRemoved(Collection<UUID> ids);

    /**
     * Where a corrected record's passages land in a new version (Story 4.5): the new version's passages that stand where
     * the record's did, in order, and the lowest page among them. {@code toString} names numbers only.
     */
    @NamedInterface("service")
    record Remapped(List<UUID> passageIds, int firstPage) {
        public Remapped {
            passageIds = List.copyOf(passageIds);
        }

        @Override
        public String toString() {
            return "Remapped[passages=" + passageIds.size() + ", firstPage=" + firstPage + "]";
        }
    }

    /**
     * What a carry-over did (Story 4.5): the corrections that matched a new record, those copied into the new version,
     * and those dropped because none of their pages has a passage in it; from part B, the new records deleted because a
     * deleted record matched them ({@code deleted}), and the deleted records that matched none, copied in as tombstones
     * ({@code tombstoned}); from Story 5.5 part A, the overrides moved to a matching new record ({@code overrides}); from
     * part B, the relations moved so ({@code related}).
     */
    @NamedInterface("service")
    record Carried(int matched, int copied, int dropped, int deleted, int tombstoned, int overrides, int related) {

        /** A carry-over that moved no override and no relation. */
        public Carried(int matched, int copied, int dropped, int deleted, int tombstoned) {
            this(matched, copied, dropped, deleted, tombstoned, 0, 0);
        }
    }

    /**
     * Carries every correction of the version {@code fromVersionId} over to the version {@code toVersionId}, which
     * reprocessing made from it and which is being accepted (Story 4.5), in the caller's transaction. A record of the
     * new version matches a correction when its (type key, name fingerprint) equals the correction's extracted key, or,
     * when none does, its corrected key; of several, the one whose first page is nearest the correction's wins, then
     * the lowest ordinal, and a record takes at most one correction. A matched record takes the corrected type, name
     * and fields (and the correction's time and extracted key) and keeps its own references. A correction that matches
     * none is copied into the new version as a new record with its corrected values, its passages those {@code remap}
     * finds for its old passages (empty: the correction is dropped and counted). From Story 4.5 part B the version's
     * deleted records are carried over the same way, after the corrections, among the new records no correction took: a
     * deleted record matches by its extracted key first (its own key when it was never corrected), then by its own key,
     * and the matched new record is deleted too, its point counted as removed (it was never indexed); one that matches
     * none is copied in as a tombstone with its keys and no passage, so a later reprocess still finds it. From Story 5.5
     * part A the overrides of the version's live records then move to the new record each matches by its (type key,
     * name fingerprint), as a correction's does; one with no match stays on the old record and goes with it; from part
     * B the relations move the same way. Answers the counts.
     */
    Carried carryCorrections(UUID fromVersionId, UUID toVersionId,
                             Function<List<UUID>, Optional<Remapped>> remap);
}
