package io.github.gmshield.artifacts.service;

import io.github.gmshield.artifacts.data.ArtifactReferenceRow;
import io.github.gmshield.artifacts.data.ArtifactReferenceStore;
import io.github.gmshield.artifacts.data.ArtifactShareRow;
import io.github.gmshield.artifacts.data.ArtifactShareStore;
import io.github.gmshield.artifacts.data.ArtifactSystemScopeRow;
import io.github.gmshield.artifacts.data.ArtifactSystemScopeStore;
import io.github.gmshield.artifacts.data.ArtifactVersionRow;
import io.github.gmshield.artifacts.data.ArtifactVersionStore;
import io.github.gmshield.artifacts.data.VersionTaken;
import io.github.gmshield.conversations.service.Conversations;
import io.github.gmshield.conversations.service.BalanceChecks;
import io.github.gmshield.conversations.service.RuleChecks;
import io.github.gmshield.conversations.service.TurnReference;
import io.github.gmshield.knowledge.service.ArtifactRecords;
import io.github.gmshield.knowledge.service.CoreRecordTypes;
import io.github.gmshield.knowledge.service.RecordRelations;
import io.github.gmshield.library.service.Library;
import io.github.gmshield.library.service.Shields;
import io.github.gmshield.library.service.SystemDeletion;
import io.github.gmshield.scope.service.Scopes;
import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.shared.service.ApiProblem;
import io.github.gmshield.shared.service.OwnerContext;
import io.github.gmshield.vault.service.Binding;
import io.github.gmshield.vault.service.Vault;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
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
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;

/**
 * A campaign's artifacts (Story 5.1 part A), for the owner of the work ({@link OwnerContext}): the GM writes one by hand,
 * lists a campaign's and opens one. Every call names the campaign, which must be the owner's and readable
 * ({@link Library#campaign}: an archived campaign too, a campaign being deleted or of a system being deleted not); an
 * artifact of another campaign, another owner's and an unknown id are not found, exactly like an unknown campaign.
 *
 * <ul>
 *   <li>{@link #create}: in one transaction, the artifact's identity ({@link ArtifactRecords#create}: a {@code record}
 *       row of the campaign, its type a key of the campaign's system) and its version 1 (the name, fields and content,
 *       each encrypted bound to the entity {@value #ENTITY}, its field, the artifact's id and the owner). The name and
 *       fields keep a record's limits ({@link ArtifactRecords#checked}); the content is optional, at most
 *       {@value #MAX_CONTENT} code points after trimming, and a blank one is none. A value outside its limits is
 *       {@code request.invalid} (400) naming its field, and nothing is stored. A character sheet stores what was
 *       written: nothing is calculated. From Story 5.1 part B the same transaction creates the version's index job
 *       ({@link ArtifactIndexing#start}): a rollback leaves neither.</li>
 *   <li>{@link #list}: the campaign's artifacts newest first (by id, a UUIDv7), of one type key or all, a page at a time
 *       (after a cursor, or at an offset), with the total and the type keys in use with their counts.</li>
 *   <li>{@link #get}: one artifact with its newest version, or (Story 5.2) with one of its versions by number, as a
 *       reference that cited it opens it.</li>
 *   <li>{@link #update} (Story 5.2): the GM's edit of the name, type, fields and content, with the limits and the type
 *       check of {@link #create}. It names the newest version the GM saw; it stores the next number, gives the identity
 *       the new version's type ({@link ArtifactRecords#retype}) and creates the new version's index job, all in one
 *       transaction, and every earlier version is kept. A version that is not the newest, or a number another write took
 *       first, is {@code request.stale_version} (409), and nothing is stored. An edit that changes nothing (the same
 *       type, name, fields and content as the newest version it names) answers that version and stores nothing.</li>
 *   <li>{@link #restore} (Story 5.2): the same write, with the type, name, fields and content of an earlier version; a
 *       version whose type the system no longer has is {@code request.invalid} naming the record type.</li>
 *   <li>{@link #versions} (Story 5.2): the artifact's versions newest first, a page at a time, with the total.</li>
 *   <li>{@link #delete} (Story 5.2 part B): in one transaction, the artifact's unended index jobs are locked (as an
 *       edit takes them), then its newest version, then its identity is marked deleting
 *       ({@link ArtifactRecords#markDeleting}) and its deletion recorded ({@link SystemDeletion#deleteArtifact}, whose
 *       handler cancels those jobs). From the commit every call here answers it as not found; the recorded, resumable
 *       deletion then removes its versions, index rows and identity, and its points through one removal job.</li>
 *   <li>{@link #saveDraft} (Story 5.4 part A): the GM's "Salvar" on a draft's save confirmation. In one transaction:
 *       the draft read ({@link Conversations#saveable}: the owner's offered draft, else {@code request.not_found},
 *       {@code conversation.turn_not_saveable} or {@code conversation.turn_saved}), the artifact created in the
 *       conversation's campaign as {@link #create} does (its limits and refusals, with no fields; the content is the
 *       draft's text unless the GM sent another), recording its conversation, its references copied from the draft's
 *       by value ({@code artifact_reference}, each value sealed again under the artifact, entity {@value #REFERENCE}),
 *       and the turn marked saved ({@link Conversations#markSaved}: a second save is {@code conversation.turn_saved},
 *       and the whole transaction rolls back, the artifact and its index job included).</li>
 * </ul>
 *
 * <p>Story 5.5 part A: {@link #override} marks the artifact as overriding one record of the system tier of its
 * campaign's scope, or points its mark to another, and {@link #removeOverride} drops the mark (safe to repeat), each in
 * one transaction through {@link RecordRelations}, which refuses a record that is no target
 * ({@code artifact.override_target}, 400) or that another live artifact of the campaign overrides
 * ({@code artifact.override_taken}, 409). {@link #targets} lists the records it can override. Every artifact read
 * carries its mark ({@link Artifact#overrides}, null for none), {@code removed} when it has no effect. The mark is not
 * versioned: an edit or a restore keeps it.
 *
 * <p>Story 5.5 part B: {@link #relate} relates the artifact to a record of any tier of its campaign's scope or to
 * another artifact of the campaign, and {@link #unrelate} removes a relation from either side (safe to repeat), each in
 * one transaction through {@link RecordRelations}, which refuses a record that is no target
 * ({@code artifact.relation_target}, 400) and a 51st relation ({@code artifact.relations_full}, 409).
 * {@link #relationTargets} lists the records it can be related to. Every artifact read carries its relations
 * ({@link Artifact#related}), from both sides; like the mark, they are not versioned.
 *
 * <p>Story 5.6 part A: {@link #share} sets the whole set of the owner's other campaigns of the artifact's system it is
 * shared with ({@code artifact_share}, one row per campaign; an empty set unshares it from all), in one transaction,
 * behind the lock an edit takes on its newest version; a campaign that is no target (its own, another system's, another
 * owner's, one being deleted, unknown) is {@code artifact.share_target} (400), and nothing is stored. It stays one
 * artifact: nothing is copied and no index job is created. Every own-campaign read carries {@link Artifact#sharedWith},
 * the readable campaigns it is shared with, by name. {@link #get} also answers a live artifact shared into the path
 * campaign, whose own campaign is readable: read-only, with {@link Artifact#sharedFrom} naming its own campaign, and
 * with no mark, no relation and no conversation, since those belong to its own campaign; every other call here answers
 * it as not found in that campaign.
 *
 * <p>Story 5.6 part B: {@link #list} also lists, whatever the campaign's tiers, the live artifacts shared into it whose
 * own campaign is readable, in the same list newest first, counted in its total and its types, each with
 * {@link Summary#sharedFrom} naming its own campaign. The read stays {@link #get}'s read-only one.
 *
 * <p>From Story 5.4 part A every artifact read carries its conversation (null for one written by hand; from part B
 * null too unless that conversation is {@code ready}, {@link Conversations#ready}, so a deleting one is never named)
 * and its references, by number, each marked {@code removed} when read as an answer's are
 * ({@link Scopes#removedVersions} for a passage's or a record's, {@link Scopes#removedArtifacts} in its campaign for an
 * artifact's). An edit or a restore keeps them: they belong to the artifact, not to a version.
 *
 * <p>Story 6.2 part A: a note can be held by one Shield of its campaign. {@link #createNote} writes it as {@link #create}
 * does (type {@code note}, no fields, version 1 and its index job, in one transaction) once the Shield is found as one of
 * the campaign's ({@link Shields#shield}: another campaign's, another owner's or an unknown one is not found, like an
 * unknown campaign), and {@link #notes} lists the Shield's live notes newest first. Every read of the note answers its
 * {@link Artifact#shieldId} (null in a read from a campaign it is shared into), and it stays the campaign's artifact
 * everywhere else (its list, sharing, relations, export, the campaign tier). An edit or a restore that would give it
 * another type is {@code request.note_type_fixed} (409), and nothing is stored.
 *
 * <p>Story 6.2 part B: {@link #move} moves a held note to another live Shield of its campaign, with no new version and
 * no index job. Both it and {@link #createNote} find the Shield under its campaign's row lock
 * ({@link Shields#lockedShield}), which a Shield's deletion takes too, so a note never lands in a Shield being deleted.
 *
 * <p>Story 7.2: {@link #items} answers the campaign's item encyclopedia ({@link RecordRelations#items}: the item records
 * of its resolved scope with their tier, and its item artifacts as answers see them, an overriding one in its record's
 * place), each artifact shared in naming its own campaign, from the same read.
 *
 * <p>Contract 1.99.0: an artifact's scope is its campaign, as it always was, or its campaign's whole game system
 * ({@link Artifact#systemWide}, {@code artifact_system_scope}). {@link #setSystemWide} changes it, behind the lock a
 * sharing takes, with no new version and no index job, and a new artifact or a saved draft can be given it at once
 * ({@link AtSave#systemWide}). A system-wide artifact is read in every other readable campaign of its system, those
 * created later included, exactly as if it were shared with each: whatever is said here of an artifact shared into a
 * campaign holds for it. The shares ({@link Artifact#sharedWith}) are another thing and are kept: back in its campaign's
 * scope, the artifact is shared with the campaigns the GM had named.
 *
 * Names, fields and content leave only in these answers; logs carry ids and counts only.
 */
@Service
public class Artifacts {

    /** The entity the vault binds a version's values to. */
    static final String ENTITY = "record_version";
    /** The entity the vault binds a saved draft's copied references to (Story 5.4 part A). */
    static final String REFERENCE = "artifact_reference";
    static final String FIELD_MATERIAL_NAME = "material_name";
    static final String FIELD_SECTION_PATH = "section_path";
    static final String FIELD_RECORD_NAME = "record_name";
    static final String FIELD_RECORD_FIELDS = "record_fields";
    static final String FIELD_NAME = "name";
    static final String FIELD_FIELDS = "fields";
    static final String FIELD_CONTENT = "content";
    /** The problem's {@code field} for the content. */
    public static final String CONTENT = "content";
    /** An artifact's content: at most this many code points after trimming. */
    public static final int MAX_CONTENT = 20_000;
    public static final int DEFAULT_LIMIT = 20;
    public static final int MAX_LIMIT = 50;
    public static final int MAX_OFFSET = 100_000;
    private static final int FIRST_VERSION = 1;
    /** An edit or a restore names a version the artifact has left (Story 5.2): someone changed it elsewhere. */
    public static final ApiProblem STALE_VERSION =
            ApiProblem.of(409, ApiProblem.CATEGORY_REQUEST, "stale_version", "Stale version");
    /**
     * An edit or a restore that would give a note a Shield holds another type (Story 6.2 part A): a held note stays a
     * note.
     */
    public static final ApiProblem NOTE_TYPE_FIXED = ApiProblem.of(409, ApiProblem.CATEGORY_REQUEST, "note_type_fixed",
            "A note in a Shield stays a note");
    /**
     * A campaign that is no target of the artifact's sharing (Story 5.6 part A): not one of the owner's other readable
     * campaigns of its system.
     */
    public static final ApiProblem SHARE_TARGET = ApiProblem.of(400, "artifact", "share_target",
            "Not a campaign this artifact can be shared with");
    /** The most campaigns one sharing names (Story 5.6 part A); more is {@code request.invalid}. */
    public static final int MAX_SHARES = 200;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Logger log = LoggerFactory.getLogger(Artifacts.class);

