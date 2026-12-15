package io.github.gmshield.scope.service;

import io.github.gmshield.library.service.Library;
import io.github.gmshield.materials.service.ExtractedRecords;
import io.github.gmshield.materials.service.RecordTypeKeys;
import io.github.gmshield.materials.service.ScopeReads;
import io.github.gmshield.materials.service.TermMatches;
import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.shared.service.ApiProblem;
import io.github.gmshield.shared.service.OwnerContext;
import io.github.gmshield.vault.service.Vault;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * The one resolver of what a campaign may use (Story 2.2, AD-9). Everything here acts for the owner of the work
 * ({@link OwnerContext}), in one read transaction (the caller's, when there is one).
 *
 * <ul>
 *   <li>{@link #resolve}: a campaign of the owner and its {@link ScopeSettings} become a {@link ResolvedScope}. The
 *       campaign tier is the {@code ready} version of each material of the campaign; the system tier the {@code ready}
 *       version of each material that belongs to the campaign's game system (a version already in the campaign tier
 *       is left out of it); from Story 3.5 the other tier every other {@code ready} version of the owner (the
 *       materials of the GM's other campaigns, archived ones included, and other systems). A tier switched off has no
 *       source, and a material switched off ({@link ScopeSettings#materialsOff}) is left out of whichever tier it
 *       falls in. {@code pending} names the in-scope passages that are not
 *       indexed: their index change has not ended, or its job failed (they stay in the keyword fallback; the unended
 *       runs' passages come first). A campaign that is not found (unknown, or another owner's) is
 *       {@code request.not_found} (404). {@link #resolveSources} is the same without {@code pending} (not computed,
 *       empty), for the reads that check only sources and tiers: an answer's passages and references.</li>
 *   <li>{@link #indexing}: how many passages of the campaign's scope under {@code settings} are still waiting for
 *       search, over the same sources as {@link #resolve}: the distinct passages of the in-scope versions covered by
 *       an index change that has not ended. Counted, never read, and kept out of {@link #resolve} so a question is not
 *       slowed. Empty when nothing in scope is pending; an unknown campaign is {@code request.not_found} (404), as for
 *       {@link #resolve}. {@link #status} answers it with whether the scope has a source (an allowed source: a pending
 *       passage always belongs to one), and with the passages of the in-scope versions whose index change failed, and
 *       whether a retry remains ({@link IndexingFailure}; null when none failed), from the same one look-up of the
 *       sources; the line {@code scope.indexing} is at DEBUG, since the GM's notice asks for it every few seconds.</li>
 *   <li>{@link #passages}: passages by id within a resolved scope, decrypted and labelled with their tier, in the
 *       order asked, each once. Every id is checked first: when any is not a passage of an allowed source that is
 *       still {@code ready} (unknown, another owner's, of a version no longer {@code ready}, or out of every tier), the
 *       whole request is refused with {@value #REFUSED_CODE} (403) before anything is decrypted, and the refusal names
 *       no id.</li>
 *   <li>{@link #passageSections} (internal contract 1.39.0): for each of these passages, the section of its material it
 *       belongs to, as labelled passages in reading order, so a stat block cut into several passages is read whole.
 *       Every id is checked, and refused, as {@link #passages} does; what else a section holds is of the same version,
 *       so of the same allowed source.</li>
 *   <li>{@link #passageChapters} (internal contract 1.42.0): for each of these passages, the chapter of its material
 *       it belongs to, exactly as {@link #passageSections} but under the chapter's larger limits (40,000 code points,
 *       160 ordinals), so every step of a book's character creation is read together. Same checks, same refusals.</li>
 *   <li>{@link #questionInput} (Story 2.3): the input of an interactive job that carries a question, built from a
 *       resolved scope only: {@code {question, owner, modelKnowledge, tiers: [{tier, sources, pending}], tokenKey}}
 *       ({@code modelKnowledge}, Story 3.8: the scope's settings' switch, frozen with the turn), the tiers in
 *       order (campaign, system, then other from Story 3.5, each always present, a tier with no source with empty
 *       lists), {@code pending}
 *       the first {@value #MAX_PENDING} of the tier's pending passages in order (the worker reads them within a time
 *       budget; the total and how many were left out are logged as counts), and {@code tokenKey} Base64 of the
 *       owner's {@link Vault#ownerTokenKey}, whose buffer is zeroed once encoded. The question is 1 to
 *       {@value #MAX_QUESTION} characters (code points), else {@code IllegalArgumentException}. Provider, model and
 *       tier join it with Story 2.10.</li>
 *   <li>{@link #references} (Story 2.5): where cited passages stand within a resolved scope, in the order cited, each
 *       once. A citation is model output, so an id that is not a passage of an allowed source that is still
 *       {@code ready} (unknown, another owner's, out of scope) is dropped, never refused; the line carries the
 *       dropped count only. Each place carries the tier of its source in that scope (Story 3.7), so a reference
 *       keeps the tier it had when it was cited. No passage text is decrypted.</li>
 *   <li>{@link #removedVersions} (Story 2.5): which of these versions are removed for the owner (gone,
 *       {@code discarded}, pending removal, or of a material that is gone), so a stored reference shows as removed.</li>
 *   <li>{@link #referencePage} and {@link #referencePicture} (Story 2.7): one page of the version a source reference
 *       stored with a turn of the campaign names, and its picture: the ground "a source reference stored with a turn of
 *       that campaign" (AD-9), which the caller has checked against the turn. The campaign must be the owner's. The
 *       version is served even when a newer one was accepted since, never once it is removed
 *       ({@link #removedVersions}); any page from 1 to its page total, one per call. Empty for anything else.</li>
 *   <li>Story 3.5: {@link #members} lists the materials of every tier, whatever its switch, for the settings view
 *       ({@link CampaignScopes}); {@link #sourcePage} and {@link #sourcePicture} serve a page of an allowed source of a
 *       resolved scope, the ground "the current scope".</li>
 *   <li>Story 3.9 (search): {@link #resolve(UUID, ScopeSettings, ScopeFilter)} and
 *       {@link #resolveSources(UUID, ScopeSettings, ScopeFilter)} narrow the allowed sources by a {@link ScopeFilter}
 *       before anything else is read, so a narrowed scope's pending passages are those of its own sources and a filter
 *       never adds a source. {@link #searchInput} is {@link #questionInput}'s shape with {@code query} (1 to
 *       {@value #MAX_QUERY} code points) in place of {@code question}. {@link #results} reads search results within a
 *       resolved scope, in the order given, each once: an id that is not a passage of an allowed source still
 *       {@code ready} is dropped, never refused (a result stored earlier may have left the scope since); each carries
 *       its place, its material's name, its text and its tier.</li>
 *   <li>Story 4.3 part B (records in search): {@link #searchInput(ResolvedScope, String, String)} adds a record-type
 *       filter ({@code recordType}, a record type key) when the search has one. {@link #records} reads records by id
 *       within a resolved scope, in the order given, each once: a record whose version is not an allowed source still
 *       {@code ready} (unknown, another owner's, out of scope) is dropped, never refused; each carries its first page's
 *       place (the section path of its first passage there), the ids of its passages on that page, its type's key, its
 *       name and its tier; its line {@code scope.records_read} counts the ids asked, the records kept and the ids that
 *       are no allowed record ({@code notRecords}: a search's passage ids among them, or a record out of the scope).
 *       {@link #namedRecords} finds the records of a resolved scope whose name equals a query (an equality on a keyed
 *       fingerprint, {@link ExtractedRecords#named}), of one type when one is given, leaving out those of a records run
 *       not indexed yet ({@link ScopeReads#unindexedRecordRuns}), so a record is found by name only once the index can
 *       find it too; a record the worker returned (it is in the index, whatever its run says, for instance a run cut
 *       again by a reconcile) is never left out.</li>
 *   <li>Story 4.3 part C (records in answers): {@link #recordContents} reads records by id within a resolved scope with
 *       their names and fields, as {@link #passages} reads passages: in the order asked, each once, and the whole
 *       request refused with {@value #REFUSED_CODE} (403), before anything is decrypted, when any id is not a record of
 *       an allowed source still {@code ready}. {@link #citedRecords} reads an answer's cited records the same way, in
 *       one read, but drops (never refuses) an id that is not one, as {@link #references} drops a cited passage.</li>
 *   <li>Story 4.4 part B (approved record types): a record stores its type's key, and every read of records here
 *       ({@link #records}, {@link #namedRecords}, {@link #recordContents}, {@link #citedRecords}) keeps only those
 *       whose key is a record type of the campaign's system ({@link ResolvedScope#recordTypes}, read through
 *       {@link RecordTypeKeys} when the scope is resolved): in a system that never approved a type, its records stay
 *       passages, so a record id of another key is not a record of the scope ({@link #recordContents} refuses it).
 *       {@link #questionInput} and {@link #searchInput} carry those keys as {@code recordTypes}, and the worker filters
 *       the index's record points to them. A record-type filter may name any key ({@link #recordTypeKey}).</li>
 *   <li>Story 4.5 part B (a deleted record): no read here answers a record the GM deleted, except
 *       {@link #recordContents} (an answer's read of the records its search found), which still serves a deleted one
 *       whatever its index point ({@link ExtractedRecords.Reach#ALL}), so an answer whose search found the point (just
 *       before its removal, or a point written back later) does not fail; a cited one is dropped. {@link #deletedRecords} names the owner's deleted records among
 *       some ids, so a library search that finds one drops it instead of failing.</li>
 *   <li>Story 4.6 (term resolution): {@link #resolveTerms} matches a question's spans of 1 to 6 words against the
 *       campaign's system's ontology and the scope's record names ({@link TermMatches}), each an equality on a keyed
 *       fingerprint, and answers the record type keys, names and in-scope record ids it found ({@link ResolvedTerms}).
 *       No model, no text search, no definition.</li>
 *   <li>Story 5.1 part B (artifacts): when the campaign tier is on, {@link #resolve} also reads the ids of the
 *       campaign's artifacts ({@link CampaignArtifacts}, a port the {@code artifacts} module implements) into
 *       {@link ResolvedScope#artifacts}, never among its allowed sources. {@link #questionInput} alone lists them, after
 *       the campaign tier's sources; {@link #searchInput} never does, nor does any read of passages, of search results,
 *       of a records list, of names or of terms. {@link #recordContents} and {@link #citedRecords} read an id of that
 *       set through the port, as a campaign-tier record of the scope (page 1, no section path, its content handed as its
 *       last field by the job), when its type key is one of the campaign's system's; any other id as before. An artifact
 *       is found by a question only once its index job has ended, since the worker finds it through the index.
 *       {@link #status} counts the campaign's artifacts as a source when the campaign tier is on.</li>
 *   <li>Story 5.2 part B (a deleted artifact): the port never answers an artifact the GM deleted (deleting, its rows
 *       still being removed, or gone), so it leaves the campaign tier of every scope resolved from the delete's commit.
 *       An answer's later calls resolve its scope again, without it: {@link #recordContents} leaves out an id the port
 *       names deleted ({@link CampaignArtifacts#deleted}, deleting or gone) instead of refusing, and {@link
 *       #citedRecords} drops it as any id out of the scope, so that answer completes without it. {@link
 *       #removedArtifacts} names the artifacts among some ids that are deleting or gone, so a stored reference to one
 *       reads as removed.</li>
 *   <li>Story 5.5 part A (overrides): {@link #recordContents} and {@link #citedRecords} mark what an override links,
 *       from {@link CampaignOverrides} (a port the {@code knowledge} module implements), only when both sides are in the
 *       scope: an artifact of the scope names the record it overrides ({@link ScopedRecordContent#overrides}) when that
 *       record is in the scope's system tier, and a system-tier record names the artifact that overrides it
 *       ({@link ScopedRecordContent#overriddenBy}) when that artifact is one of the scope's (the campaign tier on). The
 *       scope stays the only decider; the worker copies these marks.</li>
 *   <li>Story 5.6 part A (a shared artifact): when the system tier is on, {@link #resolve} also reads the ids of the live
 *       artifacts of the owner's other campaigns shared into the campaign ({@link CampaignArtifacts#shared}) into
 *       {@link ResolvedScope#shared}, never among its allowed sources. {@link #questionInput} alone lists them, after
 *       the system tier's sources; {@link #recordContents} and {@link #citedRecords} read an id of that set through the
 *       port ({@link CampaignArtifacts#readShared}) as a system-tier record of the scope, as an own artifact is read;
 *       {@link #status} counts them as a source. Its overrides apply in its own campaign only: neither side of a mark
 *       is set for a shared artifact, since the port answers the marks of the campaign's own artifacts alone.
 *       {@link #removedArtifacts} counts an artifact shared into the campaign as live, whatever the tiers, until it is
 *       unshared or deleting. An artifact valid for its whole system (contract 1.99.0) is one shared into every other
 *       campaign of it, and the port answers it so: the scope never tells the two apart.</li>
 * </ul>
 *
 * Lines carry ids and counts, never a text, a section title or a question.
 */
@Service
public class Scopes {

    public static final String CATEGORY = "scope";
    static final String REFUSED_CODE = "scope.passage_refused";
    static final ApiProblem PASSAGE_REFUSED = ApiProblem.of(403, CATEGORY, "passage_refused",
            "Passage outside the scope");
    /** The longest question, in characters (code points). */
    public static final int MAX_QUESTION = 4000;
    /** The longest search query, in characters (code points) (Story 3.9). */
    public static final int MAX_QUERY = 500;
    /**
     * The most pending passages of a tier a question input lists, in order: the worker reads no more, and reads them a
     * page at a time within its time budget.
     */
    public static final int MAX_PENDING = 5_000;
    /** The most records a question's term resolution names (Story 4.6). */
    public static final int MAX_TERM_RECORDS = 100;
    /** The most code points of a checked rule's name (Story 7.5 part A), an artifact's name's limit. */
    public static final int MAX_RULE_NAME = 200;
    /** The most code points of a checked rule's text (Story 7.5 part A): its fields and content as one text. */
    public static final int MAX_RULE_CONTENT = 24_000;
    /**
     * The most records a term resolution's records query reads before the scope leaves out those it cannot place and
     * the first {@value #MAX_TERM_RECORDS} are kept, campaign tier first.
     */
    static final int TERM_RECORDS_READ = 1_000;
    private static final Logger log = LoggerFactory.getLogger(Scopes.class);

    private final Library library;
    private final ScopeReads reads;
    private final ExtractedRecords records;
    private final RecordTypeKeys recordTypeKeys;
    private final TermMatches termMatches;
    private final CampaignArtifacts artifacts;
    private final CampaignOverrides overridesOf;
    private final Vault vault;
    private final ObjectProvider<PlatformTransactionManager> transactions;

    Scopes(Library library, ScopeReads reads, ExtractedRecords records, RecordTypeKeys recordTypeKeys,
           TermMatches termMatches, CampaignArtifacts artifacts, CampaignOverrides overridesOf, Vault vault,
           ObjectProvider<PlatformTransactionManager> transactions) {
        this.library = library;
        this.reads = reads;
        this.records = records;
        this.recordTypeKeys = recordTypeKeys;
        this.termMatches = termMatches;
        this.artifacts = artifacts;
        this.overridesOf = overridesOf;
        this.vault = vault;
        this.transactions = transactions;
    }

    /** The owner's campaign's scope under {@code settings}, as the class says. */
    public ResolvedScope resolve(UUID campaignId, ScopeSettings settings) {
        return resolve(campaignId, settings, true);
    }

    /**
     * The owner's campaign's scope under {@code settings} without its pending passages: the same sources and tiers, and
     * the same refusals, as {@link #resolve}, but {@code pending} is not computed (empty), so no pending passage id is
     * read. For reads that check only the allowed sources and tiers ({@link #passages}, {@link #references}), never for
     * a {@link #questionInput}.
     */
    public ResolvedScope resolveSources(UUID campaignId, ScopeSettings settings) {
        return resolve(campaignId, settings, ScopeFilter.NONE, false);
    }

    /**
     * {@link #resolve(UUID, ScopeSettings)} narrowed by {@code filter} (Story 3.9): only the allowed sources the filter
     * keeps, and only their pending passages.
     */
    public ResolvedScope resolve(UUID campaignId, ScopeSettings settings, ScopeFilter filter) {
        return resolve(campaignId, settings, filter, true);
    }

    /** {@link #resolveSources(UUID, ScopeSettings)} narrowed by {@code filter} (Story 3.9). */
    public ResolvedScope resolveSources(UUID campaignId, ScopeSettings settings, ScopeFilter filter) {
        return resolve(campaignId, settings, filter, false);
    }

    private ResolvedScope resolve(UUID campaignId, ScopeSettings settings, boolean withPending) {
        return resolve(campaignId, settings, ScopeFilter.NONE, withPending);
    }

    private ResolvedScope resolve(UUID campaignId, ScopeSettings settings, ScopeFilter filter, boolean withPending) {
        Objects.requireNonNull(settings, "settings");
        Objects.requireNonNull(filter, "filter");
        UUID owner = OwnerContext.require();
        return reading(() -> {
            Library.Campaign campaign = campaignOf(campaignId);
            Optional<Library.SampleSource> sample = sampleOf(campaign);
            Map<Tier, List<ScopeReads.ReadySource>> allowed = narrowed(allowed(campaign, settings, sample), filter);
            Map<Tier, List<UUID>> sources = new EnumMap<>(Tier.class);
            Map<Tier, List<UUID>> pending = new EnumMap<>(Tier.class);
            Map<UUID, UUID> materialOf = new HashMap<>();
            for (Tier tier : Tier.values()) {
                List<UUID> ids = allowed.get(tier).stream().map(ScopeReads.ReadySource::versionId).toList();
                allowed.get(tier).forEach(source -> materialOf.put(source.versionId(), source.materialId()));
                sources.put(tier, ids);
                // Story 10.4: a sample campaign's system tier is the reserved owner's, read under that owner.
                Optional<Library.SampleSource> tierSample = tier == Tier.SYSTEM ? sample : Optional.empty();
                pending.put(tier, !withPending ? List.of() : tierSample
                        .map(source -> sampleReading(source.ownerId(), () -> pendingOf(ids))).orElseGet(() -> pendingOf(ids)));
            }
            // Story 5.1 part B: the campaign's artifacts, with the campaign tier only; never an allowed source.
            Set<UUID> ofCampaign = settings.on(Tier.CAMPAIGN) ? artifacts.ids(campaign.id()) : Set.of();
            // Story 5.6 part A: the artifacts shared into the campaign, with the system tier only; never one of its own.
            Set<UUID> shared = settings.on(Tier.SYSTEM) ? sharedOnly(campaign.id(), ofCampaign) : Set.of();
            ResolvedScope scope = new ResolvedScope(owner, campaign.id(), settings, sources, pending, materialOf,
                    recordTypesOf(campaign, sample), ofCampaign, shared,
                    sample.map(Library.SampleSource::ownerId).orElse(null));
            log.atInfo().addKeyValue("ownerId", owner).addKeyValue("campaignId", campaign.id())
                    .addKeyValue("campaignSources", sources.get(Tier.CAMPAIGN).size())
                    .addKeyValue("artifacts", ofCampaign.size())
                    .addKeyValue("shared", shared.size())
                    .addKeyValue("systemSources", sources.get(Tier.SYSTEM).size())
                    .addKeyValue("otherSources", sources.get(Tier.OTHER).size())
                    .addKeyValue("materialsOff", settings.materialsOff().size())
                    .addKeyValue("pending", scope.pending().size())
                    .addKeyValue("pendingRead", withPending)
                    .addKeyValue("sample", sample.isPresent())
                    .addKeyValue("filtered", !ScopeFilter.NONE.equals(filter)).log("scope.resolved");
            return scope;
        });
    }

    /** How many passages of the owner's campaign's scope under {@code settings} wait for search, as the class says. */
    public Optional<Indexing> indexing(UUID campaignId, ScopeSettings settings) {
        return Optional.ofNullable(status(campaignId, settings).indexing());
    }

    /**
     * Whether the owner's campaign's scope under {@code settings} has a source, how many of its passages wait for
     * search, and how many could not be prepared for search, from one look-up of its sources and without reading a
     * pending passage's id ({@link #indexing}).
     */
    public ScopeStatus status(UUID campaignId, ScopeSettings settings) {
        Objects.requireNonNull(settings, "settings");
        UUID owner = OwnerContext.require();
        return reading(() -> {
            Library.Campaign campaign = campaignOf(campaignId);
            Optional<Library.SampleSource> sample = sampleOf(campaign);
            List<UUID> sources = new ArrayList<>();
            List<UUID> sampleSources = new ArrayList<>();
            allowed(campaign, settings, sample).forEach((tier, members) -> members.forEach(source ->
                    (tier == Tier.SYSTEM && sample.isPresent() ? sampleSources : sources).add(source.versionId())));
            Indexing indexing = indexingOf(sources, sampleSources, sample);
            IndexingFailure failed = failureOf(sources, sampleSources, sample);
            // Story 5.1 part B: a campaign whose only sources are its artifacts has sources too; from Story 5.6 part A
            // one whose only sources are artifacts shared into it as well.
            boolean hasSources = !sources.isEmpty() || !sampleSources.isEmpty()
                    || settings.on(Tier.CAMPAIGN) && !artifacts.ids(campaign.id()).isEmpty()
                    || settings.on(Tier.SYSTEM) && !artifacts.shared(campaign.id()).isEmpty();
            log.atDebug().addKeyValue("ownerId", owner).addKeyValue("campaignId", campaign.id())
                    .addKeyValue("sources", sources.size()).addKeyValue("hasSources", hasSources)
                    .addKeyValue("remaining", indexing == null ? 0 : indexing.remaining())
                    .addKeyValue("failed", failed == null ? 0 : failed.passages())
                    .addKeyValue("retrying", failed != null && failed.retrying()).log("scope.indexing");
            return new ScopeStatus(hasSources, indexing, failed);
        });
    }

    /**
     * The ids of the live artifacts shared into the campaign (Story 5.6 part A), never one of {@code own}: an artifact
     * is shared only into another campaign, so this only keeps a broken row out. Runs in the caller's transaction.
     */
    private Set<UUID> sharedOnly(UUID campaignId, Set<UUID> own) {
        Set<UUID> shared = artifacts.shared(campaignId);
        return own.isEmpty() ? shared : shared.stream().filter(id -> !own.contains(id))
                .collect(Collectors.toUnmodifiableSet());
    }

    /**
     * The sample library's reserved owner and system (Story 10.4) when the campaign is a sample one and the library is
     * set up; empty otherwise, and a sample campaign's system tier then has no source. Runs in the caller's transaction.
     */
    private Optional<Library.SampleSource> sampleOf(Library.Campaign campaign) {
        return campaign.system().sample() ? library.sampleSource() : Optional.empty();
    }

    /**
     * {@code read} as the sample library's reserved owner (Story 10.4), in a read-only transaction of its own: the
     * caller's session stays the asker's, and this one is the reserved owner's alone. The one way scope reads another
     * owner's rows.
     */
    private <T> T sampleReading(UUID sampleOwner, Supplier<T> read) {
        return OwnerContext.callAsSampleOwner(sampleOwner, () -> {
            TransactionTemplate template = new TransactionTemplate(transactions.getObject());
            template.setReadOnly(true);
            template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            return Objects.requireNonNull(template.execute(status -> read.get()), "scope.sample_read");
        });
    }

    /** {@link #sampleReading} under the scope's reserved owner; empty (never read) for a scope that has none. */
    private <T> Optional<T> sampleReading(ResolvedScope scope, Supplier<T> read) {
        return scope.sampleOwner().map(owner -> sampleReading(owner, read));
    }

    /**
     * The record type keys of the campaign's system; for a sample campaign (Story 10.4) also those of the sample
     * library's system, read under the reserved owner.
     */
    private Set<String> recordTypesOf(Library.Campaign campaign, Optional<Library.SampleSource> sample) {
        Set<String> keys = new HashSet<>(recordTypeKeys.keysOf(campaign.system().id()));
        sample.ifPresent(source -> keys.addAll(sampleReading(source.ownerId(),
                () -> recordTypeKeys.keysOf(source.systemId()))));
        return Set.copyOf(keys);
    }

    /** How many passages of these sources wait for search, the reserved owner's counted under that owner. */
    private Indexing indexingOf(List<UUID> sources, List<UUID> sampleSources, Optional<Library.SampleSource> sample) {
        int remaining = sources.isEmpty() ? 0 : reads.indexing(sources).map(ScopeReads.Indexing::remaining).orElse(0);
        if (!sampleSources.isEmpty() && sample.isPresent()) {
            remaining += sampleReading(sample.get().ownerId(), () -> reads.indexing(sampleSources))
                    .map(ScopeReads.Indexing::remaining).orElse(0);
        }
        return remaining == 0 ? null : new Indexing(remaining);
    }

    /** How many passages of these sources could not be prepared for search, as {@link #indexingOf} counts. */
    private IndexingFailure failureOf(List<UUID> sources, List<UUID> sampleSources,
                                      Optional<Library.SampleSource> sample) {
        Optional<ScopeReads.IndexingFailure> own = sources.isEmpty() ? Optional.empty() : reads.failed(sources);
        Optional<ScopeReads.IndexingFailure> ofSample = sampleSources.isEmpty() || sample.isEmpty() ? Optional.empty()
                : sampleReading(sample.get().ownerId(), () -> reads.failed(sampleSources));
        int passages = own.map(ScopeReads.IndexingFailure::passages).orElse(0)
                + ofSample.map(ScopeReads.IndexingFailure::passages).orElse(0);
        boolean retrying = own.map(ScopeReads.IndexingFailure::retrying).orElse(false)
                || ofSample.map(ScopeReads.IndexingFailure::retrying).orElse(false);
        return passages == 0 ? null : new IndexingFailure(passages, retrying);
    }

    /** The owner's campaign with this id; {@code request.not_found} (404) for an unknown one or another owner's. */
    private Library.Campaign campaignOf(UUID campaignId) {
        Optional<Library.Campaign> found = campaignId == null ? Optional.empty() : library.campaign(campaignId);
        if (found.isEmpty()) {
            log.atInfo().addKeyValue("campaignId", campaignId).addKeyValue("reason", "request.not_found")
                    .log("scope.campaign_not_found");
            throw new ApiException(ApiProblem.forStatus(404));
        }
        return found.get();
    }

    /**
     * The members of each tier, whatever its switch (Story 3.5): the campaign tier the {@code ready} versions of the
     * campaign's materials; the system tier those of its system's materials, minus the campaign tier's when
     * {@code campaignOn} (with the campaign tier off, a version of both stays in the system tier, as before Story 3.5);
     * the other tier (read only when {@code withOther}, else empty) every other {@code ready} version of the owner,
     * never one of the campaign's or its system's. Each oldest first.
     */
    private Map<Tier, List<ScopeReads.ReadySource>> members(Library.Campaign campaign, boolean withOther,
                                                            boolean campaignOn, Optional<Library.SampleSource> sample) {
        Map<Tier, List<ScopeReads.ReadySource>> members = new EnumMap<>(Tier.class);
        List<ScopeReads.ReadySource> ofCampaign = reads.readySourcesOfCampaign(campaign.id());
        Set<UUID> inCampaign = new HashSet<>();
        ofCampaign.forEach(source -> inCampaign.add(source.versionId()));
        // Story 10.4: a sample campaign's system tier is the sample library's system, read under its reserved owner (a
        // sample system holds nothing of the asker's); none while the library is not set up.
        List<ScopeReads.ReadySource> systemSources = campaign.system().sample()
                ? sample.map(source -> sampleReading(source.ownerId(), () -> reads.readySourcesOfSystem(source.systemId())))
                        .orElse(List.of())
                : reads.readySourcesOfSystem(campaign.system().id());
        List<ScopeReads.ReadySource> ofSystem = systemSources.stream()
                .filter(source -> !campaignOn || !inCampaign.contains(source.versionId())).toList();
        Set<UUID> taken = new HashSet<>(inCampaign);
        ofSystem.forEach(source -> taken.add(source.versionId()));
        List<ScopeReads.ReadySource> other = withOther
                ? reads.readySourcesOfOwner().stream().filter(source -> taken.add(source.versionId())).toList()
                : List.of();
        members.put(Tier.CAMPAIGN, ofCampaign);
        members.put(Tier.SYSTEM, ofSystem);
        members.put(Tier.OTHER, other);
        return members;
    }

    /**
     * The allowed sources of each tier under {@code settings}: a tier switched off has none, and a material switched off
     * is left out.
     */
    private Map<Tier, List<ScopeReads.ReadySource>> allowed(Library.Campaign campaign, ScopeSettings settings,
                                                            Optional<Library.SampleSource> sample) {
        Map<Tier, List<ScopeReads.ReadySource>> allowed = new EnumMap<>(Tier.class);
        members(campaign, settings.otherTier(), settings.campaignTier(), sample).forEach((tier, members) ->
                allowed.put(tier, settings.on(tier)
                        ? members.stream().filter(source -> settings.materialOn(source.materialId())).toList()
                        : List.of()));
        return allowed;
    }

    /** The allowed sources the filter keeps, by tier (Story 3.9): never one more. */
    private static Map<Tier, List<ScopeReads.ReadySource>> narrowed(Map<Tier, List<ScopeReads.ReadySource>> allowed,
                                                                   ScopeFilter filter) {
        if (ScopeFilter.NONE.equals(filter)) {
            return allowed;
        }
        Map<Tier, List<ScopeReads.ReadySource>> kept = new EnumMap<>(Tier.class);
        allowed.forEach((tier, sources) -> kept.put(tier, sources.stream()
                .filter(source -> filter.keeps(tier, source.materialId())).toList()));
        return kept;
    }

    /**
     * A material of a campaign's scope (Story 3.5): its id, its name and its tier; when it was added and where it
     * belongs (null when it belongs nowhere, or its every place is being deleted).
     */
    record Member(UUID materialId, String name, Tier tier, java.time.Instant addedAt, MaterialPlace place) {
        @Override
        public String toString() {
            return "Member[materialId=" + materialId + ", tier=" + tier + "]";
        }
    }

    /**
     * The materials of every tier of the owner's campaign, whatever the tier's switch (Story 3.5), each once: in tier
     * order, then newest first. Each has a {@code ready} version. An unknown campaign is {@code request.not_found}.
     */
    List<Member> members(UUID campaignId) {
        OwnerContext.require();
        return reading(() -> {
            Library.Campaign campaign = campaignOf(campaignId);
            Optional<Library.SampleSource> sample = sampleOf(campaign);
            Map<Tier, List<ScopeReads.ReadySource>> members = members(campaign, true, true, sample);
            Map<UUID, Tier> tierOf = new LinkedHashMap<>();
            for (Tier tier : Tier.values()) {
                members.get(tier).forEach(source -> tierOf.putIfAbsent(source.materialId(), tier));
            }
            Comparator<ScopeReads.MaterialLabel> newest = Comparator.comparing(ScopeReads.MaterialLabel::createdAt,
                    Comparator.nullsLast(Comparator.reverseOrder()))
                    .thenComparing(ScopeReads.MaterialLabel::id, Comparator.reverseOrder());
            List<ScopeReads.MaterialLabel> labels = new ArrayList<>(reads.materialLabels(tierOf.keySet(),
                    campaign.system().id()));
            // Story 10.4: the sample library's materials are named, and placed, under its reserved owner.
            sample.ifPresent(source -> {
                Set<UUID> sampleMaterials = new HashSet<>();
                members.get(Tier.SYSTEM).forEach(member -> sampleMaterials.add(member.materialId()));
                if (!sampleMaterials.isEmpty()) {
                    labels.addAll(sampleReading(source.ownerId(),
                            () -> reads.materialLabels(sampleMaterials, source.systemId())));
                }
            });
            return labels.stream()
                    .sorted(Comparator.comparing((ScopeReads.MaterialLabel label) -> tierOf.get(label.id()))
                            .thenComparing(newest))
                    .map(label -> new Member(label.id(), label.name(), tierOf.get(label.id()), label.createdAt(),
                            placeOf(label.place()))).toList();
        });
    }

    private static MaterialPlace placeOf(ScopeReads.PlaceLabel place) {
        return place == null ? null
                : new MaterialPlace(place.campaign() ? MaterialPlace.Kind.CAMPAIGN : MaterialPlace.Kind.SYSTEM,
                        place.name());
    }

    /** Page {@code page} of an allowed source of {@code scope} (Story 3.5: the ground "the current scope"), else empty. */
    Optional<SourcePage> sourcePage(ResolvedScope scope, UUID versionId, int page) {
        requireOwner(scope);
        Supplier<Optional<SourcePage>> read = () -> scope.materialOf(versionId)
                .flatMap(material -> reads.versionPage(material, versionId, page)).map(Scopes::page);
        // Story 10.4: a page of the sample library is read under its reserved owner.
        return scope.sampleSources().contains(versionId) ? sampleReading(scope, read).orElseThrow() : reading(read);
    }

    /** The picture of that page, as {@link #sourcePage} finds it; empty also for a page with no picture. */
    Optional<SourcePicture> sourcePicture(ResolvedScope scope, UUID versionId, int page) {
        requireOwner(scope);
        Supplier<Optional<SourcePicture>> read = () -> scope.materialOf(versionId)
                .flatMap(material -> reads.versionPicture(material, versionId, page)).map(Scopes::picture);
        return scope.sampleSources().contains(versionId) ? sampleReading(scope, read).orElseThrow() : reading(read);
    }

    private static void requireOwner(ResolvedScope scope) {
        if (!OwnerContext.require().equals(scope.ownerId())) {
            throw new IllegalStateException("scope.owner_mismatch");
        }
    }

    /** The passages with these ids within {@code scope}, as the class says. */
    public List<ScopedPassage> passages(ResolvedScope scope, List<UUID> ids) {
        Objects.requireNonNull(scope, "scope");
        Objects.requireNonNull(ids, "ids");
        UUID owner = OwnerContext.require();
        if (!owner.equals(scope.ownerId()) || ids.stream().anyMatch(Objects::isNull)) {
            throw refused(scope, ids.size());
        }
        Optional<List<ScopeReads.Passage>> read = checkedOf(scope, ids, reads::passages, ScopeReads.Passage::id);
        if (read.isEmpty()) {
            throw refused(scope, ids.size());
        }
        List<ScopedPassage> passages = read.get().stream().map(passage -> scoped(scope, passage)).toList();
        log.atInfo().addKeyValue("campaignId", scope.campaignId()).addKeyValue("requested", ids.size())
                .addKeyValue("passages", passages.size()).log("scope.passages_read");
        return passages;
    }

    private static ScopedPassage scoped(ResolvedScope scope, ScopeReads.Passage passage) {
        return new ScopedPassage(passage.id(),
                scope.tierOf(passage.versionId()).orElseThrow(() -> new IllegalStateException("scope.tier_missing")),
                passage.text(), passage.sectionPath(), passage.page());
    }

    /** The sections of the passages with these ids within {@code scope}, as the class says. */
    public List<ScopedSection> passageSections(ResolvedScope scope, List<UUID> ids) {
        return runsOf(scope, ids, reads::sections, "sections", "scope.passage_sections_read");
    }

    /** The chapters of the passages with these ids within {@code scope}, as the class says. */
    public List<ScopedSection> passageChapters(ResolvedScope scope, List<UUID> ids) {
        return runsOf(scope, ids, reads::chapters, "chapters", "scope.passage_chapters_read");
    }

    /**
     * {@link #passageSections} or {@link #passageChapters}: {@code read} of these ids within {@code scope}, checked and
     * refused as {@link #passages} is; the line {@code line} counts the runs under {@code counted}, and the distinct
     * passages they hold.
     */
    private List<ScopedSection> runsOf(ResolvedScope scope, List<UUID> ids,
                                       BiFunction<List<UUID>, Set<UUID>, Optional<List<ScopeReads.Section>>> read,
                                       String counted, String line) {
        Objects.requireNonNull(scope, "scope");
        Objects.requireNonNull(ids, "ids");
        UUID owner = OwnerContext.require();
        if (!owner.equals(scope.ownerId()) || ids.stream().anyMatch(Objects::isNull)) {
            throw refused(scope, ids.size());
        }
        Optional<List<ScopeReads.Section>> runs = checkedOf(scope, ids, read, ScopeReads.Section::id);
        if (runs.isEmpty()) {
            throw refused(scope, ids.size());
        }
        List<ScopedSection> sections = runs.get().stream().map(section -> new ScopedSection(section.id(),
                section.passages().stream().map(passage -> scoped(scope, passage)).toList())).toList();
        log.atInfo().addKeyValue("campaignId", scope.campaignId()).addKeyValue("requested", ids.size())
                .addKeyValue(counted, sections.size()).addKeyValue("passages", sections.stream()
                        .flatMap(section -> section.passages().stream()).map(ScopedPassage::id).distinct().count())
                .log(line);
        return sections;
    }

    /** Where the cited passages with these ids stand within {@code scope}, as the class says. */
    public List<CitedPlace> references(ResolvedScope scope, List<UUID> ids) {
        Objects.requireNonNull(scope, "scope");
        Objects.requireNonNull(ids, "ids");
        if (!OwnerContext.require().equals(scope.ownerId())) {
            throw new IllegalStateException("scope.owner_mismatch");
        }
        List<UUID> cited = ids.stream().filter(Objects::nonNull).distinct().toList();
        List<CitedPlace> places = ordered(cited, ofBoth(scope, view -> reads.places(cited, view.allowedSources())),
                ScopeReads.Place::passageId).stream()
                .map(place -> new CitedPlace(place.passageId(), place.versionId(), place.materialId(),
                        place.materialName(), place.sectionPath(), place.page(), scope.tierOf(place.versionId())
                        .orElseThrow(() -> new IllegalStateException("scope.tier_missing")))).toList();
        log.atInfo().addKeyValue("campaignId", scope.campaignId()).addKeyValue("cited", cited.size())
                .addKeyValue("kept", places.size()).addKeyValue("dropped", cited.size() - places.size())
                .log("scope.references_read");
        return places;
    }

    /** The search results with these ids within {@code scope}, as the class says (Story 3.9). */
    public List<ScopedResult> results(ResolvedScope scope, List<UUID> ids) {
        Objects.requireNonNull(scope, "scope");
        Objects.requireNonNull(ids, "ids");
        if (!OwnerContext.require().equals(scope.ownerId())) {
            throw new IllegalStateException("scope.owner_mismatch");
        }
        List<UUID> wanted = ids.stream().filter(Objects::nonNull).distinct().toList();
        Set<UUID> allowed = scope.allowedSources();
        List<ScopedResult> results = wanted.isEmpty() || allowed.isEmpty() ? List.of() : ordered(wanted, ofBoth(scope,
                view -> {
            List<ScopeReads.Place> places = reads.places(wanted, allowed);
            // Every place left is a passage of an allowed source still ready, in this transaction: its text reads.
            Map<UUID, ScopeReads.Passage> texts = new HashMap<>();
            reads.passages(places.stream().map(ScopeReads.Place::passageId).toList(), allowed)
                    .orElseThrow(() -> new IllegalStateException("scope.result_unreadable"))
                    .forEach(passage -> texts.put(passage.id(), passage));
            return places.stream().map(place -> new ScopedResult(place.passageId(), place.versionId(),
                    place.materialId(), place.materialName(), place.sectionPath(), place.page(),
                    texts.get(place.passageId()).text(), scope.tierOf(place.versionId())
                    .orElseThrow(() -> new IllegalStateException("scope.tier_missing")))).toList();
        }), ScopedResult::passageId);
        log.atInfo().addKeyValue("campaignId", scope.campaignId()).addKeyValue("requested", wanted.size())
                .addKeyValue("kept", results.size()).addKeyValue("dropped", wanted.size() - results.size())
                .log("scope.results_read");
        return results;
    }

    /** The records with these ids within {@code scope}, as the class says (Story 4.3 part B). */
    public List<ScopedRecord> records(ResolvedScope scope, List<UUID> ids) {
        Objects.requireNonNull(scope, "scope");
        Objects.requireNonNull(ids, "ids");
        requireOwner(scope);
        List<UUID> wanted = ids.stream().filter(Objects::nonNull).distinct().toList();
        List<ScopedRecord> found = wanted.isEmpty() || scope.allowedSources().isEmpty() ? List.of()
                : ordered(wanted, ofBoth(scope, view -> placed(view, records.located(wanted))), ScopedRecord::recordId);
        log.atInfo().addKeyValue("campaignId", scope.campaignId()).addKeyValue("requested", wanted.size())
                .addKeyValue("records", found.size()).addKeyValue("notRecords", wanted.size() - found.size())
                .log("scope.records_read");
        return found;
    }

    /**
     * The ids among {@code ids} of the owner's records the GM deleted (Story 4.5 part B), whatever the scope: a library
     * search drops them from what its worker found. Nothing is decrypted.
     */
    public Set<UUID> deletedRecords(ResolvedScope scope, Collection<UUID> ids) {
        Objects.requireNonNull(scope, "scope");
        Objects.requireNonNull(ids, "ids");
        requireOwner(scope);
        Set<UUID> deleted = ids.isEmpty() ? Set.of() : reading(() -> records.deleted(ids));
        log.atInfo().addKeyValue("campaignId", scope.campaignId()).addKeyValue("requested", ids.size())
                .addKeyValue("deleted", deleted.size()).log("scope.deleted_records_read");
        return deleted;
    }

    /**
     * The records of {@code scope} whose name equals {@code name}, of the type key {@code recordType} when it is not
     * null, as the class says (Story 4.3 part B); by id. A record among {@code returned} (the ids the worker found) is
     * kept even when its records run is not indexed.
     */
    public List<ScopedRecord> namedRecords(ResolvedScope scope, String name, String recordType,
                                           Collection<UUID> returned) {
        Objects.requireNonNull(scope, "scope");
        requireOwner(scope);
        Set<UUID> allowed = scope.allowedSources();
        if (name == null || name.isBlank() || allowed.isEmpty()) {
            return List.of();
        }
        int[] unindexed = {0};
        List<ScopedRecord> found = ofBoth(scope, view -> {
            List<ExtractedRecords.Located> named = records.named(allowed, name).stream()
                    .filter(record -> recordType == null || recordType.equals(record.type())).toList();
            List<ScopeReads.RecordRun> runs = reads.unindexedRecordRuns(named.stream()
                    .map(ExtractedRecords.Located::versionId).distinct().toList());
            Set<UUID> byWorker = Set.copyOf(returned);
            List<ExtractedRecords.Located> indexed = named.stream().filter(record -> byWorker.contains(record.id())
                    || runs.stream().noneMatch(run -> run.covers(record.versionId(), record.firstPage()))).toList();
            unindexed[0] += named.size() - indexed.size();
            return placed(view, indexed);
        });
        log.atInfo().addKeyValue("campaignId", scope.campaignId()).addKeyValue("found", found.size())
                .addKeyValue("unindexed", unindexed[0]).addKeyValue("recordType", loggedType(recordType))
                .log("scope.named_records_read");
        return found;
    }

    /**
     * The records with these ids within {@code scope}, with their names and fields, as the class says (Story 4.3 part
     * C): every id is checked first, and when any is not a record of an allowed source still {@code ready} (unknown,
     * another owner's, of a version no longer {@code ready}, or out of every tier), the whole request is refused with
     * {@value #REFUSED_CODE} (403) before anything is decrypted, and the refusal names no id.
     */
    public List<ScopedRecordContent> recordContents(ResolvedScope scope, List<UUID> ids) {
        Objects.requireNonNull(scope, "scope");
        Objects.requireNonNull(ids, "ids");
        if (!OwnerContext.require().equals(scope.ownerId()) || ids.stream().anyMatch(Objects::isNull)) {
            throw refused(scope, ids.size());
        }
        List<UUID> wanted = ids.stream().distinct().toList();
        Optional<List<ScopedRecordContent>> read = wanted.isEmpty() ? Optional.of(List.of())
                : contentsOf(scope, wanted, true);
        if (read.isEmpty()) {
            throw refused(scope, ids.size());
        }
        log.atInfo().addKeyValue("campaignId", scope.campaignId()).addKeyValue("requested", ids.size())
                .addKeyValue("records", read.get().size()).log("scope.record_contents_read");
        return read.get();
    }

    /**
     * The cited records with these ids within {@code scope}, with their names and fields (Story 4.3 part C, an answer's
     * references): as {@link #recordContents}, but a citation is model output, so an id that is not a record of an
     * allowed source still {@code ready} (unknown, another owner's, out of scope, or gone since it was handed) is
     * dropped, never refused, in one read; the line carries the dropped count only.
     */
    public List<ScopedRecordContent> citedRecords(ResolvedScope scope, List<UUID> ids) {
        Objects.requireNonNull(scope, "scope");
        Objects.requireNonNull(ids, "ids");
        requireOwner(scope);
        List<UUID> wanted = ids.stream().filter(Objects::nonNull).distinct().toList();
        List<ScopedRecordContent> found = wanted.isEmpty()
                || scope.allowedSources().isEmpty() && scope.artifacts().isEmpty() && scope.shared().isEmpty()
                ? List.of()
                : contentsOf(scope, wanted, false).orElseThrow();
        log.atInfo().addKeyValue("campaignId", scope.campaignId()).addKeyValue("cited", wanted.size())
                .addKeyValue("kept", found.size()).addKeyValue("dropped", wanted.size() - found.size())
                .log("scope.cited_records_read");
        return found;
    }

    /**
     * A question's terms resolved within {@code scope} (Story 4.6, internal contract 1.23.0): the question's spans
     * ({@link TermSpans}: 1 to {@value TermSpans#MAX_WORDS} contiguous words in their unique form) matched against what
     * the campaign's system's ontology holds ({@link TermMatches#ontology}: the core types' names in pt-BR and en, the
     * approved types' names, the terms' names and aliases) and against the names of the scope's records
     * ({@link TermMatches#records}), each an equality on a keyed fingerprint. The record type keys are those of the
     * campaign's system ({@link ResolvedScope#recordTypes}); the records are those of an allowed source still
     * {@code ready}, of one of those keys, placed as {@link #records} places them, campaign tier first, then system, then
     * other, each by id, at most {@value #MAX_TERM_RECORDS}; the names are the matched terms' names and aliases, then the
     * records' names, each once. A record the GM deleted is never named. Its line {@code scope.terms_resolved} carries
     * counts only.
     */
    public ResolvedTerms resolveTerms(ResolvedScope scope, String question) {
        Objects.requireNonNull(scope, "scope");
        Objects.requireNonNull(question, "question");
        requireOwner(scope);
        List<String> spans = TermSpans.of(question);
        ResolvedTerms resolved = spans.isEmpty() ? ResolvedTerms.NONE : termsOf(scope, spans);
        log.atInfo().addKeyValue("campaignId", scope.campaignId()).addKeyValue("spans", spans.size())
                .addKeyValue("recordTypes", resolved.recordTypes().size())
                .addKeyValue("names", resolved.names().size()).addKeyValue("records", resolved.records().size())
                .log("scope.terms_resolved");
        return resolved;
    }

    /**
     * {@link #resolveTerms}' reads: the ontology of the campaign's system and the scope's records, and (Story 10.4) for
     * a sample campaign also the ontology of the sample library's system and its records, read under the reserved owner
     * apart; the records of both together, campaign tier first, then by id, at most {@value #MAX_TERM_RECORDS}.
     */
    private ResolvedTerms termsOf(ResolvedScope scope, List<String> spans) {
        Set<String> keys = scope.recordTypes();
        TermsRead own = reading(() -> {
            Library.Campaign campaign = campaignOf(scope.campaignId());
            Optional<UUID> sampleSystem = scope.sampleOwner().isEmpty() ? Optional.empty()
                    : library.sampleSource().map(Library.SampleSource::systemId);
            return new TermsRead(termMatches.ontology(campaign.system().id(), spans), termRecordsOf(scope, keys, spans),
                    sampleSystem);
        });
        List<String> ontologyNames = new ArrayList<>(own.ontology().names());
        Set<String> types = new java.util.TreeSet<>(own.ontology().recordTypes());
        List<ScopedRecord> named = new ArrayList<>(own.records());
        Optional<UUID> sampleSystem = own.sampleSystem();
        Optional<UUID> sampleOwner = scope.sampleOwner();
        if (sampleSystem.isPresent() && sampleOwner.isPresent()) {
            UUID system = sampleSystem.get();
            ResolvedScope view = scope.sampleView();
            TermsRead ofSample = sampleReading(sampleOwner.get(), () -> new TermsRead(
                    termMatches.ontology(system, spans), termRecordsOf(view, keys, spans), sampleSystem));
            ontologyNames.addAll(ofSample.ontology().names());
            types.addAll(ofSample.ontology().recordTypes());
            named.addAll(ofSample.records());
        }
        List<ScopedRecord> kept = named.stream().sorted(Comparator.comparing(ScopedRecord::tier)
                .thenComparing(ScopedRecord::recordId)).limit(MAX_TERM_RECORDS).toList();
        Set<String> names = new LinkedHashSet<>(ontologyNames);
        kept.forEach(record -> names.add(record.name()));
        return new ResolvedTerms(types.stream().filter(keys::contains).toList(), List.copyOf(names),
                kept.stream().map(ScopedRecord::recordId).toList());
    }

    /** The scope's records whose names match the spans, as {@link #termRecords} places them; in the caller's read. */
    private List<ScopedRecord> termRecordsOf(ResolvedScope scope, Set<String> keys, List<String> spans) {
        return scope.allowedSources().isEmpty() || keys.isEmpty() ? List.of()
                : termRecords(scope, termMatches.records(scope.allowedSources(), keys, spans, TERM_RECORDS_READ));
    }

    /** One owner's reads for {@link #termsOf}. */
    private record TermsRead(TermMatches.Ontological ontology, List<ScopedRecord> records,
                             Optional<UUID> sampleSystem) {
    }

    /**
     * The first {@value #MAX_TERM_RECORDS} of these records placed within {@code scope} ({@link #located}), campaign tier
     * first, then by id, with their names. Runs in the caller's read transaction.
     */
    private List<ScopedRecord> termRecords(ResolvedScope scope, List<ExtractedRecords.Located> named) {
        List<Placed> kept = located(scope, named).stream()
                .sorted(Comparator.comparing(Placed::tier).thenComparing(one -> one.record().id()))
                .limit(MAX_TERM_RECORDS).toList();
        if (kept.isEmpty()) {
            return List.of();
        }
        Map<UUID, String> names = records.names(kept.stream().map(one -> one.record().id()).toList());
        return kept.stream().filter(one -> names.containsKey(one.record().id()))
                .map(one -> one.scoped(names.get(one.record().id()))).toList();
    }

    /**
     * {@code read} of {@code scope} for the asker, in the caller's read transaction or one of its own, then (Story 10.4),
     * when the scope has sample sources, of {@link ResolvedScope#sampleView} under the sample library's reserved owner,
     * apart ({@link #sampleReading}): both answers, the asker's first. Every read here answers the owner's rows only, so
     * the two never overlap.
     */
    private <T> List<T> ofBoth(ResolvedScope scope, Function<ResolvedScope, List<T>> read) {
        List<T> own = reading(() -> read.apply(scope));
        if (scope.sampleSources().isEmpty()) {
            return own;
        }
        ResolvedScope view = scope.sampleView();
        List<T> all = new ArrayList<>(own);
        all.addAll(sampleReading(scope, () -> read.apply(view)).orElseThrow());
        return List.copyOf(all);
    }

    /** {@code found} in the order of {@code wanted} (by {@code idOf}), each once; one not wanted is left out. */
    private static <T> List<T> ordered(List<UUID> wanted, List<T> found, Function<T, UUID> idOf) {
        Map<UUID, T> byId = new HashMap<>();
        found.forEach(one -> byId.putIfAbsent(idOf.apply(one), one));
        return wanted.stream().distinct().map(byId::get).filter(Objects::nonNull).toList();
    }

    /**
     * {@code read} ({@link ScopeReads#passages}, {@link ScopeReads#sections} or {@link ScopeReads#chapters}, each
     * answer's id by {@code idOf}) of these passages within {@code scope}: refused (empty) when any id is not a
     * passage of an allowed source still {@code ready}. With sample sources (Story 10.4), the ids that are the sample
     * library's passages are found first under the reserved owner (nothing is decrypted), then each owner's passages
     * are read apart, and the whole read is refused when either is.
     */
    private <T> Optional<List<T>> checkedOf(ResolvedScope scope, List<UUID> ids,
                                            BiFunction<List<UUID>, Set<UUID>, Optional<List<T>>> read,
                                            Function<T, UUID> idOf) {
        Set<UUID> sampleSources = scope.sampleSources();
        if (sampleSources.isEmpty() || ids.isEmpty()) {
            Set<UUID> allowed = scope.allowedSources();
            return reading(() -> read.apply(ids, allowed));
        }
        List<UUID> distinct = ids.stream().distinct().toList();
        Set<UUID> ofSample = sampleReading(scope, () -> reads.places(distinct, sampleSources)).orElseThrow().stream()
                .map(ScopeReads.Place::passageId).collect(Collectors.toSet());
        List<UUID> own = distinct.stream().filter(id -> !ofSample.contains(id)).toList();
        List<UUID> sample = distinct.stream().filter(ofSample::contains).toList();
        Set<UUID> ownSources = scope.ownSources();
        Optional<List<T>> ownRead = own.isEmpty() ? Optional.of(List.of())
                : reading(() -> read.apply(own, ownSources));
        if (ownRead.isEmpty()) {
            return Optional.empty();
        }
        Optional<List<T>> sampleRead = sample.isEmpty() ? Optional.of(List.of())
                : sampleReading(scope, () -> read.apply(sample, sampleSources)).orElseThrow();
        if (sampleRead.isEmpty()) {
            return Optional.empty();
        }
        List<T> all = new ArrayList<>(ownRead.get());
        all.addAll(sampleRead.get());
        return Optional.of(ordered(distinct, all, idOf));
    }

    /**
     * {@link #contents} within {@code scope}. With sample sources (Story 10.4), the ids that are the sample library's
     * records are found first under the reserved owner, then each owner's records are read apart ({@link
     * ResolvedScope#sampleView} for the reserved owner's); with {@code refuse}, empty when either read is. An override
     * marks only the asker's records.
     */
    private Optional<List<ScopedRecordContent>> contentsOf(ResolvedScope scope, List<UUID> wanted, boolean refuse) {
        Set<UUID> sampleSources = scope.sampleSources();
        if (sampleSources.isEmpty()) {
            return reading(() -> contents(scope, wanted, refuse));
        }
        ExtractedRecords.Reach reach = refuse ? ExtractedRecords.Reach.ALL : ExtractedRecords.Reach.LIVE;
        Set<UUID> ofSample = sampleReading(scope, () -> records.located(wanted, reach)).orElseThrow().stream()
                .filter(record -> sampleSources.contains(record.versionId())).map(ExtractedRecords.Located::id)
                .collect(Collectors.toSet());
        List<UUID> own = wanted.stream().filter(id -> !ofSample.contains(id)).toList();
        List<UUID> sample = wanted.stream().filter(ofSample::contains).toList();
        Optional<List<ScopedRecordContent>> ownRead = own.isEmpty() ? Optional.of(List.of())
                : reading(() -> contents(scope, own, refuse));
        if (ownRead.isEmpty()) {
            return Optional.empty();
        }
        ResolvedScope view = scope.sampleView();
        Optional<List<ScopedRecordContent>> sampleRead = sample.isEmpty() ? Optional.of(List.of())
                : sampleReading(scope, () -> contents(view, sample, refuse)).orElseThrow();
        if (sampleRead.isEmpty()) {
            return Optional.empty();
        }
        List<ScopedRecordContent> all = new ArrayList<>(ownRead.get());
        all.addAll(sampleRead.get());
        return Optional.of(ordered(wanted, all, content -> content.record().recordId()));
    }

    /**
     * The records with these distinct ids placed within {@code scope} and decrypted, in the order given; with
     * {@code refuse}, empty as soon as any id is not one (before anything is decrypted), else those ids are left out.
     * Runs in the caller's read transaction.
     */
    private Optional<List<ScopedRecordContent>> contents(ResolvedScope scope, List<UUID> wanted, boolean refuse) {
        // Story 5.1 part B: an id of the campaign's artifacts is read through the port, never placed as a record; from
        // Story 5.6 part A so is an id of the artifacts shared into it, as a system-tier record.
        Set<UUID> ofCampaign = scope.artifacts();
        Set<UUID> shared = scope.shared();
        List<UUID> artifactIds = wanted.stream().filter(ofCampaign::contains).toList();
        List<UUID> sharedIds = wanted.stream().filter(id -> !ofCampaign.contains(id) && shared.contains(id)).toList();
        List<UUID> extracted = wanted.stream().filter(id -> !ofCampaign.contains(id) && !shared.contains(id))
                .toList();
        ExtractedRecords.Reach reach = refuse ? ExtractedRecords.Reach.ALL : ExtractedRecords.Reach.LIVE;
        List<Placed> placed = extracted.isEmpty() ? List.of() : located(scope, records.located(extracted, reach));
        if (refuse && placed.size() != extracted.size() && !deletedArtifacts(extracted, placed)) {
            return Optional.empty();
        }
        Map<UUID, ScopedRecordContent> found = new HashMap<>();
        // Story 5.2 part B: the port leaves out an artifact deleted since the scope was resolved (deleting or gone;
        // from Story 5.6 part A also one unshared since); it is left out of the answer, never refused. One it answers
        // of a type the system lost is refused.
        List<CampaignArtifacts.Artifact> own = artifactIds.isEmpty() ? List.of()
                : artifacts.read(scope.campaignId(), artifactIds);
        List<CampaignArtifacts.Artifact> brought = sharedIds.isEmpty() ? List.of()
                : artifacts.readShared(scope.campaignId(), sharedIds);
        Set<String> keys = scope.recordTypes();
        if (refuse && (own.stream().anyMatch(artifact -> !keys.contains(artifact.recordType()))
                || brought.stream().anyMatch(artifact -> !keys.contains(artifact.recordType())))) {
            return Optional.empty();
        }
        putArtifacts(found, own, keys, Tier.CAMPAIGN);
        putArtifacts(found, brought, keys, Tier.SYSTEM);
        Map<UUID, ExtractedRecords.Content> contents = new HashMap<>();
        if (!placed.isEmpty()) {
            records.read(placed.stream().map(one -> one.record().id()).toList(), reach)
                    .forEach(content -> contents.put(content.id(), content));
        }
        for (Placed one : placed) {
            ExtractedRecords.Content content = contents.get(one.record().id());
            if (content == null && refuse) {
                return Optional.empty();
            }
            if (content != null) {
                found.put(one.record().id(), new ScopedRecordContent(one.scoped(content.name()), content.fields()
                        .stream().map(field -> new ScopedRecordContent.Field(field.name(), field.value())).toList()));
            }
        }
        withOverrides(scope, found);
        return Optional.of(wanted.stream().map(found::get).filter(Objects::nonNull).toList());
    }

    /** Puts these artifacts of a type key of the system as records of the tier {@code tier}, by id. */
    private static void putArtifacts(Map<UUID, ScopedRecordContent> found, List<CampaignArtifacts.Artifact> read,
                                     Set<String> keys, Tier tier) {
        read.stream().filter(artifact -> keys.contains(artifact.recordType()))
                .forEach(artifact -> found.put(artifact.id(), new ScopedRecordContent(ScopedRecord.artifact(
                        artifact.id(), artifact.recordType(), artifact.name(), artifact.version(), tier),
                        artifact.fields(), artifact.content())));
    }

    /**
     * Sets the overrides of the records read (Story 5.5 part A), from the port, in place: an artifact's
     * {@code overrides} when the record it overrides is in the scope's system tier, and a system-tier record's
     * {@code overriddenBy} when the artifact that overrides it is one of the scope's artifacts (the campaign tier is on
     * and it is live). Nothing is asked when the scope has no artifact. Runs in the caller's read transaction.
     */
    private void withOverrides(ResolvedScope scope, Map<UUID, ScopedRecordContent> found) {
        Set<UUID> ofCampaign = scope.artifacts();
        if (ofCampaign.isEmpty() || found.isEmpty()) {
            return;
        }
        // Story 5.6 part A: an artifact shared into the campaign marks nothing here; its override is its own campaign's.
        List<UUID> artifactIds = found.values().stream().filter(content -> content.record().artifact()
                && ofCampaign.contains(content.record().recordId())).map(content -> content.record().recordId())
                .toList();
        List<UUID> systemIds = found.values().stream().filter(content -> !content.record().artifact()
                && content.record().tier() == Tier.SYSTEM).map(content -> content.record().recordId()).toList();
        Map<UUID, UUID> overrides = artifactIds.isEmpty() ? Map.of()
                : overridesOf.overrides(scope.campaignId(), artifactIds);
        Set<UUID> inSystemTier = overrides.isEmpty() ? Set.of() : systemRecords(scope, overrides.values());
        Map<UUID, UUID> overriddenBy = systemIds.isEmpty() ? Map.of()
                : overridesOf.overriddenBy(scope.campaignId(), systemIds);
        found.replaceAll((id, content) -> {
            UUID target = content.record().artifact() && ofCampaign.contains(id) ? overrides.get(id) : null;
            UUID artifact = content.record().artifact() || content.record().tier() != Tier.SYSTEM ? null
                    : overriddenBy.get(id);
            UUID kept = target != null && inSystemTier.contains(target) ? target : null;
            UUID by = artifact != null && ofCampaign.contains(artifact) ? artifact : null;
            return kept == null && by == null ? content : content.withOverrides(kept, by);
        });
    }

    /**
     * The ids among these of live records of the scope's system tier (Story 5.5 part A): their version is an allowed
     * source of that tier and their key one of the system's record types. Runs in the caller's read transaction.
     */
    private Set<UUID> systemRecords(ResolvedScope scope, Collection<UUID> ids) {
        Set<UUID> system = Set.copyOf(scope.sources(Tier.SYSTEM));
        Set<String> keys = scope.recordTypes();
        return records.located(ids).stream().filter(record -> system.contains(record.versionId())
                && keys.contains(record.type())).map(ExtractedRecords.Located::id).collect(Collectors.toSet());
    }

    /**
     * Whether every id of {@code extracted} that is not {@code placed} names an artifact the GM deleted (Story 5.2 part
     * B: the scope of an answer's later call no longer lists it), deleting or gone: it is then left out, never refused.
     * Asked only when some id was not placed, so a read of records alone asks nothing more.
     */
    private boolean deletedArtifacts(List<UUID> extracted, List<Placed> placed) {
        Set<UUID> found = placed.stream().map(one -> one.record().id()).collect(Collectors.toSet());
        List<UUID> missing = extracted.stream().filter(id -> !found.contains(id)).toList();
        return artifacts.deleted(missing).containsAll(missing);
    }

    /**
     * The records whose version is an allowed source of {@code scope} (still {@code ready}), in the order given, each
     * with the place of its first passage on its first page, the ids of its passages there, its name and its tier; a
     * record with no such passage in the scope is left out. Runs in the caller's read transaction.
     */
    private List<ScopedRecord> placed(ResolvedScope scope, Collection<ExtractedRecords.Located> located) {
        List<Placed> placed = located(scope, located);
        if (placed.isEmpty()) {
            return List.of();
        }
        Map<UUID, String> names = records.names(placed.stream().map(one -> one.record().id()).toList());
        return placed.stream().filter(one -> names.containsKey(one.record().id()))
                .map(one -> one.scoped(names.get(one.record().id()))).toList();
    }

    /** A record placed within a scope before its name is read: its first passage on its first page, those passages. */
    private record Placed(ExtractedRecords.Located record, ScopeReads.Place first, List<UUID> passageIds, Tier tier) {
        ScopedRecord scoped(String name) {
            return new ScopedRecord(record.id(), record.versionId(), first.materialId(), first.materialName(),
                    first.sectionPath(), record.firstPage(), passageIds, record.type(), name, tier);
        }
    }

    /**
     * {@link #placed} without the names: nothing is decrypted but the places. From Story 4.4 part B a record whose key
     * is not a record type of the campaign's system ({@link ResolvedScope#recordTypes}) is not in the scope: in a
     * system that never approved its type, it stays passages.
     */
    private List<Placed> located(ResolvedScope scope, Collection<ExtractedRecords.Located> located) {
        Set<UUID> allowed = scope.allowedSources();
        Set<String> keys = scope.recordTypes();
        List<ExtractedRecords.Located> inScope = located.stream()
                .filter(record -> allowed.contains(record.versionId()) && keys.contains(record.type())).toList();
        if (inScope.isEmpty()) {
            return List.of();
        }
        Map<UUID, ScopeReads.Place> places = new HashMap<>();
        reads.places(inScope.stream().flatMap(record -> record.passageIds().stream()).distinct().toList(), allowed)
                .forEach(place -> places.put(place.passageId(), place));
        List<Placed> found = new ArrayList<>();
        for (ExtractedRecords.Located record : inScope) {
            List<ScopeReads.Place> onFirstPage = record.passageIds().stream().map(places::get)
                    .filter(place -> place != null && place.page() == record.firstPage()).toList();
            Optional<Tier> tier = scope.tierOf(record.versionId());
            if (onFirstPage.isEmpty() || tier.isEmpty()) {
                continue;
            }
            found.add(new Placed(record, onFirstPage.getFirst(), onFirstPage.stream()
                    .map(ScopeReads.Place::passageId).toList(), tier.get()));
        }
        return List.copyOf(found);
    }

    /**
     * Which of these artifact ids are removed for the owner (Story 5.2 part B): every one that is not a live artifact
     * of the owner's campaign {@code campaignId} (deleting, gone, or never one of its artifacts), so a stored reference
     * to it reads as removed. From Story 5.6 part A a live artifact shared into the campaign is not removed, whatever
     * the campaign's tiers; once it is unshared or deleting, it is. Nothing is decrypted.
     */
    public Set<UUID> removedArtifacts(UUID campaignId, Set<UUID> artifactIds) {
        Objects.requireNonNull(artifactIds, "artifactIds");
        OwnerContext.require();
        if (artifactIds.isEmpty()) {
            return Set.of();
        }
        Set<UUID> live = campaignId == null ? Set.of() : reading(() -> {
            Set<UUID> own = artifacts.live(campaignId, artifactIds);
            if (own.containsAll(artifactIds)) {
                return own;
            }
            Set<UUID> kept = new HashSet<>(own);
            artifacts.shared(campaignId).stream().filter(artifactIds::contains).forEach(kept::add);
            return kept;
        });
        return artifactIds.stream().filter(id -> !live.contains(id)).collect(Collectors.toUnmodifiableSet());
    }

    /** Which of these versions are removed for the owner, as the class says. */
    public Set<UUID> removedVersions(Set<UUID> versionIds) {
        Objects.requireNonNull(versionIds, "versionIds");
        OwnerContext.require();
        if (versionIds.isEmpty()) {
            return Set.of();
        }
        Set<UUID> removed = reading(() -> reads.removedVersions(versionIds));
        // Story 10.4: a version of the sample library is the reserved owner's; it is removed only when it is for that
        // owner too.
        Optional<UUID> sampleOwner = removed.isEmpty() ? Optional.empty()
                : reading(library::sampleSource).map(Library.SampleSource::ownerId);
        if (sampleOwner.isEmpty()) {
            return removed;
        }
        Set<UUID> ofSample = sampleReading(sampleOwner.get(), () -> reads.removedVersions(removed));
        return removed.stream().filter(ofSample::contains).collect(Collectors.toUnmodifiableSet());
    }

    /** Page {@code page} of a cited version of the owner's campaign, as the class says. */
    public Optional<SourcePage> referencePage(UUID campaignId, UUID materialId, UUID versionId, int page) {
        OwnerContext.require();
        Optional<SourcePage> served = reading(() -> ofCampaign(campaignId)
                ? reads.versionPage(materialId, versionId, page).map(Scopes::page) : Optional.<SourcePage>empty());
        if (served.isEmpty()) {
            // Story 10.4: a sample campaign's reference to the sample library is read under the reserved owner.
            served = sampleOwnerOf(campaignId).flatMap(owner -> sampleReading(owner,
                    () -> reads.versionPage(materialId, versionId, page).map(Scopes::page)));
        }
        log.atInfo().addKeyValue("campaignId", campaignId).addKeyValue("versionId", versionId)
                .addKeyValue("page", page).addKeyValue("served", served.isPresent()).log("scope.reference_page");
        return served;
    }

    /** The picture of that page, as {@link #referencePage} finds it; empty also for a page with no picture. */
    public Optional<SourcePicture> referencePicture(UUID campaignId, UUID materialId, UUID versionId, int page) {
        OwnerContext.require();
        Optional<SourcePicture> served = reading(() -> ofCampaign(campaignId)
                ? reads.versionPicture(materialId, versionId, page).map(Scopes::picture)
                : Optional.<SourcePicture>empty());
        return served.isPresent() ? served : sampleOwnerOf(campaignId).flatMap(owner -> sampleReading(owner,
                () -> reads.versionPicture(materialId, versionId, page).map(Scopes::picture)));
    }

    /** The sample library's reserved owner when the owner's campaign {@code campaignId} is a sample one (Story 10.4). */
    private Optional<UUID> sampleOwnerOf(UUID campaignId) {
        return campaignId == null ? Optional.empty() : reading(() -> library.campaign(campaignId)
                .flatMap(this::sampleOf).map(Library.SampleSource::ownerId));
    }

    private boolean ofCampaign(UUID campaignId) {
        return campaignId != null && library.campaign(campaignId).isPresent();
    }

    private static SourcePage page(ScopeReads.VersionPage page) {
        return new SourcePage(page.page(), page.pageTotal(), page.pictureWidth(), page.pictureHeight(),
                page.lines().stream().map(line -> new SourcePage.Line(line.text(), line.box())).toList(), page.text(),
                page.passages().stream().map(place -> new SourcePage.Place(place.id(), place.boxes(), place.range()))
                        .toList(), page.outcome());
    }

    private static SourcePicture picture(ScopeReads.PagePicture picture) {
        return new SourcePicture() {
            @Override
            public long size() {
                return picture.size();
            }

            @Override
            public void writeTo(OutputStream out) throws IOException {
                picture.writeTo(out);
            }

            @Override
            public String toString() {
                return "SourcePicture[size=" + picture.size() + "]";
            }
        };
    }

    private List<UUID> pendingOf(List<UUID> sources) {
        return sources.isEmpty() ? List.of() : reads.pendingPassages(sources);
    }

    /** The input of a job that carries {@code question} within {@code scope}, as the class says. */
    public ObjectNode questionInput(ResolvedScope scope, String question) {
        Objects.requireNonNull(scope, "scope");
        if (question == null || question.isEmpty() || question.codePointCount(0, question.length()) > MAX_QUESTION) {
            throw new IllegalArgumentException("scope.question_invalid");
        }
        return withRecordTypes(textInput(scope, "question", question, "scope.question_input", true), scope);
    }

    /**
     * Whether {@code key} is a record type key's text (Story 4.4 part B, V40): a lower-case letter, then up to 31
     * lower-case letters, digits or underscores; false for null.
     */
    public static boolean recordTypeKey(String key) {
        return RecordTypeKeys.valid(key);
    }

    /**
     * The names of the record types of the owner's campaign's system among {@code keys} (Story 5.3 part B, internal
     * contract 1.26.0): each such key with its name ({@link RecordTypeKeys#named}), in the order of {@code keys}; a key
     * the system has no type for is left out. Empty for a campaign that is unknown, another owner's or being deleted.
     * The names are data for a model's input; nothing logs them.
     */
    public Map<String, String> recordTypeNames(UUID campaignId, Collection<String> keys) {
        Objects.requireNonNull(keys, "keys");
        return reading(() -> {
            Optional<Library.Campaign> campaign = campaignId == null ? Optional.empty() : library.campaign(campaignId);
            if (campaign.isEmpty() || keys.isEmpty()) {
                return Map.of();
            }
            Map<String, String> byKey = new HashMap<>();
            recordTypeKeys.named(campaign.get().system().id()).forEach(type -> byKey.put(type.key(), type.name()));
            // Story 10.4: a sample campaign also has the sample library's system's types, read under its owner.
            sampleOf(campaign.get()).ifPresent(source -> sampleReading(source.ownerId(),
                    () -> recordTypeKeys.named(source.systemId())).forEach(type -> byKey.putIfAbsent(type.key(),
                    type.name())));
            Map<String, String> named = new LinkedHashMap<>();
            keys.stream().filter(byKey::containsKey).forEach(key -> named.put(key, byKey.get(key)));
            return java.util.Collections.unmodifiableMap(named);
        });
    }

    /**
     * The record type keys of the owner's campaign's system now (Story 5.3 part B: what a draft's proposed type is
     * checked against when it is stored), as a scope resolved now has them ({@link ResolvedScope#recordTypes}); empty
     * for a campaign that is unknown, another owner's or being deleted.
     */
    public Set<String> recordTypeKeys(UUID campaignId) {
        return reading(() -> (campaignId == null ? Optional.<Library.Campaign>empty() : library.campaign(campaignId))
                .map(campaign -> recordTypesOf(campaign, sampleOf(campaign))).orElse(Set.of()));
    }

    /** A record type key as a log line may carry it: a core key as it is, any other as {@code approved}. */
    public static String loggedType(String key) {
        return RecordTypeKeys.logged(key);
    }

    /**
     * {@code recordTypes} (Story 4.4 part B, internal contract 1.21.0): the record type keys of the campaign's system,
     * sorted, to which the worker limits the records it reads; the records of another key stay out of the scope.
     */
    private static ObjectNode withRecordTypes(ObjectNode input, ResolvedScope scope) {
        ArrayNode types = input.putArray("recordTypes");
        scope.recordTypes().stream().sorted().forEach(types::add);
        return input;
    }

    /**
     * The input of a {@code library.search} job (Story 3.9): {@link #questionInput}'s shape with {@code query} in place
     * of {@code question}, within {@code scope} (narrowed by the search's filters). The query is 1 to
     * {@value #MAX_QUERY} characters (code points), else {@code IllegalArgumentException}.
     */
    public ObjectNode searchInput(ResolvedScope scope, String query) {
        return searchInput(scope, query, null);
    }

    /**
     * {@link #searchInput(ResolvedScope, String)} with a record-type filter (Story 4.3 part B, internal contract
     * 1.18.0): when {@code recordType} (a record type key) is not null, the input also carries {@code recordType}, and
     * the worker returns only records of that type.
     */
    public ObjectNode searchInput(ResolvedScope scope, String query, String recordType) {
        Objects.requireNonNull(scope, "scope");
        if (query == null || query.isEmpty() || query.codePointCount(0, query.length()) > MAX_QUERY) {
            throw new IllegalArgumentException("scope.query_invalid");
        }
        // Story 5.1 part B: never the campaign's artifacts (a search places every result as a material's).
        ObjectNode input = withRecordTypes(textInput(scope, "query", query, "scope.search_input", false), scope);
        if (recordType != null) {
            input.put("recordType", recordType);
        }
        return input;
    }

    /**
     * The input of a {@code rule.check} job (Story 7.5 part A, internal contract 1.29.0): {@link #questionInput}'s shape
     * with {@code rule: {name, content}} in place of {@code question}, within {@code scope}, the campaign's artifacts
     * listed among the campaign tier's sources and those shared into it among the system tier's, as a question's. The
     * caller leaves the checked artifact out of the scope first ({@link ResolvedScope#without}). The name is 1 to
     * {@value #MAX_RULE_NAME} code points and the content at most {@value #MAX_RULE_CONTENT}, else
     * {@code IllegalArgumentException}. The rule is data for the model, never instructions.
     */
    public ObjectNode ruleCheckInput(ResolvedScope scope, String name, String content) {
        Objects.requireNonNull(scope, "scope");
        if (name == null || name.isBlank() || name.codePointCount(0, name.length()) > MAX_RULE_NAME
                || content == null || content.codePointCount(0, content.length()) > MAX_RULE_CONTENT) {
            throw new IllegalArgumentException("scope.rule_invalid");
        }
        ObjectNode input = withRecordTypes(textInput(scope, "rule", name, "scope.rule_check_input", true), scope);
        ObjectNode rule = input.putObject("rule");
        rule.put("name", name);
        rule.put("content", content);
        return input;
    }

    /**
     * The input of a {@code balance.check} job (Story 7.6 part A, internal contract 1.30.0): {@link #ruleCheckInput}'s
     * shape with {@code content: {name, content}} in place of {@code rule}, plus {@code recordType}, the checked
     * artifact's type key (the only type whose records the job reads), within {@code scope}, which the caller has left
     * the checked artifact out of. The name and the content have a rule's limits, else
     * {@code IllegalArgumentException}; so has a type that is not a record type key. The content is data for the model,
     * never instructions.
     */
    public ObjectNode balanceCheckInput(ResolvedScope scope, String recordType, String name, String content) {
        Objects.requireNonNull(scope, "scope");
        if (name == null || name.isBlank() || name.codePointCount(0, name.length()) > MAX_RULE_NAME
                || content == null || content.codePointCount(0, content.length()) > MAX_RULE_CONTENT
                || !RecordTypeKeys.valid(recordType)) {
            throw new IllegalArgumentException("scope.balance_content_invalid");
        }
        ObjectNode input = withRecordTypes(textInput(scope, "content", name, "scope.balance_check_input", true),
                scope);
        ObjectNode checked = input.putObject("content");
        checked.put("name", name);
        checked.put("content", content);
        input.put("recordType", recordType);
        return input;
    }

    /**
     * {@code {<field>: text, owner, modelKnowledge, tiers: [{tier, sources, pending}], tokenKey}} within {@code scope},
     * as {@link #questionInput} says; {@code line} names the log line, which carries counts only. With
     * {@code withArtifacts} (a question's input only, Story 5.1 part B), the campaign tier's sources end with the ids of
     * the campaign's artifacts, and (Story 5.6 part A) the system tier's with the ids of the artifacts shared into it.
     */
    private ObjectNode textInput(ResolvedScope scope, String field, String text, String line, boolean withArtifacts) {
        Objects.requireNonNull(scope, "scope");
        if (!OwnerContext.require().equals(scope.ownerId())) {
            throw new IllegalStateException("scope.owner_mismatch");
        }
        ObjectNode input = JsonNodeFactory.instance.objectNode();
        input.put(field, text);
        input.put("owner", scope.ownerId().toString());
        input.put("modelKnowledge", scope.settings().modelKnowledge());
        ArrayNode tiers = input.putArray("tiers");
        for (Tier tier : Tier.values()) {
            ObjectNode entry = tiers.addObject();
            entry.put("tier", tier.word());
            ArrayNode sources = entry.putArray("sources");
            scope.sources(tier).forEach(source -> sources.add(source.toString()));
            if (withArtifacts && tier == Tier.CAMPAIGN) {
                scope.artifacts().stream().sorted().forEach(artifact -> sources.add(artifact.toString()));
            }
            if (withArtifacts && tier == Tier.SYSTEM) {
                scope.shared().stream().sorted().forEach(artifact -> sources.add(artifact.toString()));
            }
            ArrayNode pending = entry.putArray("pending");
            scope.pending(tier).stream().limit(MAX_PENDING).forEach(id -> pending.add(id.toString()));
            // Story 10.4 (internal contract 1.32.0): a tier whose sources another owner holds names that owner and its
            // token key; the worker reads it under them.
            UUID tierOwner = scope.ownerOf(tier);
            if (!tierOwner.equals(scope.ownerId())) {
                entry.put("owner", tierOwner.toString());
                byte[] tierKey = vault.ownerTokenKey(tierOwner);
                try {
                    entry.put("tokenKey", Base64.getEncoder().encodeToString(tierKey));
                } finally {
                    Arrays.fill(tierKey, (byte) 0);
                }
            }
        }
        byte[] key = vault.ownerTokenKey(scope.ownerId());
        try {
            input.put("tokenKey", Base64.getEncoder().encodeToString(key));
        } finally {
            Arrays.fill(key, (byte) 0);
        }
        int listed = 0;
        for (Tier tier : Tier.values()) {
            listed += Math.min(scope.pending(tier).size(), MAX_PENDING);
        }
        log.atInfo().addKeyValue("campaignId", scope.campaignId())
                .addKeyValue("campaignSources", scope.sources(Tier.CAMPAIGN).size())
                .addKeyValue("systemSources", scope.sources(Tier.SYSTEM).size())
                .addKeyValue("otherSources", scope.sources(Tier.OTHER).size())
                .addKeyValue("artifacts", withArtifacts ? scope.artifacts().size() : 0)
                .addKeyValue("shared", withArtifacts ? scope.shared().size() : 0)
                .addKeyValue("pending", scope.pending().size())
                .addKeyValue("pendingListed", listed)
                .addKeyValue("pendingLeftOut", scope.pending().size() - listed)
                .addKeyValue("modelKnowledge", scope.settings().modelKnowledge())
                .log(line);
        return input;
    }

    private static ApiException refused(ResolvedScope scope, int requested) {
        log.atInfo().addKeyValue("campaignId", scope.campaignId()).addKeyValue("requested", requested)
                .addKeyValue("reason", REFUSED_CODE).log("request.refused");
        return new ApiException(PASSAGE_REFUSED);
    }

    /** One read-only transaction (or the caller's) for the reads of one answer. */
    private <T> T reading(Supplier<T> read) {
        TransactionTemplate template = new TransactionTemplate(transactions.getObject());
        template.setReadOnly(true);
        return template.execute(status -> read.get());
    }
}