    private final ArtifactRecords records;
    private final RecordRelations relations;
    private final ArtifactVersionStore versions;
    private final ArtifactReferenceStore references;
    private final ArtifactShareStore shares;
    private final ArtifactSystemScopeStore systemScopes;
    private final ArtifactSources sources;
    private final Library library;
    private final Shields shields;
    private final Vault vault;
    private final ArtifactIndexing indexing;
    private final Scopes scopes;
    private final ObjectProvider<Conversations> conversations;
    private final ObjectProvider<RuleChecks> ruleChecks;
    private final ObjectProvider<BalanceChecks> balanceChecks;
    private final ObjectProvider<SystemDeletion> deletions;
    private final ObjectProvider<PlatformTransactionManager> transactions;
    private final Clock clock;

    Artifacts(ArtifactRecords records, RecordRelations relations, ArtifactVersionStore versions,
              ArtifactReferenceStore references, ArtifactShareStore shares, ArtifactSystemScopeStore systemScopes,
              ArtifactSources sources, Library library, Shields shields, Vault vault, ArtifactIndexing indexing,
              Scopes scopes, ObjectProvider<Conversations> conversations, ObjectProvider<RuleChecks> ruleChecks,
              ObjectProvider<BalanceChecks> balanceChecks, ObjectProvider<SystemDeletion> deletions,
              ObjectProvider<PlatformTransactionManager> transactions, ObjectProvider<Clock> clock) {
        this.records = records;
        this.relations = relations;
        this.versions = versions;
        this.references = references;
        this.shares = shares;
        this.systemScopes = systemScopes;
        this.sources = sources;
        this.library = library;
        this.shields = shields;
        this.vault = vault;
        this.indexing = indexing;
        this.scopes = scopes;
        this.conversations = conversations;
        this.ruleChecks = ruleChecks;
        this.balanceChecks = balanceChecks;
        this.deletions = deletions;
        this.transactions = transactions;
        this.clock = clock.getIfAvailable(Clock::systemUTC);
    }

    /** A field of an artifact, in order. {@code toString} names neither part. */
    public record Field(String name, String value) {
        @Override
        public String toString() {
            return "Field";
        }
    }

    /**
     * What the GM wrote: the record type's key, the name, the fields in order and the content (null for none).
     * {@code toString} names the type and the count only.
     */
    public record Written(String recordType, String name, List<Field> fields, String content) {
        public Written {
            fields = fields == null ? List.of() : List.copyOf(fields);
        }

        @Override
        public String toString() {
            return "Written[recordType=" + recordType + ", fields=" + fields.size() + "]";
        }
    }

    /**
     * One artifact with one of its versions, the newest unless an earlier one was asked for: its id, its campaign, the
     * version's type key, name, fields and content (null for none), the version's number, the number of the artifact's
     * newest version (Story 5.2; the same as {@code version} unless an earlier one is read), when the artifact was
     * written, (Story 5.4 part A) the conversation it was saved from (null for none) and its references by number
     * (empty for an artifact written by hand), (Story 5.5 part A) the record it overrides (null for none) and (part B)
     * the records it is related to, oldest first (empty for none), and (Story 5.6 part A) the campaigns it is shared
     * with, by name (empty for none, and in a read from a campaign it is shared into) and, in such a read, the campaign
     * it is shared from (null otherwise), and (Story 7.5 part A) its newest rule check ({@link RuleChecks#latest}; null
     * for none, and in a read from a campaign it is shared into), and (Story 7.6 part A) its newest balance check
     * ({@link BalanceChecks#latest}; null for none, for a type it is not offered for, and in such a read), and (contract
     * 1.99.0) whether its scope is its whole system, its own in such a read too.
     * {@code toString} names ids and counts only.
     */
    public record Artifact(UUID id, UUID campaignId, String recordType, String name, List<Field> fields,
                           String content, int version, int currentVersion, Instant createdAt, UUID conversationId,
                           List<TurnReference> references, Overridden overrides, List<RecordRelations.Related> related,
                           List<SharedWith> sharedWith, SharedFrom sharedFrom, UUID shieldId,
                           RuleChecks.Check ruleCheck, BalanceChecks.Check balanceCheck, boolean systemWide) {
        public Artifact {
            fields = List.copyOf(fields);
            references = List.copyOf(references);
            related = List.copyOf(related);
            sharedWith = List.copyOf(sharedWith);
        }

        /**
         * An artifact that overrides nothing, is related to nothing, is shared with no campaign and is its campaign's
         * only, held by the Shield {@code shieldId} (Story 6.2 part A; null for none).
         */
        public Artifact(UUID id, UUID campaignId, String recordType, String name, List<Field> fields, String content,
                        int version, int currentVersion, Instant createdAt, UUID conversationId,
                        List<TurnReference> references, UUID shieldId) {
            this(id, campaignId, recordType, name, fields, content, version, currentVersion, createdAt, conversationId,
                    references, null, List.of(), List.of(), null, shieldId, null, null, false);
        }

        /** This artifact with no conversation (Story 5.4 part B: the one it was saved from is not ready). */
        Artifact unlinked() {
            return new Artifact(id, campaignId, recordType, name, fields, content, version, currentVersion, createdAt,
                    null, references, overrides, related, sharedWith, sharedFrom, shieldId, ruleCheck, balanceCheck,
                    systemWide);
        }

        /** This artifact with its references (Story 5.4 part A). */
        Artifact withReferences(List<TurnReference> found) {
            return new Artifact(id, campaignId, recordType, name, fields, content, version, currentVersion, createdAt,
                    conversationId, found, overrides, related, sharedWith, sharedFrom, shieldId, ruleCheck, balanceCheck,
                    systemWide);
        }

        /** This artifact with the record it overrides (Story 5.5 part A; null for none). */
        Artifact withOverride(Overridden mark) {
            return new Artifact(id, campaignId, recordType, name, fields, content, version, currentVersion, createdAt,
                    conversationId, references, mark, related, sharedWith, sharedFrom, shieldId, ruleCheck, balanceCheck,
                    systemWide);
        }

        /** This artifact with the records it is related to (Story 5.5 part B). */
        Artifact withRelated(List<RecordRelations.Related> found) {
            return new Artifact(id, campaignId, recordType, name, fields, content, version, currentVersion, createdAt,
                    conversationId, references, overrides, found, sharedWith, sharedFrom, shieldId, ruleCheck, balanceCheck,
                    systemWide);
        }

        /** This artifact with the campaigns it is shared with (Story 5.6 part A). */
        Artifact withSharedWith(List<SharedWith> found) {
            return new Artifact(id, campaignId, recordType, name, fields, content, version, currentVersion, createdAt,
                    conversationId, references, overrides, related, found, sharedFrom, shieldId, ruleCheck, balanceCheck,
                    systemWide);
        }

        /** This artifact with its newest rule check (Story 7.5 part A; null for none). */
        Artifact withRuleCheck(RuleChecks.Check check) {
            return new Artifact(id, campaignId, recordType, name, fields, content, version, currentVersion, createdAt,
                    conversationId, references, overrides, related, sharedWith, sharedFrom, shieldId, check,
                    balanceCheck, systemWide);
        }

        /** This artifact with its newest balance check (Story 7.6 part A; null for none). */
        Artifact withBalanceCheck(BalanceChecks.Check check) {
            return new Artifact(id, campaignId, recordType, name, fields, content, version, currentVersion, createdAt,
                    conversationId, references, overrides, related, sharedWith, sharedFrom, shieldId, ruleCheck,
                    check, systemWide);
        }

        /** This artifact with its scope (contract 1.99.0): its whole system, or its campaign only. */
        Artifact withSystemWide(boolean wide) {
            return new Artifact(id, campaignId, recordType, name, fields, content, version, currentVersion, createdAt,
                    conversationId, references, overrides, related, sharedWith, sharedFrom, shieldId, ruleCheck,
                    balanceCheck, wide);
        }

        /**
         * This artifact as a campaign it is shared into reads it (Story 5.6 part A): shared from {@code from}, with no
         * conversation, no mark, no relation and no sharing of its own campaign's, and (Story 6.2 part A) no Shield,
         * which is its own campaign's too. Its scope (contract 1.99.0) stays the artifact's own.
         */
        Artifact sharedFrom(SharedFrom from) {
            return new Artifact(id, campaignId, recordType, name, fields, content, version, currentVersion, createdAt,
                    null, references, null, List.of(), List.of(), Objects.requireNonNull(from, "from"), null, null,
                    null, systemWide);
        }

        @Override
        public String toString() {
            return "Artifact[id=" + id + ", recordType=" + recordType + ", fields=" + fields.size() + ", version="
                    + version + ", currentVersion=" + currentVersion + ", references=" + references.size()
                    + ", related=" + related.size() + ", sharedWith=" + sharedWith.size() + ", shared="
                    + (sharedFrom != null) + ", shieldId=" + shieldId + ", systemWide=" + systemWide + "]";
        }
    }

    /**
     * A campaign an artifact is shared with (Story 5.6 part A): its id, its name and whether it is archived.
     * {@code toString} names the id only.
     */
    public record SharedWith(UUID campaignId, String name, boolean archived) {
        @Override
        public String toString() {
            return "SharedWith[campaignId=" + campaignId + ", archived=" + archived + "]";
        }
    }

    /** The campaign an artifact read elsewhere is shared from, its own (Story 5.6 part A). Names the id only. */
    public record SharedFrom(UUID campaignId, String name) {
        @Override
        public String toString() {
            return "SharedFrom[campaignId=" + campaignId + "]";
        }
    }

    /**
     * The record an artifact overrides (Story 5.5 part A): its id, name and type key, its campaign's system's id, and
     * whether the mark has no effect ({@code removed}: the record is tombstoned, of a superseded version or out of the
     * campaign's scope). {@code toString} names ids only.
     */
    public record Overridden(UUID recordId, String name, String recordType, UUID systemId, boolean removed) {

        static Overridden of(RecordRelations.Mark mark) {
            return new Overridden(mark.recordId(), mark.name(), mark.recordType(), mark.systemId(), mark.removed());
        }

        @Override
        public String toString() {
            return "Overridden[recordId=" + recordId + ", recordType=" + recordType + ", removed=" + removed + "]";
        }
    }

    /**
     * An artifact as a list shows it: its id, type key, name, version and when it was written; from Story 5.6 part B,
     * for an artifact shared into the listed campaign, its own campaign (null for one of the listed campaign's own);
     * from Story 6.2 part A the Shield holding it (null for none, and for one shared into the listed campaign); from
     * contract 1.99.0 whether its scope is its whole system.
     */
    public record Summary(UUID id, String recordType, String name, int version, Instant createdAt,
                          SharedFrom sharedFrom, UUID shieldId, boolean systemWide) {
        @Override
        public String toString() {
            return "Summary[id=" + id + ", recordType=" + recordType + ", shared=" + (sharedFrom != null) + ", shieldId="
                    + shieldId + ", systemWide=" + systemWide + "]";
        }
    }

    /** One version of an artifact as its versions list shows it (Story 5.2): its number, type key, name and time. */
    public record VersionSummary(int number, String recordType, String name, Instant createdAt) {
        @Override
        public String toString() {
            return "VersionSummary[number=" + number + ", recordType=" + recordType + "]";
        }
    }

    /**
     * One page of an artifact's versions, newest first (Story 5.2): its rows, the cursor of the next page (the last
     * number shown; null on the last page) and how many versions the artifact has.
     */
    public record VersionPage(List<VersionSummary> items, Integer nextCursor, long total) {
        public VersionPage {
            items = List.copyOf(items);
        }
    }

    /**
     * One page of a Shield's notes, newest first (Story 6.2 part A): its rows, the cursor of the next page (null on the
     * last) and how many notes the Shield holds.
     */
    public record NotePage(List<Summary> items, UUID nextCursor, long total) {
        public NotePage {
            items = List.copyOf(items);
        }
    }

    /** A type key in use in the campaign's artifacts and how many have it. */
    public record TypeCount(String key, long count) {
    }

    /**
     * One page of a campaign's artifacts: its rows, the cursor of the next page (null on the last), how many the list
     * has in all (of its type when filtered) and the type keys in use in the whole campaign.
     */
    public record Page(List<Summary> items, UUID nextCursor, long total, List<TypeCount> types) {
        public Page {
            items = List.copyOf(items);
            types = List.copyOf(types);
        }
    }

    /**
     * Writes a new artifact of the owner's campaign {@code campaignId}, as the class says; answers it as stored, or empty
     * when the campaign is not the owner's or not readable (nothing is stored then).
     */
    public Optional<Artifact> create(UUID campaignId, Written written) {
        return create(campaignId, written, AtSave.NONE);
    }

    /**
     * {@link #create(UUID, Written)}, with what the save names besides (Story 7.5 part B, {@link AtSave}): the rule
     * check to link, and the record the new artifact overrides, marked in the same transaction (a refused target
     * refuses the whole save, and nothing is stored).
     */
    public Optional<Artifact> create(UUID campaignId, Written written, AtSave atSave) {
        UUID owner = OwnerContext.require();
        Optional<Artifact> created = writing(() -> library.campaign(campaignId)
                .map(campaign -> atSave(created(campaign, written, null, List.of(), owner, null), atSave)));
        log.atInfo().addKeyValue("ownerId", owner).addKeyValue("campaignId", campaignId)
                .addKeyValue("found", created.isPresent())
                .addKeyValue("ruleCheck", atSave.ruleCheckId() != null)
                .addKeyValue("overrides", atSave.overrides() != null)
                .addKeyValue("systemWide", atSave.systemWide())
                .addKeyValue("artifactId", created.map(Artifact::id).orElse(null))
                .addKeyValue("fields", created.map(artifact -> artifact.fields().size()).orElse(0))
                .addKeyValue("content", created.map(artifact -> artifact.content() != null).orElse(false))
                .log("artifacts.created");
        return created;
    }

    /**
     * A new note of the owner's campaign {@code campaignId}, held by its Shield {@code shieldId} (Story 6.2 part A), as
     * the class says: {@code name} and {@code content} as {@link #create} checks them, of the type {@code note}, with no
     * fields. Answers it as stored, or empty when the campaign is not the owner's or not readable, or the Shield is not
     * one of that campaign's (nothing is stored then).
     */
    public Optional<Artifact> createNote(UUID campaignId, UUID shieldId, String name, String content) {
        UUID owner = OwnerContext.require();
        Written written = new Written(ArtifactRecords.NOTE, name, List.of(), content);
        Optional<Artifact> created = writing(() -> library.campaign(campaignId).flatMap(campaign ->
                // Story 6.2 part B: the Shield under its campaign's lock, so a note never lands in a Shield being deleted.
                shields.lockedShield(campaign.id(), shieldId).map(shield -> created(campaign, written, null, List.of(),
                        owner, shield.id()))));
        log.atInfo().addKeyValue("ownerId", owner).addKeyValue("campaignId", campaignId)
                .addKeyValue("shieldId", shieldId).addKeyValue("found", created.isPresent())
                .addKeyValue("artifactId", created.map(Artifact::id).orElse(null))
                .addKeyValue("content", created.map(artifact -> artifact.content() != null).orElse(false))
                .log("artifacts.note_created");
        return created;
    }

    /**
     * A page of the notes the Shield {@code shieldId} of the owner's campaign {@code campaignId} holds (Story 6.2 part
     * A), newest first: after {@code cursor} (a note id of the previous page) or the {@code offset} first skipped (0 to
     * {@value #MAX_OFFSET}), at most {@code limit} (1 to {@value #MAX_LIMIT}). Empty when the campaign is not the
     * owner's or not readable, or the Shield is not one of that campaign's.
     */
    public Optional<NotePage> notes(UUID campaignId, UUID shieldId, UUID cursor, int offset, int limit) {
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new IllegalArgumentException("artifacts.limit_invalid");
        }
        if (offset < 0 || offset > MAX_OFFSET) {
            throw new IllegalArgumentException("artifacts.offset_invalid");
        }
        UUID owner = OwnerContext.require();
        Optional<NotePage> found = reading(() -> library.campaign(campaignId).flatMap(campaign ->
                shields.shield(campaign.id(), shieldId).map(shield -> {
                    // One row past the page tells whether a next page exists.
                    List<ArtifactRecords.Identity> rows = records.notesOf(campaign.id(), shield.id(), cursor, offset,
                            limit + 1);
                    List<ArtifactRecords.Identity> shown = rows.subList(0, Math.min(limit, rows.size()));
                    List<UUID> ids = shown.stream().map(ArtifactRecords.Identity::id).toList();
                    Map<UUID, ArtifactVersionRow> latest = versions.latest(ids);
                    Set<UUID> systemWide = systemScopes.among(ids);
                    List<Summary> items = new ArrayList<>(shown.size());
                    for (ArtifactRecords.Identity identity : shown) {
                        ArtifactVersionRow version = latest.get(identity.id());
                        if (version == null) {
                            throw new IllegalStateException("artifacts.version_missing");
                        }
                        items.add(new Summary(identity.id(), identity.recordType(),
                                vault.decryptText(binding(FIELD_NAME, identity.id(), owner), version.name()),
                                version.number(), identity.createdAt(), null, identity.shieldId(),
                                systemWide.contains(identity.id())));
                    }
                    UUID next = rows.size() > limit ? shown.getLast().id() : null;
                    return new NotePage(items, next, records.noteCount(campaign.id(), shield.id()));
                })));
        log.atInfo().addKeyValue("ownerId", owner).addKeyValue("campaignId", campaignId)
                .addKeyValue("shieldId", shieldId).addKeyValue("offset", offset).addKeyValue("limit", limit)
                .addKeyValue("found", found.isPresent())
                .addKeyValue("shown", found.map(page -> page.items().size()).orElse(0))
                .addKeyValue("total", found.map(NotePage::total).orElse(0L)).log("artifacts.notes_listed");
        return found;
    }

    /**
     * The GM's "Salvar" on the save confirmation of the owner's draft turn {@code turnId} (Story 5.4 part A), as the
     * class says: {@code name} and {@code recordType} as {@link #create} checks them, and {@code content} the draft's
     * text as the GM left it (null: the draft's text as stored). Answers the artifact as stored, or empty when the
     * conversation's campaign is not readable (nothing is stored then).
     */
    public Optional<Artifact> saveDraft(UUID turnId, String name, String recordType, String content) {
        return saveDraft(turnId, name, recordType, content, AtSave.NONE);
    }

    /**
     * {@link #saveDraft(UUID, String, String, String)}, with what the save names besides (Story 7.5 part B), as
     * {@link #create(UUID, Written, AtSave)} says.
     */
    public Optional<Artifact> saveDraft(UUID turnId, String name, String recordType, String content, AtSave atSave) {
        UUID owner = OwnerContext.require();
        Optional<Artifact> saved = writing(() -> {
            Conversations.Saveable saveable = conversations.getObject().saveable(turnId);
            Written written = new Written(recordType, name, List.of(), content == null ? saveable.draft() : content);
            Optional<Artifact> created = library.campaign(saveable.campaignId()).map(campaign -> atSave(
                    created(campaign, written, saveable.conversationId(), saveable.sources(), owner, null), atSave));
            created.ifPresent(artifact -> conversations.getObject().markSaved(saveable, artifact.id()));
            return created;
        });
        log.atInfo().addKeyValue("ownerId", owner).addKeyValue("turnId", turnId)
                .addKeyValue("found", saved.isPresent())
                .addKeyValue("artifactId", saved.map(Artifact::id).orElse(null))
                .addKeyValue("edited", content != null)
                .addKeyValue("ruleCheck", atSave.ruleCheckId() != null)
                .addKeyValue("balanceCheck", atSave.balanceCheckId() != null)
                .addKeyValue("overrides", atSave.overrides() != null)
                .addKeyValue("systemWide", atSave.systemWide())
                .addKeyValue("references", saved.map(artifact -> artifact.references().size()).orElse(0))
                .log("artifacts.draft_saved");
        return saved;
    }

    /**
     * What a save names besides the artifact (Story 7.5 part B): the rule check of its text to link to it
     * ({@code ruleCheckId}; null for none) and whether it overrides a record ({@code override}, then {@code overrides}
     * the record's id, null for a malformed one, which is refused as any other target), and from Story 7.6 part B the
     * balance check of its content to link to it ({@code balanceCheckId}; null for none; a draft's save only), and from
     * contract 1.99.0 whether the artifact's scope is its whole system ({@code systemWide}; false: its campaign only).
     * {@code toString} names ids only.
     */
    public record AtSave(UUID ruleCheckId, boolean override, UUID overrides, UUID balanceCheckId,
                         boolean systemWide) {

        /** A save that names nothing besides. */
        public static final AtSave NONE = new AtSave(null, false, null, null, false);

        /** A save in its campaign's scope. */
        public AtSave(UUID ruleCheckId, boolean override, UUID overrides, UUID balanceCheckId) {
            this(ruleCheckId, override, overrides, balanceCheckId, false);
        }

        /** A save in its campaign's scope that names no balance check (the hand-written form never does). */
        public AtSave(UUID ruleCheckId, boolean override, UUID overrides) {
            this(ruleCheckId, override, overrides, null, false);
        }
    }

    /**
     * {@code created} with what the save names besides (Story 7.5 part B), in the caller's transaction: first its mark
     * ({@link RecordRelations#override}, refused as {@link #override} is, which rolls the whole save back), then, for
     * a rule, its check linked at version 1 ({@link RuleChecks#link}: a check that is not an unlinked one of the owner
     * and of this campaign, made of this rule's own text, is ignored, never refused), and (Story 7.6 part B), for an
     * offered type, its balance check linked the same way ({@link BalanceChecks#link}: it must be of the saved type and
     * text too), and (contract 1.99.0) its system's scope when the save asks for it. Answers the artifact with its mark,
     * its checks and its scope.
     */
    private Artifact atSave(Artifact created, AtSave atSave) {
        Artifact saved = created;
        if (atSave.override()) {
            RecordRelations.Mark mark = relations.override(created.campaignId(), created.id(), atSave.overrides())
                    .orElseThrow(() -> new IllegalStateException("artifacts.created_not_live"));
            saved = saved.withOverride(Overridden.of(mark));
        }
        if (atSave.ruleCheckId() != null && RuleChecks.RULE.equals(created.recordType())) {
            RuleChecks checks = ruleChecks.getObject();
            if (checks.link(atSave.ruleCheckId(), created.campaignId(), created.id(), created.version(),
                    ruleText(created))) {
                saved = saved.withRuleCheck(checks.latest(created.campaignId(), created.id(),
                        saved.overrides() == null ? null : saved.overrides().recordId()).orElse(null));
            }
        }
        if (atSave.balanceCheckId() != null && balanceOffered(created.recordType())) {
            BalanceChecks checks = balanceChecks.getObject();
            if (checks.link(atSave.balanceCheckId(), created.campaignId(), created.id(), created.version(),
                    created.recordType(), ruleText(created))) {
                saved = saved.withBalanceCheck(checks.latest(created.campaignId(), created.id(), created.recordType())
                        .orElse(null));
            }
        }
        if (atSave.systemWide()) {
            systemScopes.insert(new ArtifactSystemScopeRow(created.id(), OwnerContext.require(), created.createdAt()));
            saved = saved.withSystemWide(true);
        }
        return saved;
    }

    /**
     * A new artifact of the owner's readable campaign {@code campaign}, in the caller's transaction, as {@link #create}
     * says: from Story 5.4 part A saved from the conversation {@code conversationId} (null: written by hand) with these
     * references copied, and from Story 6.2 part A held by the campaign's Shield {@code shieldId} (null: none; checked by
     * the caller).
     */
    private Artifact created(Library.Campaign campaign, Written written, UUID conversationId,
                             List<Conversations.SavedSource> sources, UUID owner, UUID shieldId) {
        String recordType = records.checkedType(campaign.system().id(), written.recordType());
        ArtifactRecords.Checked checked = ArtifactRecords.checked(written.name(), written.fields().stream()
                .map(field -> new ArtifactRecords.Field(field.name(), field.value())).toList());
        String content = content(written.content());
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        ArtifactRecords.Identity identity = records.create(campaign.id(), recordType, now, conversationId,
                shieldId);
        List<Field> fields = checked.fields().stream().map(field -> new Field(field.name(), field.value()))
                .toList();
        UUID id = identity.id();
        versions.insert(sealed(id, owner, FIRST_VERSION, recordType, checked.name(), fields, content, now));
        // Story 5.4 part A: the draft's references, by value, sealed again under the artifact.
        references.insert(sources.stream().map(source -> sealedReference(id, owner, source, now)).toList());
        // Story 5.1 part B: its index job, in the same transaction.
        indexing.start(id, FIRST_VERSION, now);
        return new Artifact(id, campaign.id(), recordType, checked.name(), fields, content, FIRST_VERSION,
                FIRST_VERSION, now, conversationId, sources.isEmpty() ? List.of()
                : referencesOf(id, campaign.id(), owner), shieldId);
    }

    /**
     * A page of the owner's campaign {@code campaignId}'s artifacts, as the class says: of the type key
     * {@code recordType} only when it is not null, after {@code cursor} (an artifact id of the previous page) or the
     * {@code offset} first skipped (0 to {@value #MAX_OFFSET}), at most {@code limit} (1 to {@value #MAX_LIMIT}).
     * From Story 5.6 part B the artifacts shared into the campaign are in the list too, as the class says. Empty when
     * the campaign is not the owner's or not readable.
     */
    public Optional<Page> list(UUID campaignId, String recordType, UUID cursor, int offset, int limit) {
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new IllegalArgumentException("artifacts.limit_invalid");
        }
        if (offset < 0 || offset > MAX_OFFSET) {
            throw new IllegalArgumentException("artifacts.offset_invalid");
        }
        UUID owner = OwnerContext.require();
        Optional<Page> found = reading(() -> library.campaign(campaignId).map(campaign -> {
            // Story 5.6 part B: the live artifacts shared into the campaign, from their own readable campaigns, are in
            // the same list, whatever the campaign's tiers.
            Map<UUID, SharedFrom> sharedFrom = new HashMap<>();
            for (ArtifactSources.Origin origin : sources.origins(campaign.id(), null)) {
                sharedFrom.put(origin.identity().id(), new SharedFrom(origin.from().id(), origin.from().name()));
            }
            Set<UUID> shared = sharedFrom.keySet();
            // One row past the page tells whether a next page exists.
            List<ArtifactRecords.Identity> rows = records.list(campaign.id(), shared, recordType, cursor, offset,
                    limit + 1);
            List<ArtifactRecords.Identity> shown = rows.subList(0, Math.min(limit, rows.size()));
            List<UUID> ids = shown.stream().map(ArtifactRecords.Identity::id).toList();
            Map<UUID, ArtifactVersionRow> latest = versions.latest(ids);
            Set<UUID> systemWide = systemScopes.among(ids);
            List<Summary> items = new ArrayList<>(shown.size());
            for (ArtifactRecords.Identity identity : shown) {
                ArtifactVersionRow version = latest.get(identity.id());
                if (version == null) {
                    throw new IllegalStateException("artifacts.version_missing");
                }
                boolean own = campaign.id().equals(identity.campaignId());
                items.add(new Summary(identity.id(), identity.recordType(),
                        vault.decryptText(binding(FIELD_NAME, identity.id(), owner), version.name()), version.number(),
                        identity.createdAt(), own ? null : sharedFrom.get(identity.id()), own ? identity.shieldId()
                        : null, systemWide.contains(identity.id())));
            }
            UUID next = rows.size() > limit ? shown.getLast().id() : null;
            return new Page(items, next, records.count(campaign.id(), shared, recordType),
                    records.types(campaign.id(), shared).stream().map(type -> new TypeCount(type.key(), type.count()))
                            .toList());
        }));
        log.atInfo().addKeyValue("ownerId", owner).addKeyValue("campaignId", campaignId)
                .addKeyValue("filtered", recordType != null).addKeyValue("offset", offset).addKeyValue("limit", limit)
                .addKeyValue("found", found.isPresent())
                .addKeyValue("shown", found.map(page -> page.items().size()).orElse(0))
                .addKeyValue("sharedShown", found.map(page -> page.items().stream()
                        .filter(item -> item.sharedFrom() != null).count()).orElse(0L))
                .addKeyValue("total", found.map(Page::total).orElse(0L)).log("artifacts.listed");
        return found;
    }

    /**
     * The owner's artifact {@code artifactId} of the campaign {@code campaignId} with its newest version; empty for any
     * other id, or when the campaign is not the owner's or not readable.
     */
    public Optional<Artifact> get(UUID campaignId, UUID artifactId) {
        return get(campaignId, artifactId, null);
    }

    /**
     * {@link #get(UUID, UUID)}, with the version {@code number} instead of the newest when it is not null (Story 5.2: a
     * reference that cited it); empty too for a number the artifact does not have.
     */
    public Optional<Artifact> get(UUID campaignId, UUID artifactId, Integer number) {
        UUID owner = OwnerContext.require();
        boolean[] shared = {false};
        Optional<Artifact> found = reading(() -> library.campaign(campaignId).flatMap(campaign -> {
            Optional<ArtifactRecords.Identity> own = records.find(campaign.id(), artifactId);
            if (own.isPresent()) {
                return version(own.get(), number, campaign.id(), owner).map(this::linked);
            }
            // Story 5.6 part A: a live artifact shared into this campaign, read-only, from its own readable campaign.
            return sources.sharedInto(campaign.id(), Set.of(artifactId)).stream().findFirst()
                    .flatMap(identity -> library.campaign(identity.campaignId()).flatMap(from ->
                            version(identity, number, campaign.id(), owner).map(artifact -> {
                                shared[0] = true;
                                return artifact.withSystemWide(systemWide(identity.id()))
                                        .sharedFrom(new SharedFrom(from.id(), from.name()));
                            })));
        }));
        log.atInfo().addKeyValue("ownerId", owner).addKeyValue("campaignId", campaignId)
                .addKeyValue("artifactId", artifactId).addKeyValue("version", number)
                .addKeyValue("found", found.isPresent()).addKeyValue("shared", shared[0]).log("artifacts.read");
        return found;
    }

    /**
     * The artifact {@code identity} with its version {@code number} (the newest when null) and its references, each
     * {@code removed} as the campaign {@code readIn} reads it (its own, or from Story 5.6 part A one it is shared into);
     * empty for a number it does not have. Runs in the caller's transaction.
     */
    private Optional<Artifact> version(ArtifactRecords.Identity identity, Integer number, UUID readIn, UUID owner) {
        ArtifactVersionRow newest = versions.latest(identity.id())
                .orElseThrow(() -> new IllegalStateException("artifacts.version_missing"));
        Optional<ArtifactVersionRow> shown = number == null || number == newest.number()
                ? Optional.of(newest) : versions.find(identity.id(), number);
        return shown.map(version -> open(vault, identity, version, newest.number(), owner)
                .withReferences(referencesOf(identity.id(), readIn, owner)));
    }

    /**
     * The GM's edit of the owner's artifact {@code artifactId} of the campaign {@code campaignId}, as the class says:
     * {@code version} is the newest version the GM saw. Answers the new version, or empty when the campaign is not the
     * owner's or not readable, or the artifact is not the campaign's (nothing is stored then).
     */
    public Optional<Artifact> update(UUID campaignId, UUID artifactId, int version, Written written) {
        UUID owner = OwnerContext.require();
        Optional<Artifact> updated = writing(() -> library.campaign(campaignId).flatMap(campaign ->
                records.find(campaign.id(), artifactId).flatMap(identity -> {
                    String recordType = records.checkedType(campaign.system().id(), written.recordType());
                    ArtifactRecords.Checked checked = ArtifactRecords.checked(written.name(), written.fields()
                            .stream().map(field -> new ArtifactRecords.Field(field.name(), field.value())).toList());
                    List<Field> fields = checked.fields().stream().map(field -> new Field(field.name(), field.value()))
                            .toList();
                    String content = content(written.content());
                    ArtifactVersionRow newest = versions.latest(identity.id())
                            .orElseThrow(() -> new IllegalStateException("artifacts.version_missing"));
                    if (newest.number() == version) {
                        // Nothing changed: the newest version stays, with no new version and no index job.
                        Artifact current = open(vault, identity, newest, owner);
                        if (current.recordType().equals(recordType) && current.name().equals(checked.name())
                                && current.fields().equals(fields) && Objects.equals(current.content(), content)) {
                            return Optional.of(linked(current.withReferences(referencesOf(identity.id(),
                                    identity.campaignId(), owner))));
                        }
                    }
                    return next(identity, owner, version, recordType, checked.name(), fields, content);
                })));
        log.atInfo().addKeyValue("ownerId", owner).addKeyValue("campaignId", campaignId)
                .addKeyValue("artifactId", artifactId).addKeyValue("seen", version)
                .addKeyValue("found", updated.isPresent())
                .addKeyValue("version", updated.map(Artifact::version).orElse(null))
                .addKeyValue("fields", updated.map(artifact -> artifact.fields().size()).orElse(0))
                .addKeyValue("content", updated.map(artifact -> artifact.content() != null).orElse(false))
                .log("artifacts.updated");
        return updated;
    }

    /**
     * The GM's restore of the version {@code number} of the owner's artifact {@code artifactId} of the campaign
     * {@code campaignId}, as the class says: {@code version} is the newest version the GM saw. Answers the new version,
     * or empty for anything {@link #update} answers empty for, and for a number the artifact does not have.
     */
    public Optional<Artifact> restore(UUID campaignId, UUID artifactId, int number, int version) {
        UUID owner = OwnerContext.require();
        Optional<Artifact> restored = writing(() -> library.campaign(campaignId).flatMap(campaign ->
                records.find(campaign.id(), artifactId).flatMap(identity -> versions.find(identity.id(), number)
                        .flatMap(earlier -> {
                            Artifact copied = open(vault, identity, earlier, earlier.number(), owner);
                            String recordType = records.checkedType(campaign.system().id(), earlier.recordType());
                            return next(identity, owner, version, recordType, copied.name(), copied.fields(),
                                    copied.content());
                        }))));
        log.atInfo().addKeyValue("ownerId", owner).addKeyValue("campaignId", campaignId)
                .addKeyValue("artifactId", artifactId).addKeyValue("restored", number).addKeyValue("seen", version)
                .addKeyValue("found", restored.isPresent())
                .addKeyValue("version", restored.map(Artifact::version).orElse(null)).log("artifacts.restored");
        return restored;
    }

    /**
     * A page of the versions of the owner's artifact {@code artifactId} of the campaign {@code campaignId}, newest first:
     * those below the number {@code cursor} (the previous page's last) or the {@code offset} first skipped (0 to
     * {@value #MAX_OFFSET}), at most {@code limit} (1 to {@value #MAX_LIMIT}). Empty when the campaign is not the
     * owner's or not readable, or the artifact is not the campaign's.
     */
    public Optional<VersionPage> versions(UUID campaignId, UUID artifactId, Integer cursor, int offset, int limit) {
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new IllegalArgumentException("artifacts.limit_invalid");
        }
        if (offset < 0 || offset > MAX_OFFSET) {
            throw new IllegalArgumentException("artifacts.offset_invalid");
        }
        UUID owner = OwnerContext.require();
        Optional<VersionPage> found = reading(() -> library.campaign(campaignId)
                .flatMap(campaign -> records.find(campaign.id(), artifactId))
                .map(identity -> {
                    UUID id = identity.id();
                    // One row past the page tells whether a next page exists.
                    List<ArtifactVersionRow> rows = versions.page(id, cursor, offset, limit + 1);
                    List<ArtifactVersionRow> shown = rows.subList(0, Math.min(limit, rows.size()));
                    List<VersionSummary> items = shown.stream().map(row -> new VersionSummary(row.number(),
                            row.recordType(), vault.decryptText(binding(FIELD_NAME, id, owner), row.name()),
                            row.createdAt())).toList();
                    Integer next = rows.size() > limit ? shown.getLast().number() : null;
                    return new VersionPage(items, next, versions.count(id));
                }));
        log.atInfo().addKeyValue("ownerId", owner).addKeyValue("campaignId", campaignId)
                .addKeyValue("artifactId", artifactId).addKeyValue("offset", offset).addKeyValue("limit", limit)
                .addKeyValue("found", found.isPresent())
                .addKeyValue("shown", found.map(page -> page.items().size()).orElse(0))
                .addKeyValue("total", found.map(VersionPage::total).orElse(0L)).log("artifacts.versions_listed");
        return found;
    }

    /**
     * The GM checks the owner's rule artifact {@code artifactId} of the campaign {@code campaignId} against the rules in
     * play (Story 7.5 part A): in one transaction, its newest version is read and its check recorded
     * ({@link RuleChecks#create}: the name, and the text made of its fields, one {@code name: value} line each, then its
     * content), with its job. Answers the check's id; empty when the campaign is not the owner's or not readable, or the
     * artifact is not the campaign's own (one shared into it, deleting or unknown): nothing is recorded then. An artifact
     * whose newest version is not a rule is {@code rule_check.not_rule} (400). Nothing of the artifact changes.
     */
    public Optional<UUID> checkRule(UUID campaignId, UUID artifactId) {
        UUID owner = OwnerContext.require();
        Optional<UUID> started = writing(() -> library.campaign(campaignId)
                .flatMap(campaign -> records.find(campaign.id(), artifactId))
                .map(identity -> {
                    Artifact newest = open(vault, identity, versions.latest(identity.id())
                            .orElseThrow(() -> new IllegalStateException("artifacts.version_missing")), owner);
                    if (!RuleChecks.RULE.equals(newest.recordType())) {
                        log.atInfo().addKeyValue("ownerId", owner).addKeyValue("campaignId", campaignId)
                                .addKeyValue("artifactId", artifactId)
                                .addKeyValue("recordType", Scopes.loggedType(newest.recordType()))
                                .addKeyValue("reason", "rule_check.not_rule").log("artifacts.rule_check_refused");
                        throw RuleChecks.notRule();
                    }
                    return ruleChecks.getObject().create(identity.campaignId(), identity.id(), newest.version(),
                            newest.name(), ruleText(newest));
                }));
        log.atInfo().addKeyValue("ownerId", owner).addKeyValue("campaignId", campaignId)
                .addKeyValue("artifactId", artifactId).addKeyValue("found", started.isPresent())
                .log("artifacts.rule_check_started");
        return started;
    }

    /**
     * The GM checks a rule of the owner's campaign {@code campaignId} before it is saved (Story 7.5 part B): its name,
     * fields and content as they are typed, checked as a new artifact's ({@code request.invalid}, 400, naming the field
     * outside its limits), become a check of no artifact ({@link RuleChecks#create(UUID, String, String)}), with its
     * job, in one transaction; its text is made as {@link #checkRule}'s. Answers the check's id; empty when the campaign
     * is not the owner's or not readable (nothing is recorded then). Nothing is saved.
     */
    public Optional<UUID> checkUnsaved(UUID campaignId, String name, List<Field> fields, String content) {
        UUID owner = OwnerContext.require();
        Optional<UUID> started = writing(() -> library.campaign(campaignId).map(campaign -> {
            ArtifactRecords.Checked checked = ArtifactRecords.checked(name, fields.stream()
                    .map(field -> new ArtifactRecords.Field(field.name(), field.value())).toList());
            List<Field> typed = checked.fields().stream().map(field -> new Field(field.name(), field.value()))
                    .toList();
            return ruleChecks.getObject().create(campaign.id(), checked.name(), ruleText(typed, content(content)));
        }));
        log.atInfo().addKeyValue("ownerId", owner).addKeyValue("campaignId", campaignId)
                .addKeyValue("checkId", started.orElse(null))
                .addKeyValue("found", started.isPresent()).addKeyValue("fields", fields.size())
                .log("artifacts.rule_check_unsaved_started");
        return started;
    }

    /** The owner's rule check {@code checkId} (Story 7.5 part B, {@link RuleChecks#find}); empty for any other id. */
    public Optional<RuleChecks.Check> ruleCheck(UUID checkId) {
        return ruleChecks.getObject().find(checkId);
    }

    /**
     * The GM's finished draft is checked for balance before it is saved (Story 7.6 part B): its name, type, fields and
     * content as the save confirmation has them, the name and fields checked as a new artifact's
     * ({@code request.invalid}, 400, naming the field outside its limits) and the type as one of the campaign's system's
     * ({@code request.invalid} naming {@code recordType}), become a check of no artifact
     * ({@link BalanceChecks#create(UUID, String, String, String)}), with its job, in one transaction; its text is made
     * as {@link #checkBalance}'s. A type that is not offered ({@link #balanceOffered}) is
     * {@code balance_check.not_offered} (400). Answers the check's id; empty when the campaign is not the owner's or not
     * readable. Nothing is recorded on a refusal, and nothing is saved.
     */
    public Optional<UUID> checkUnsavedBalance(UUID campaignId, String name, String recordType, List<Field> fields,
                                              String content) {
        UUID owner = OwnerContext.require();
        Optional<UUID> started = writing(() -> library.campaign(campaignId).map(campaign -> {
            if (!balanceOffered(recordType)) {
                log.atInfo().addKeyValue("ownerId", owner).addKeyValue("campaignId", campaignId)
                        .addKeyValue("recordType", Scopes.loggedType(recordType))
                        .addKeyValue("reason", "balance_check.not_offered")
                        .log("artifacts.balance_check_refused");
                throw BalanceChecks.notOffered();
            }
            String type = records.checkedType(campaign.system().id(), recordType);
            ArtifactRecords.Checked checked = ArtifactRecords.checked(name, fields.stream()
                    .map(field -> new ArtifactRecords.Field(field.name(), field.value())).toList());
            List<Field> typed = checked.fields().stream().map(field -> new Field(field.name(), field.value()))
                    .toList();
            return balanceChecks.getObject().create(campaign.id(), type, checked.name(),
                    ruleText(typed, content(content)));
        }));
        log.atInfo().addKeyValue("ownerId", owner).addKeyValue("campaignId", campaignId)
                .addKeyValue("checkId", started.orElse(null))
                .addKeyValue("found", started.isPresent()).addKeyValue("fields", fields.size())
                .log("artifacts.balance_check_unsaved_started");
        return started;
    }

    /**
     * The owner's balance check {@code checkId} (Story 7.6 part B, {@link BalanceChecks#find}); empty for any other id.
     */
    public Optional<BalanceChecks.Check> balanceCheck(UUID checkId) {
        return balanceChecks.getObject().find(checkId);
    }

    /**
     * The record types a balance check is offered for (Story 7.6 part A, Q1 = A): the core {@code item}, {@code spell}
     * and {@code creature}, and every type the GM approved (any key that is not core). Never a rule, a note, an
     * encounter, a dungeon or a character sheet.
     */
    static final Set<String> BALANCE_OFFERED = Set.of("item", "spell", "creature");

    /** Whether a balance check is offered for the record type {@code key} ({@link #BALANCE_OFFERED}). */
    public static boolean balanceOffered(String key) {
        return key != null && (BALANCE_OFFERED.contains(key) || !CoreRecordTypes.KEYS.contains(key));
    }

    /**
     * The GM checks the balance of the owner's artifact {@code artifactId} of the campaign {@code campaignId} against
     * the records of its type and of the same level or tier in scope (Story 7.6 part A): in one transaction, its newest
     * version is read and its check recorded ({@link BalanceChecks#create}: the type, the name and the text made as a
     * rule's, {@link #ruleText}), with its job. Answers the check's id; empty when the campaign is not the owner's or
     * not readable, or the artifact is not the campaign's own (one shared into it, deleting or unknown): nothing is
     * recorded then. An artifact whose newest version's type is not offered ({@link #balanceOffered}) is
     * {@code balance_check.not_offered} (400). Nothing of the artifact changes.
     */
    public Optional<UUID> checkBalance(UUID campaignId, UUID artifactId) {
        UUID owner = OwnerContext.require();
        Optional<UUID> started = writing(() -> library.campaign(campaignId)
                .flatMap(campaign -> records.find(campaign.id(), artifactId))
                .map(identity -> {
                    Artifact newest = open(vault, identity, versions.latest(identity.id())
                            .orElseThrow(() -> new IllegalStateException("artifacts.version_missing")), owner);
                    if (!balanceOffered(newest.recordType())) {
                        log.atInfo().addKeyValue("ownerId", owner).addKeyValue("campaignId", campaignId)
                                .addKeyValue("artifactId", artifactId)
                                .addKeyValue("recordType", Scopes.loggedType(newest.recordType()))
                                .addKeyValue("reason", "balance_check.not_offered")
                                .log("artifacts.balance_check_refused");
                        throw BalanceChecks.notOffered();
                    }
                    return balanceChecks.getObject().create(identity.campaignId(), identity.id(), newest.version(),
                            newest.recordType(), newest.name(), ruleText(newest));
                }));
        log.atInfo().addKeyValue("ownerId", owner).addKeyValue("campaignId", campaignId)
                .addKeyValue("artifactId", artifactId).addKeyValue("found", started.isPresent())
                .log("artifacts.balance_check_started");
        return started;
    }

    /**
     * The newest balance check of the artifact (Story 7.6 part A) when its newest version's type is offered and the
     * check is of that type; null otherwise. Runs in the caller's transaction.
     */
    private BalanceChecks.Check balanceCheckOf(Artifact artifact) {
        String newestType = artifact.version() == artifact.currentVersion() ? artifact.recordType()
                : versions.latest(artifact.id()).map(ArtifactVersionRow::recordType).orElse(null);
        return balanceOffered(newestType)
                ? balanceChecks.getObject().latest(artifact.campaignId(), artifact.id(), newestType).orElse(null)
                : null;
    }

    /** A rule's text as it is checked: its fields, one {@code name: value} line each, a blank line, then its content. */
    static String ruleText(Artifact artifact) {
        return ruleText(artifact.fields(), artifact.content());
    }

    /** {@link #ruleText(Artifact)} of these fields and this content (null for none). */
    static String ruleText(List<Field> fields, String content) {
        StringBuilder text = new StringBuilder();
        fields.forEach(field -> text.append(field.name()).append(": ").append(field.value()).append('\n'));
        if (content != null) {
            if (!text.isEmpty()) {
                text.append('\n');
            }
            text.append(content);
        }
        return text.toString().strip();
    }

    /**
     * Starts the deletion of the owner's artifact {@code artifactId} of the campaign {@code campaignId} (Story 5.2 part
     * B), as the class says; true when it was recorded now. False (nothing changes) when the campaign is not the
     * owner's or not readable, or the artifact is not the campaign's, a deleting one included.
     */
    public boolean delete(UUID campaignId, UUID artifactId) {
        UUID owner = OwnerContext.require();
        boolean recorded = Boolean.TRUE.equals(writing(() -> library.campaign(campaignId)
                .flatMap(campaign -> records.find(campaign.id(), artifactId))
                .map(identity -> {
                    UUID id = identity.id();
                    // The order an edit takes: its unended index jobs, then its newest version, then its identity.
                    indexing.lockUnended(id);
                    Optional<ArtifactVersionRow> newest = versions.latest(id);
                    // A second delete that waited on the first's locks may find its versions gone: not found.
                    if (newest.isEmpty()) {
                        return false;
                    }
                    versions.lock(id, newest.get().number());
                    Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
                    // A second delete that waited on those locks finds it deleting: nothing changes.
                    if (!records.markDeleting(id, now)) {
                        return false;
                    }
                    if (!deletions.getObject().deleteArtifact(id)) {
                        // Marked but not recorded, no pass would ever remove it: the mark rolls back.
                        throw new IllegalStateException("artifacts.deletion_not_recorded");
                    }
                    return true;
                }).orElse(false)));
        log.atInfo().addKeyValue("ownerId", owner).addKeyValue("campaignId", campaignId)
                .addKeyValue("artifactId", artifactId).addKeyValue("recorded", recorded).log("artifacts.delete");
        return recorded;
    }

    /**
     * The GM marks the owner's artifact {@code artifactId} of the campaign {@code campaignId} as overriding the record
     * {@code recordId} (Story 5.5 part A), as the class says, replacing its mark if it had one. Answers the artifact with
     * its newest version and its mark, or empty when the campaign is not the owner's or not readable, or the artifact is
     * not the campaign's (nothing changes then).
     */
    public Optional<Artifact> override(UUID campaignId, UUID artifactId, UUID recordId) {
        UUID owner = OwnerContext.require();
        Optional<Artifact> marked = writing(() -> library.campaign(campaignId)
                .flatMap(campaign -> records.find(campaign.id(), artifactId))
                .flatMap(identity -> relations.override(identity.campaignId(), identity.id(), recordId)
                        .map(mark -> newest(identity, owner))));
        log.atInfo().addKeyValue("ownerId", owner).addKeyValue("campaignId", campaignId)
                .addKeyValue("artifactId", artifactId).addKeyValue("recordId", recordId)
                .addKeyValue("found", marked.isPresent()).log("artifacts.override_set");
        return marked;
    }

    /**
     * The GM removes the owner's artifact {@code artifactId}'s mark (Story 5.5 part A), whether it had one or not; true
     * when the artifact is the campaign's, false when the campaign is not the owner's or not readable, or the artifact is
     * not the campaign's (nothing changes then).
     */
    public boolean removeOverride(UUID campaignId, UUID artifactId) {
        UUID owner = OwnerContext.require();
        boolean found = Boolean.TRUE.equals(writing(() -> library.campaign(campaignId)
                .flatMap(campaign -> records.find(campaign.id(), artifactId))
                .map(identity -> relations.removeOverride(identity.campaignId(), identity.id())).orElse(false)));
        log.atInfo().addKeyValue("ownerId", owner).addKeyValue("campaignId", campaignId)
                .addKeyValue("artifactId", artifactId).addKeyValue("found", found).log("artifacts.override_removed");
        return found;
    }

    /**
     * The records an artifact of the owner's campaign {@code campaignId} can override (Story 5.5 part A,
     * {@link RecordRelations#targets}): of the type key {@code recordType}, whose name contains {@code query} (case and
     * accents ignored; null or blank for all), the {@code offset} first skipped (0 to {@value #MAX_OFFSET}), at most
     * {@code limit} (1 to {@value #MAX_LIMIT}). Empty when the campaign is not the owner's or not readable.
     */
    public Optional<RecordRelations.TargetPage> targets(UUID campaignId, String recordType, String query, int offset,
                                                        int limit) {
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new IllegalArgumentException("artifacts.limit_invalid");
        }
        if (offset < 0 || offset > MAX_OFFSET) {
            throw new IllegalArgumentException("artifacts.offset_invalid");
        }
        return relations.targets(campaignId, recordType, query, offset, limit);
    }

    /**
     * The GM relates the owner's artifact {@code artifactId} of the campaign {@code campaignId} to the record
     * {@code recordId} (Story 5.5 part B), as the class says; a relation that exists already, in either direction, is
     * kept as it is. Answers the artifact with its newest version and its relations, or empty when the campaign is not
     * the owner's or not readable, or the artifact is not the campaign's (nothing changes then).
     */
    public Optional<Artifact> relate(UUID campaignId, UUID artifactId, UUID recordId) {
        UUID owner = OwnerContext.require();
        Optional<Artifact> related = writing(() -> library.campaign(campaignId)
                .flatMap(campaign -> records.find(campaign.id(), artifactId))
                .filter(identity -> relations.relate(identity.campaignId(), identity.id(), recordId))
                .map(identity -> newest(identity, owner)));
        log.atInfo().addKeyValue("ownerId", owner).addKeyValue("campaignId", campaignId)
                .addKeyValue("artifactId", artifactId).addKeyValue("recordId", recordId)
                .addKeyValue("found", related.isPresent()).log("artifacts.relation_set");
        return related;
    }

    /**
     * The GM removes the relation between the owner's artifact {@code artifactId} and the record {@code recordId}
     * (Story 5.5 part B), whichever side made it, whether there was one or not; true when the artifact is the
     * campaign's, false when the campaign is not the owner's or not readable, or the artifact is not the campaign's
     * (nothing changes then).
     */
    public boolean unrelate(UUID campaignId, UUID artifactId, UUID recordId) {
        UUID owner = OwnerContext.require();
        boolean found = Boolean.TRUE.equals(writing(() -> library.campaign(campaignId)
                .flatMap(campaign -> records.find(campaign.id(), artifactId))
                .map(identity -> relations.unrelate(identity.campaignId(), identity.id(), recordId)).orElse(false)));
        log.atInfo().addKeyValue("ownerId", owner).addKeyValue("campaignId", campaignId)
                .addKeyValue("artifactId", artifactId).addKeyValue("recordId", recordId).addKeyValue("found", found)
                .log("artifacts.relation_removed");
        return found;
    }

    /**
     * The records the owner's artifact {@code artifactId} of the campaign {@code campaignId} can be related to (Story
     * 5.5 part B, {@link RecordRelations#relationTargets}): of the type key {@code recordType}, whose name contains
     * {@code query} (case and accents ignored; null or blank for all), the {@code offset} first skipped (0 to
     * {@value #MAX_OFFSET}), at most {@code limit} (1 to {@value #MAX_LIMIT}). Empty when the campaign is not the
     * owner's or not readable, or the artifact is not a live one of it.
     */
    public Optional<RecordRelations.RelationTargetPage> relationTargets(UUID campaignId, UUID artifactId,
                                                                        String recordType, String query, int offset,
                                                                        int limit) {
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new IllegalArgumentException("artifacts.limit_invalid");
        }
        if (offset < 0 || offset > MAX_OFFSET) {
            throw new IllegalArgumentException("artifacts.offset_invalid");
        }
        return relations.relationTargets(campaignId, artifactId, recordType, query, offset, limit);
    }

    /**
     * An entry of a campaign's item encyclopedia (Story 7.2), as {@link RecordRelations.Item}, an artifact shared into
     * the campaign naming its own campaign ({@code sharedFrom}; null otherwise). {@code toString} names ids only.
     */
    public record ItemEntry(RecordRelations.Item item, SharedFrom sharedFrom) {
        @Override
        public String toString() {
            return "ItemEntry[item=" + item + ", shared=" + (sharedFrom != null) + "]";
        }
    }

    /** One page of a campaign's item encyclopedia, alphabetical, with how many entries match in all (Story 7.2). */
    public record ItemEntryPage(List<ItemEntry> items, long total) {
        public ItemEntryPage {
            items = List.copyOf(items);
        }
    }

    /**
     * The item encyclopedia of the owner's campaign {@code campaignId} (Story 7.2, {@link RecordRelations#items}): the
     * item records of its resolved scope and its item artifacts, own and shared in, whose name contains {@code query}
     * (case and accents ignored; null or blank for all), the {@code offset} first skipped (0 to {@value #MAX_OFFSET}),
     * at most {@code limit} (1 to {@value #MAX_LIMIT}), each artifact shared in naming its own campaign. Empty when the
     * campaign is not the owner's or not readable.
     */
    public Optional<ItemEntryPage> items(UUID campaignId, String query, int offset, int limit) {
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new IllegalArgumentException("artifacts.limit_invalid");
        }
        if (offset < 0 || offset > MAX_OFFSET) {
            throw new IllegalArgumentException("artifacts.offset_invalid");
        }
        OwnerContext.require();
        return reading(() -> relations.items(campaignId, query, offset, limit).map(page -> {
            Set<UUID> shared = page.items().stream().filter(RecordRelations.Item::shared)
                    .map(RecordRelations.Item::id).collect(Collectors.toSet());
            Map<UUID, SharedFrom> from = new HashMap<>();
            if (!shared.isEmpty()) {
                for (ArtifactSources.Origin origin : sources.origins(campaignId, shared)) {
                    from.put(origin.identity().id(), new SharedFrom(origin.from().id(), origin.from().name()));
                }
            }
            return new ItemEntryPage(page.items().stream().map(item -> new ItemEntry(item, item.shared()
                    ? from.get(item.id()) : null)).toList(), page.total());
        }));
    }

    /**
     * The GM shares the owner's artifact {@code artifactId} of the campaign {@code campaignId} with exactly the
     * campaigns {@code campaignIds} (Story 5.6 part A), as the class says: each must be another readable campaign of the
     * owner's of the artifact's system, else {@code artifact.share_target} (400); an empty set unshares it from every
     * campaign. A null id is no target. Answers the artifact with its newest version and its sharing, or empty when the
     * campaign is not the owner's or not readable, or the artifact is not the campaign's (nothing changes then).
     */
    public Optional<Artifact> share(UUID campaignId, UUID artifactId, Collection<UUID> campaignIds) {
        Objects.requireNonNull(campaignIds, "campaignIds");
        if (campaignIds.size() > MAX_SHARES) {
            throw new IllegalArgumentException("artifacts.shares_invalid");
        }
        UUID owner = OwnerContext.require();
        int[] changed = {0, 0};
        Optional<Artifact> shared = writing(() -> library.campaign(campaignId).flatMap(campaign ->
                records.find(campaign.id(), artifactId).flatMap(identity -> {
                    UUID id = identity.id();
                    // The lock an edit and a delete take: two sharings of one artifact take turns, and one that waited
                    // on a delete finds the artifact gone.
                    ArtifactVersionRow newest = versions.latest(id)
                            .orElseThrow(() -> new IllegalStateException("artifacts.version_missing"));
                    versions.lock(id, newest.number());
                    if (records.find(campaign.id(), id).isEmpty()) {
                        return Optional.<Artifact>empty();
                    }
                    Set<UUID> wanted = targets(campaign, campaignIds);
                    Set<UUID> current = new HashSet<>();
                    for (ArtifactShareRow row : shares.of(id)) {
                        current.add(row.campaignId());
                        if (!wanted.contains(row.campaignId()) && shares.delete(id, row.campaignId())) {
                            changed[1]++;
                        }
                    }
                    Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
                    for (UUID target : wanted.stream().sorted().toList()) {
                        if (!current.contains(target)) {
                            shares.insert(new ArtifactShareRow(id, target, owner, now));
                            changed[0]++;
                        }
                    }
                    return Optional.of(newest(identity, owner));
                })));
        log.atInfo().addKeyValue("ownerId", owner).addKeyValue("campaignId", campaignId)
                .addKeyValue("artifactId", artifactId).addKeyValue("requested", campaignIds.size())
                .addKeyValue("found", shared.isPresent()).addKeyValue("added", changed[0])
                .addKeyValue("removed", changed[1])
                .addKeyValue("shared", shared.map(artifact -> artifact.sharedWith().size()).orElse(0))
                .log("artifacts.shared");
        return shared;
    }

    /**
     * The GM gives the owner's artifact {@code artifactId} of the campaign {@code campaignId} the scope of its whole
     * system, or its campaign's only when {@code systemWide} is false (contract 1.99.0), as the class says: no version,
     * no index job and no change to its shares; the scope it already has is answered unchanged. Answers the artifact with
     * its newest version and its scope, or empty when the campaign is not the owner's or not readable, or the artifact
     * is not the campaign's (nothing changes then).
     */
    public Optional<Artifact> setSystemWide(UUID campaignId, UUID artifactId, boolean systemWide) {
        UUID owner = OwnerContext.require();
        boolean[] changed = {false};
        Optional<Artifact> found = writing(() -> library.campaign(campaignId).flatMap(campaign ->
                records.find(campaign.id(), artifactId).flatMap(identity -> {
                    UUID id = identity.id();
                    // The lock a sharing, an edit and a delete take: two changes of one artifact's scope take turns, and
                    // one that waited on a delete finds the artifact gone, its versions too once that pass ran.
                    Optional<ArtifactVersionRow> newest = versions.latest(id);
                    if (newest.isEmpty()) {
                        return Optional.<Artifact>empty();
                    }
                    versions.lock(id, newest.get().number());
                    if (records.find(campaign.id(), id).isEmpty()) {
                        return Optional.<Artifact>empty();
                    }
                    if (!systemWide) {
                        changed[0] = systemScopes.deleteOf(List.of(id)) > 0;
                    } else if (!systemWide(id)) {
                        systemScopes.insert(new ArtifactSystemScopeRow(id, owner,
                                clock.instant().truncatedTo(ChronoUnit.MICROS)));
                        changed[0] = true;
                    }
                    return Optional.of(newest(identity, owner));
                })));
        log.atInfo().addKeyValue("ownerId", owner).addKeyValue("campaignId", campaignId)
                .addKeyValue("artifactId", artifactId).addKeyValue("found", found.isPresent())
                .addKeyValue("systemWide", systemWide).addKeyValue("changed", changed[0]).log("artifacts.scope_set");
        return found;
    }

    /** Whether the scope of the owner's artifact {@code id} is its whole system, in the caller's transaction. */
    private boolean systemWide(UUID id) {
        return !systemScopes.among(List.of(id)).isEmpty();
    }

    /**
     * Moves the owner's note {@code artifactId} of the campaign {@code campaignId}, which a Shield holds, to the
     * campaign's Shield {@code shieldId} (Story 6.2 part B), as the class says: no version, no index job and no change
     * to its content; moving it to its own Shield answers it unchanged. Answers the note with its newest version, or
     * empty (nothing changes) when the campaign is not the owner's or not readable, the artifact is not the campaign's
     * or no Shield holds it, or the target is not a live Shield of that campaign. The target is found under the
     * campaign's lock ({@link Shields#lockedShield}), so a note never moves into a Shield being deleted.
     */
    public Optional<Artifact> move(UUID campaignId, UUID artifactId, UUID shieldId) {
        UUID owner = OwnerContext.require();
        boolean[] moved = {false};
        Optional<Artifact> found = writing(() -> library.campaign(campaignId).flatMap(campaign ->
                records.find(campaign.id(), artifactId).filter(identity -> identity.shieldId() != null)
                        .flatMap(identity -> shields.lockedShield(campaign.id(), shieldId).flatMap(target -> {
                            UUID id = identity.id();
                            // The lock an edit and a delete take: one that waited on a delete (its own or its
                            // Shield's) finds the note gone, its versions too once that deletion's pass ran.
                            Optional<ArtifactVersionRow> newest = versions.latest(id);
                            if (newest.isEmpty()) {
                                return Optional.<Artifact>empty();
                            }
                            versions.lock(id, newest.get().number());
                            // Decided on the row the move locks and reads again: whether it is still a live held
                            // note, and whether it was already in the target (then nothing is written).
                            Optional<ArtifactRecords.Moved> result = records.moveNote(id, target.id());
                            if (result.isEmpty()) {
                                return Optional.<Artifact>empty();
                            }
                            moved[0] = result.get().moved();
                            return Optional.of(newest(result.get().note(), owner));
                        }))));
        log.atInfo().addKeyValue("ownerId", owner).addKeyValue("campaignId", campaignId)
                .addKeyValue("artifactId", artifactId).addKeyValue("shieldId", shieldId)
                .addKeyValue("found", found.isPresent()).addKeyValue("moved", moved[0]).log("artifacts.note_moved");
        return found;
    }

    /**
     * These campaign ids, each checked as a target of an artifact of {@code campaign} (Story 5.6 part A): another
     * readable campaign of the owner's of the same system, archived or not; else {@code artifact.share_target}, naming
     * no id. Runs in the caller's transaction.
     */
    private Set<UUID> targets(Library.Campaign campaign, Collection<UUID> campaignIds) {
        if (campaignIds.isEmpty()) {
            return Set.of();
        }
        if (campaignIds.stream().anyMatch(Objects::isNull) || campaignIds.contains(campaign.id())) {
            throw shareTarget(campaign.id());
        }
        Set<UUID> wanted = Set.copyOf(campaignIds);
        Map<UUID, Library.Campaign> found = library.places(wanted, List.of()).campaigns();
        UUID system = campaign.system().id();
        for (UUID id : wanted) {
            Library.Campaign target = found.get(id);
            if (target == null || !system.equals(target.system().id())) {
                throw shareTarget(campaign.id());
            }
        }
        return wanted;
    }

    private static ApiException shareTarget(UUID campaignId) {
        log.atInfo().addKeyValue("campaignId", campaignId).addKeyValue("reason", "artifact.share_target")
                .log("artifacts.share_refused");
        return new ApiException(SHARE_TARGET);
    }

    /** The artifact {@code identity} with its newest version, as {@link #get} answers it, in the caller's transaction. */
    private Artifact newest(ArtifactRecords.Identity identity, UUID owner) {
        ArtifactVersionRow newest = versions.latest(identity.id())
                .orElseThrow(() -> new IllegalStateException("artifacts.version_missing"));
        return linked(open(vault, identity, newest, newest.number(), owner)
                .withReferences(referencesOf(identity.id(), identity.campaignId(), owner)));
    }

    /**
     * The next version of the artifact {@code identity} (Story 5.2), in the caller's transaction: {@code seen} must be
     * its newest number, read again once that version is locked (behind its unended index jobs' locks, as
     * {@link ArtifactIndexing#lockUnended} says); a number taken first by another write is stale too. Then the version,
     * the identity's type and the version's index job. Empty (Story 5.2 part B) when the artifact turned deleting while
     * the write waited on those locks: nothing is stored then.
     */
    private Optional<Artifact> next(ArtifactRecords.Identity identity, UUID owner, int seen, String recordType,
                                    String name, List<Field> fields, String content) {
        UUID id = identity.id();
        // Story 6.2 part A: a note a Shield holds stays a note, whatever else the edit or restore changes.
        if (identity.shieldId() != null && !ArtifactRecords.NOTE.equals(recordType)) {
            log.atInfo().addKeyValue("ownerId", owner).addKeyValue("campaignId", identity.campaignId())
                    .addKeyValue("artifactId", id).addKeyValue("reason", "request.note_type_fixed")
                    .log("artifacts.retype_refused");
            throw new ApiException(NOTE_TYPE_FIXED);
        }
        if (newestNumber(id) != seen) {
            throw new ApiException(STALE_VERSION);
        }
        indexing.lockUnended(id);
        Optional<ArtifactVersionRow> locked = versions.lock(id, seen);
        // Story 5.2 part B: a delete that committed while this write waited (its pass may have removed the versions
        // too) makes the artifact not found, never stale.
        if (records.find(identity.campaignId(), id).isEmpty()) {
            return Optional.empty();
        }
        if (locked.isEmpty() || newestNumber(id) != seen) {
            throw new ApiException(STALE_VERSION);
        }
        int number = seen + 1;
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        try {
            versions.insert(sealed(id, owner, number, recordType, name, fields, content, now));
        } catch (VersionTaken taken) {
            throw new ApiException(STALE_VERSION);
        }
        records.retype(id, recordType).orElseThrow(() -> new IllegalStateException("artifacts.identity_missing"));
        indexing.start(id, number, now);
        return Optional.of(linked(new Artifact(id, identity.campaignId(), recordType, name, fields, content, number,
                number, identity.createdAt(), identity.conversationId(), referencesOf(id, identity.campaignId(),
                owner), identity.shieldId())));
    }

    /**
     * The artifact as an answer shows it (Story 5.4 part B): its conversation only while that conversation is
     * {@code ready} ({@link Conversations#ready}), so a deleting one's id never leaves; null otherwise. From Story 5.5
     * part A with its mark ({@link RecordRelations#mark}), null for none, from part B with its relations
     * ({@link RecordRelations#related}), from Story 5.6 part A with the campaigns it is shared with, and from Story 7.5
     * part A with its newest rule check ({@link RuleChecks#latest}), and from Story 7.6 part A with its newest balance
     * check ({@link BalanceChecks#latest}), and from contract 1.99.0 with its scope.
     */
    private Artifact linked(Artifact artifact) {
        Overridden mark = relations.mark(artifact.campaignId(), artifact.id()).map(Overridden::of).orElse(null);
        Artifact marked = artifact.withOverride(mark)
                .withRelated(relations.related(artifact.campaignId(), artifact.id()))
                .withSharedWith(sharedWith(artifact.id()))
                .withSystemWide(systemWide(artifact.id()))
                // Story 7.5 part A: only a rule has a check; one retyped since shows none. Part B: a conflict with the
                // record it overrides now is left out.
                .withRuleCheck(RuleChecks.RULE.equals(artifact.recordType())
                        ? ruleChecks.getObject().latest(artifact.campaignId(), artifact.id(),
                                mark == null ? null : mark.recordId()).orElse(null) : null)
                // Story 7.6 part A: decided by the artifact's newest type, whichever version is read: only an offered
                // type has a balance check, and only a check of that same type shows (one retyped since shows none).
                .withBalanceCheck(balanceCheckOf(artifact));
        UUID conversationId = marked.conversationId();
        if (conversationId == null || conversations.getObject().ready(Set.of(conversationId))
                .contains(conversationId)) {
            return marked;
        }
        return marked.unlinked();
    }

    /**
     * The readable campaigns the owner's artifact {@code id} is shared with (Story 5.6 part A), by name (case ignored),
     * then by id; a share into a campaign being deleted is left out. Runs in the caller's transaction.
     */
    private List<SharedWith> sharedWith(UUID id) {
        List<UUID> campaignIds = shares.of(id).stream().map(ArtifactShareRow::campaignId).toList();
        if (campaignIds.isEmpty()) {
            return List.of();
        }
        Map<UUID, Library.Campaign> found = library.places(campaignIds, List.of()).campaigns();
        return campaignIds.stream().map(found::get).filter(Objects::nonNull)
                .map(campaign -> new SharedWith(campaign.id(), campaign.name(), campaign.archived()))
                .sorted(Comparator.comparing((SharedWith one) -> one.name().toLowerCase(Locale.ROOT))
                        .thenComparing(SharedWith::campaignId)).toList();
    }

    private int newestNumber(UUID id) {
        return versions.latest(id).map(ArtifactVersionRow::number)
                .orElseThrow(() -> new IllegalStateException("artifacts.version_missing"));
    }

    /** A version's row: its name, fields and content encrypted, each bound to its field, the artifact and the owner. */
    private ArtifactVersionRow sealed(UUID id, UUID owner, int number, String recordType, String name,
                                      List<Field> fields, String content, Instant at) {
        return new ArtifactVersionRow(id, owner, number, recordType,
                vault.encryptText(binding(FIELD_NAME, id, owner), name),
                vault.encrypt(binding(FIELD_FIELDS, id, owner), fieldsJson(fields)),
                content == null ? null : vault.encryptText(binding(FIELD_CONTENT, id, owner), content), at);
    }

    /**
     * An artifact's identity and one of its versions, decrypted, as the newest (Story 5.1 part B: its index input and
     * its sources). The type is the version's own (Story 5.2).
     */
    static Artifact open(Vault vault, ArtifactRecords.Identity identity, ArtifactVersionRow version, UUID owner) {
        return open(vault, identity, version, version.number(), owner);
    }

    private static Artifact open(Vault vault, ArtifactRecords.Identity identity, ArtifactVersionRow version,
                                 int currentVersion, UUID owner) {
        UUID id = identity.id();
        byte[] stored = version.content();
        return new Artifact(id, identity.campaignId(), version.recordType(),
                vault.decryptText(binding(FIELD_NAME, id, owner), version.name()),
                fieldsOf(vault.decrypt(binding(FIELD_FIELDS, id, owner), version.fields())),
                stored == null ? null : vault.decryptText(binding(FIELD_CONTENT, id, owner), stored),
                version.number(), currentVersion, identity.createdAt(), identity.conversationId(), List.of(),
                identity.shieldId());
    }

    /**
     * A draft's reference copied by value under the artifact {@code id} (Story 5.4 part A): each stored value sealed
     * again, bound to {@value #REFERENCE}, its field with the reference's number, the artifact and the owner.
     */
    private ArtifactReferenceRow sealedReference(UUID id, UUID owner, Conversations.SavedSource source, Instant at) {
        TurnReference reference = source.reference();
        int number = reference.number();
        TurnReference.Cited cited = reference.record();
        byte[] recordName = cited == null ? null
                : vault.encryptText(referenceBinding(FIELD_RECORD_NAME, number, id, owner), cited.name());
        byte[] recordFields = cited == null ? null : vault.encrypt(referenceBinding(FIELD_RECORD_FIELDS, number, id,
                owner), fieldsJson(cited.fields().stream().map(field -> new Field(field.name(), field.value()))
                .toList()));
        if (TurnReference.ARTIFACT.equals(reference.kind())) {
            // An artifact's reference always names the artifact it cites (Sonar S2259 cannot see that).
            TurnReference.Cited artifact = Objects.requireNonNull(cited, "artifacts.reference_without_artifact");
            return new ArtifactReferenceRow(id, owner, number, null, null, null, null, null, null, reference.tier(),
                    null, artifact.type(), recordName, recordFields, artifact.id(), artifact.artifactVersion(), at);
        }
        ArrayNode path = JsonNodeFactory.instance.arrayNode();
        reference.sectionPath().forEach(path::add);
        return new ArtifactReferenceRow(id, owner, number, source.versionId(), source.materialId(), reference.page(),
                reference.passageIds(),
                vault.encryptText(referenceBinding(FIELD_MATERIAL_NAME, number, id, owner), reference.materialName()),
                vault.encrypt(referenceBinding(FIELD_SECTION_PATH, number, id, owner), JSON.writeValueAsBytes(path)),
                reference.tier(), cited == null ? null : cited.id(), cited == null ? null : cited.type(), recordName,
                recordFields, null, null, at);
    }

    /**
     * The owner's artifact {@code id}'s references (Story 5.4 part A), decrypted, by number, each {@code removed} as of
     * now as an answer's: a passage's or a record's when its version is removed, an artifact's when it is not live in
     * the campaign {@code campaignId}. Empty for one written by hand. Runs in the caller's transaction.
     */
    private List<TurnReference> referencesOf(UUID id, UUID campaignId, UUID owner) {
        List<ArtifactReferenceRow> rows = references.of(id);
        if (rows.isEmpty()) {
            return List.of();
        }
        Set<UUID> removedVersions = scopes.removedVersions(rows.stream().map(ArtifactReferenceRow::versionId)
                .filter(Objects::nonNull).collect(Collectors.toUnmodifiableSet()));
        Set<UUID> removedArtifacts = scopes.removedArtifacts(campaignId, rows.stream()
                .filter(ArtifactReferenceRow::artifact).map(ArtifactReferenceRow::artifactId)
                .collect(Collectors.toUnmodifiableSet()));
        List<TurnReference> found = new ArrayList<>(rows.size());
        for (ArtifactReferenceRow row : rows) {
            int number = row.number();
            UUID citedId = row.artifact() ? row.artifactId() : row.citedRecordId();
            TurnReference.Cited cited = citedId == null ? null : new TurnReference.Cited(citedId, row.recordType(),
                    vault.decryptText(referenceBinding(FIELD_RECORD_NAME, number, id, owner), row.recordName()),
                    fieldsOf(vault.decrypt(referenceBinding(FIELD_RECORD_FIELDS, number, id, owner),
                            row.recordFields())).stream().map(field -> new TurnReference.Field(field.name(),
                            field.value())).toList(), row.artifactVersion());
            if (row.artifact()) {
                found.add(new TurnReference(number, null, List.of(), 0, List.of(),
                        removedArtifacts.contains(row.artifactId()), row.tier(), cited));
                continue;
            }
            found.add(new TurnReference(number,
                    vault.decryptText(referenceBinding(FIELD_MATERIAL_NAME, number, id, owner), row.materialName()),
                    pathOf(vault.decrypt(referenceBinding(FIELD_SECTION_PATH, number, id, owner), row.sectionPath())),
                    row.page(), row.passageIds(), removedVersions.contains(row.versionId()), row.tier(), cited));
        }
        return List.copyOf(found);
    }

    private static List<String> pathOf(byte[] json) {
        List<String> path = new ArrayList<>();
        try {
            for (JsonNode part : JSON.readTree(json)) {
                path.add(part.asString());
            }
        } finally {
            Arrays.fill(json, (byte) 0);
        }
        return List.copyOf(path);
    }

    static Binding referenceBinding(String field, int number, UUID artifactId, UUID owner) {
        return new Binding(REFERENCE, field + ":" + number, artifactId, Objects.requireNonNull(owner, "owner"));
    }

    /** The content trimmed, null when blank or absent, or {@code request.invalid} naming it when it is too long. */
    private static String content(String typed) {
        if (typed == null) {
            return null;
        }
        String trimmed = typed.strip();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.codePointCount(0, trimmed.length()) > MAX_CONTENT) {
            throw new ApiException(ApiProblem.forStatus(400).withParams(Map.of("field", CONTENT, "min", 0,
                    "max", MAX_CONTENT)));
        }
        return trimmed;
    }

    static List<Field> fieldsOf(byte[] json) {
        List<Field> found = new ArrayList<>();
        try {
            JSON.readTree(json).forEach(field -> found.add(new Field(field.path("name").asString(),
                    field.path("value").asString())));
        } finally {
            Arrays.fill(json, (byte) 0);
        }
        return List.copyOf(found);
    }

    static byte[] fieldsJson(List<Field> fields) {
        ArrayNode array = JsonNodeFactory.instance.arrayNode();
        fields.forEach(field -> array.addObject().put("name", field.name()).put("value", field.value()));
        return JSON.writeValueAsBytes(array);
    }

    static Binding binding(String field, UUID artifactId, UUID owner) {
        return new Binding(ENTITY, field, artifactId, Objects.requireNonNull(owner, "owner"));
    }

    /** One transaction for a write and its checks: a problem thrown inside rolls everything back. */
    private <T> T writing(Supplier<T> write) {
        OwnerContext.require();
        return new TransactionTemplate(transactions.getObject()).execute(status -> write.get());
    }

    /** One read-only transaction for the reads of one answer, so they come from one session. */
    private <T> T reading(Supplier<T> read) {
        OwnerContext.require();
        TransactionTemplate template = new TransactionTemplate(transactions.getObject());
        template.setReadOnly(true);
        return template.execute(status -> read.get());
    }
}
