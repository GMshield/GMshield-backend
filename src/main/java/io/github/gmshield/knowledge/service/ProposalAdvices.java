package io.github.gmshield.knowledge.service;

import io.github.gmshield.accounts.service.Account;
import io.github.gmshield.accounts.service.Accounts;
import io.github.gmshield.jobs.service.JobHandler;
import io.github.gmshield.jobs.service.JobRef;
import io.github.gmshield.jobs.service.JobResultInvalid;
import io.github.gmshield.jobs.service.Jobs;
import io.github.gmshield.jobs.service.Lane;
import io.github.gmshield.knowledge.data.KnowledgeStore;
import io.github.gmshield.knowledge.data.OntologyStore;
import io.github.gmshield.knowledge.data.ProposalAdviceRow;
import io.github.gmshield.knowledge.data.ProposalRow;
import io.github.gmshield.knowledge.data.RecordTypeRow;
import io.github.gmshield.knowledge.data.TermAliasRow;
import io.github.gmshield.knowledge.data.TermRow;
import io.github.gmshield.library.service.Library;
import io.github.gmshield.shared.service.Ids;
import io.github.gmshield.shared.service.OwnerContext;
import io.github.gmshield.vault.service.Binding;
import io.github.gmshield.vault.service.Vault;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * The model's advice on a pending proposal that its system could not approve as proposed because the name is taken
 * (public contract 1.96.0, internal contract 1.35.0), and its job of kind {@value #KIND}: on the interactive lane,
 * calling a model (the tier is the account's, chosen at each claim as for any such job). Everything acts for the owner
 * of the work ({@link OwnerContext}). An advice is only shown: nothing here decides a proposal.
 *
 * <ul>
 *   <li>{@link #ask}: in a transaction of its own, with the system's ontology locked, a pending proposal gets a
 *       {@code proposal_advice} row of its current version, state {@code pending}, and its job, unless it already has a
 *       pending or ready advice of that version; an older or failed one is replaced (its unended job cancelled first).
 *       Asking has no limit of its own, as a rule check has none; a failure to ask is logged and never the
 *       caller's.</li>
 *   <li>The job's input, built at each claim from what the system holds then: {@code language} (the account's
 *       interface language, {@value #PT_BR} when it chose none), {@code proposal} ({@code kind}, {@code name},
 *       {@code definition} or null, {@code examples}, its quotes), {@code taken} (what holds the name: {@code kind}
 *       {@code core}, {@code record_type}, {@code term} or {@code alias}, its {@code name} and {@code definition}, a
 *       term's or an alias's term's, else null; null when nothing holds it any more) and {@code candidates} (what the
 *       proposal may be merged into, at most {@value #MAX_CANDIDATES}, each {@code id}, {@code name},
 *       {@code definition} or null: for a record type proposal the system's record types, a core one named in the
 *       input's language; for a term proposal the system's terms, and none while the name is taken, since that merge
 *       adds the name as an alias and is refused). The worker reads no passage and no record. An advice that is gone,
 *       or whose proposal moved or was decided, has no input: the claim ends its job ({@code job.input_failed}).</li>
 *   <li>{@code completed} takes {@code {action, name?, targetId?, reason}}: {@code action} {@code rename},
 *       {@code merge} or {@code reject}; {@code reason} 1 to {@value #REASON_MAX} code points once trimmed, on one
 *       line; for a rename, {@code name} 1 to {@value Ontology#NAME_MAX} code points once trimmed; for a merge,
 *       {@code targetId} a UUID; a field the action does not use is ignored. Anything else is {@link JobResultInvalid}.
 *       A well-formed suggestion is then checked against the system as it is: a rename's name must be free in its name
 *       space, a merge's target must be one the proposal's merge accepts (a record type of its system for a record
 *       type proposal; a term of its system for a term proposal, whose own name must be free). One that passes ends
 *       the advice {@code ready}, its name and reason encrypted (entity {@value #ENTITY}); one that does not ends it
 *       {@code failed} with a code, and the job is done either way.</li>
 *   <li>The job's end in {@code failed} ends the advice {@code failed} with the job's code.</li>
 *   <li>{@link #views}: the advice of each pending proposal as the GM reads it, only when it is of the proposal's
 *       current version; a ready merge whose target is gone reads as failed.</li>
 *   <li>{@link #dropOfProposal}, {@link #dropOfVersion}, {@link #dropOfMaterial} and {@link #dropOfSystem}, in the
 *       caller's transaction: the advices go, their unended jobs cancelled first (the job's row before the advice's,
 *       the order a job's outcome takes them in).</li>
 * </ul>
 *
 * Lines carry ids, counts, words and codes, never a name, a definition, a quote or a reason.
 */
@Service
public class ProposalAdvices implements JobHandler {

    public static final String KIND = "proposal.advice";
    /** The most code points of an advice's reason. */
    public static final int REASON_MAX = 300;
    static final String ENTITY = "proposal_advice";
    static final String FIELD_REASON = "reason";
    /** The most merge candidates one input carries. */
    static final int MAX_CANDIDATES = 100;
    static final String PT_BR = "pt-BR";
    static final String EN = "en";
    static final String RESULT_INVALID = "proposal_advice.result_invalid";
    static final String STALE = "proposal_advice.stale";
    static final String NAME_TAKEN = "proposal_advice.name_taken";
    static final String TARGET_INVALID = "proposal_advice.target_invalid";
    private static final String KIND_CORE = "core";
    private static final String KIND_ALIAS = "alias";
    private static final String KEY_KIND = "kind";
    private static final String KEY_NAME = "name";
    private static final String KEY_DEFINITION = "definition";
    private static final Pattern UUID_TEXT = Pattern.compile("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");
    /** Line breaks a one-line reason never holds. */
    private static final Pattern LINE_BREAK = Pattern.compile("[\\n\\r\\u0085\\u2028\\u2029]");
    private static final Logger log = LoggerFactory.getLogger(ProposalAdvices.class);

    private final OntologyStore store;
    private final KnowledgeStore types;
    private final NameSpace names;
    private final Vault vault;
    private final Library library;
    private final Jobs jobs;
    private final Accounts accounts;
    private final ObjectProvider<PlatformTransactionManager> transactions;
    private final Clock clock;

    ProposalAdvices(OntologyStore store, KnowledgeStore types, NameSpace names, Vault vault, Library library, Jobs jobs,
                    Accounts accounts, ObjectProvider<PlatformTransactionManager> transactions,
                    ObjectProvider<Clock> clock) {
        this.store = store;
        this.types = types;
        this.names = names;
        this.vault = vault;
        this.library = library;
        this.jobs = jobs;
        this.accounts = accounts;
        this.transactions = transactions;
        this.clock = clock.getIfAvailable(Clock::systemUTC);
    }

    /**
     * An advice as the GM reads it: {@code state} {@code pending}, {@code ready} or {@code failed}; unless ready, the
     * rest is null. Ready: {@code action}, its {@code reason}, a rename's {@code name}, a merge's {@code targetId} and
     * {@code targetName}. {@code toString} names the state, the action and the target's id only.
     */
    public record Advice(String state, String action, String name, UUID targetId, String targetName, String reason) {

        static Advice of(String state) {
            return new Advice(state, null, null, null, null, null);
        }

        @Override
        public String toString() {
            return "Advice[state=" + state + ", action=" + action + ", targetId=" + targetId + "]";
        }
    }

    // --- asking and dropping

    /**
     * Asks for an advice on the owner's pending proposal {@code proposalId}, as the class says; true when one was asked
     * now. False, and nothing changes, for a proposal that is not pending or not visible, for one that has a pending or
     * ready advice of its version, and when asking failed (logged as {@code knowledge.proposal_advice_not_started}).
     */
    boolean ask(UUID proposalId) {
        UUID owner = OwnerContext.require();
        try {
            return Boolean.TRUE.equals(new TransactionTemplate(transactions.getObject())
                    .execute(status -> asked(owner, proposalId)));
        } catch (RuntimeException failure) {
            // The approvals the caller made stay; this proposal only has no advice.
            log.atWarn().addKeyValue("ownerId", owner).addKeyValue("proposalId", proposalId)
                    .addKeyValue("errorType", failure.getClass().getName())
                    .log("knowledge.proposal_advice_not_started");
            return false;
        }
    }

    private boolean asked(UUID owner, UUID proposalId) {
        Optional<ProposalRow> found = store.findProposal(proposalId)
                .filter(row -> row.pending() && library.system(row.systemId()).isPresent());
        if (found.isEmpty()) {
            return false;
        }
        types.lockOntology(found.get().systemId());
        // Read again under the lock: a decision or another request's advice may have come first.
        ProposalRow row = store.findProposal(proposalId).filter(ProposalRow::pending).orElse(null);
        if (row == null) {
            return false;
        }
        Optional<ProposalAdviceRow> present = store.adviceOfProposal(row.id());
        if (present.isPresent()) {
            ProposalAdviceRow advice = present.get();
            if (advice.proposalVersion() == row.version() && (advice.pending() || advice.ready())) {
                return false;
            }
            drop(List.of(advice));
        }
        UUID id = Ids.newId();
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        JobRef job = jobs.create(KIND, Lane.INTERACTIVE, created -> store.insertAdvice(ProposalAdviceRow.pending(id,
                owner, row.systemId(), row.id(), row.version(), created.id(), now)));
        log.atInfo().addKeyValue("ownerId", owner).addKeyValue("proposalId", row.id()).addKeyValue("adviceId", id)
                .addKeyValue("jobId", job.id()).addKeyValue("replaced", present.isPresent())
                .log("knowledge.proposal_advice_asked");
        return true;
    }

    /** The advice of the owner's proposal goes (it was decided or moved to another version), as the class says. */
    void dropOfProposal(UUID proposalId) {
        requireTransaction();
        drop(store.adviceOfProposal(proposalId).map(List::of).orElse(List.of()));
    }

    /** The advices of the proposals of the owner's material version go ({@code OntologyProposals.clearPending}). */
    void dropOfVersion(UUID versionId) {
        requireTransaction();
        drop(store.advicesOfVersion(versionId));
    }

    /** The advices of the owner's material's proposals go ({@code OntologyProposals.removeMaterial}). */
    void dropOfMaterial(UUID materialId) {
        requireTransaction();
        drop(store.advicesOfMaterial(materialId));
    }

    /** The advices of the owner's system's proposals go (the system's deletion). */
    void dropOfSystem(UUID systemId) {
        requireTransaction();
        drop(store.advicesOfSystem(systemId));
    }

    /** The jobs first, then the rows: a job's outcome locks its job before it writes its advice. */
    private void drop(List<ProposalAdviceRow> advices) {
        if (advices.isEmpty()) {
            return;
        }
        int cancelled = 0;
        for (UUID jobId : jobs.unended(advices.stream().map(ProposalAdviceRow::jobId).toList())) {
            cancelled += jobs.cancel(jobId) ? 1 : 0;
        }
        advices.forEach(advice -> store.deleteAdvice(advice.id()));
        log.atInfo().addKeyValue("ownerId", OwnerContext.require()).addKeyValue("advices", advices.size())
                .addKeyValue("cancelled", cancelled).log("knowledge.proposal_advice_dropped");
    }

    // --- reading

    /**
     * The advice of each of these proposals of the owner, by proposal id, as the class says; a proposal that is not
     * pending, or has no advice of its current version, is left out. Runs in the caller's transaction.
     */
    Map<UUID, Advice> views(Collection<ProposalRow> proposals) {
        Map<UUID, ProposalRow> pending = new HashMap<>();
        proposals.stream().filter(ProposalRow::pending).forEach(row -> pending.put(row.id(), row));
        if (pending.isEmpty()) {
            return Map.of();
        }
        List<ProposalAdviceRow> advices = store.advicesOfProposals(pending.keySet());
        // Read once, and only when a merge names its target: a core type's name is shown in the account's language.
        String language = advices.stream().anyMatch(advice -> advice.ready() && advice.targetId() != null)
                ? language() : PT_BR;
        Map<UUID, Advice> found = new HashMap<>();
        for (ProposalAdviceRow advice : advices) {
            ProposalRow row = pending.get(advice.proposalId());
            if (row != null && advice.proposalVersion() == row.version()) {
                found.put(row.id(), view(row, advice, language));
            }
        }
        return Map.copyOf(found);
    }

    /** One advice of the proposal's current version, as the GM reads it. */
    private Advice view(ProposalRow row, ProposalAdviceRow advice, String language) {
        if (!advice.ready()) {
            return Advice.of(advice.state());
        }
        String targetName = null;
        if (advice.targetId() != null) {
            targetName = targetName(row, advice.targetId(), language).orElse(null);
            if (targetName == null) {
                // The record type or term went since: nothing to apply.
                return Advice.of(ProposalAdviceRow.FAILED);
            }
        }
        byte[] name = advice.name();
        return new Advice(advice.state(), advice.action(),
                name == null ? null : vault.decryptText(binding(advice, Ontology.FIELD_NAME), name),
                advice.targetId(), targetName, vault.decryptText(binding(advice, FIELD_REASON), advice.reason()));
    }

    /** The name of the proposal's merge target, a core type's in {@code language}; empty when it is no target of it. */
    private Optional<String> targetName(ProposalRow proposal, UUID targetId, String language) {
        if (ProposalRow.RECORD_TYPE.equals(proposal.kind())) {
            return types.findRecordType(targetId).filter(type -> type.systemId().equals(proposal.systemId()))
                    .map(type -> typeName(type, language));
        }
        return store.findTerm(targetId).filter(term -> term.systemId().equals(proposal.systemId()))
                .map(this::termName);
    }

    // --- the job

    @Override
    public String kind() {
        return KIND;
    }

    @Override
    public Lane lane() {
        return Lane.INTERACTIVE;
    }

    @Override
    public boolean callsModel(JobRef job) {
        return true;
    }

    @Override
    public JsonNode input(JobRef job) {
        ProposalAdviceRow advice = store.adviceOfJob(job.id())
                .orElseThrow(() -> new IllegalStateException("knowledge.proposal_advice_missing"));
        ProposalRow proposal = current(advice)
                .orElseThrow(() -> new IllegalStateException("knowledge.proposal_advice_stale"));
        String language = language();
        String name = proposalText(proposal, Ontology.FIELD_NAME, proposal.name());
        ObjectNode input = JsonNodeFactory.instance.objectNode();
        input.put("language", language);
        ObjectNode proposed = input.putObject("proposal");
        proposed.put(KEY_KIND, proposal.kind());
        proposed.put(KEY_NAME, name);
        byte[] definition = proposal.definition();
        putText(proposed, KEY_DEFINITION, definition == null ? null
                : proposalText(proposal, Proposals.FIELD_DEFINITION, definition));
        ArrayNode examples = proposed.putArray("examples");
        Proposals.examplesOf(vault.decrypt(Proposals.binding(proposal.id(), proposal.ownerId(),
                Proposals.FIELD_EXAMPLES), proposal.examples())).forEach(example -> examples.add(example.quote()));
        ObjectNode taken = taken(proposal.systemId(), name);
        if (taken == null) {
            input.putNull("taken");
        } else {
            input.set("taken", taken);
        }
        ArrayNode candidates = input.putArray("candidates");
        if (ProposalRow.RECORD_TYPE.equals(proposal.kind())) {
            types.recordTypes(proposal.systemId(), 0, MAX_CANDIDATES)
                    .forEach(type -> candidate(candidates, type.id(), typeName(type, language), null));
        } else if (taken == null) {
            // A term's merge adds its name as an alias: while the name is taken that merge is refused, so none is offered.
            store.termsOf(proposal.systemId(), 0, MAX_CANDIDATES)
                    .forEach(term -> candidate(candidates, term.id(), termName(term), termDefinition(term)));
        }
        log.atInfo().addKeyValue("jobId", job.id()).addKeyValue("adviceId", advice.id())
                .addKeyValue("proposalId", proposal.id()).addKeyValue("language", language)
                .addKeyValue("taken", taken == null ? "none" : taken.path(KEY_KIND).asString())
                .addKeyValue("candidates", candidates.size()).log("knowledge.proposal_advice_input");
        return input;
    }

    /** What holds {@code name} in the system now, as the class says; null when nothing does. */
    private ObjectNode taken(UUID systemId, String name) {
        String form = Library.uniqueForm(name);
        Optional<String> core = CoreRecordTypes.namesInEveryLanguage().stream()
                .filter(coreName -> Library.uniqueForm(coreName).equals(form)).findFirst();
        if (core.isPresent()) {
            return holder(KIND_CORE, core.get(), null);
        }
        List<byte[]> fingerprint = List.of(names.fingerprint(name));
        Optional<RecordTypeRow> type = types.recordTypesNamed(systemId, fingerprint).stream().findFirst();
        if (type.isPresent()) {
            return holder(ProposalRow.RECORD_TYPE, typeName(type.get(), EN), null);
        }
        Optional<TermRow> term = store.termsNamed(systemId, fingerprint).stream().findFirst();
        if (term.isPresent()) {
            return holder(ProposalRow.TERM, termName(term.get()), termDefinition(term.get()));
        }
        Optional<TermAliasRow> alias = store.aliasesNamed(systemId, fingerprint).stream().findFirst();
        if (alias.isPresent()) {
            TermAliasRow row = alias.get();
            return holder(KIND_ALIAS, vault.decryptText(new Binding(Proposals.ALIAS_ENTITY, Ontology.FIELD_NAME,
                    row.id(), row.ownerId()), row.name()),
                    store.findTerm(row.termId()).map(this::termDefinition).orElse(null));
        }
        return null;
    }

    private static ObjectNode holder(String kind, String name, String definition) {
        ObjectNode holder = JsonNodeFactory.instance.objectNode();
        holder.put(KEY_KIND, kind);
        holder.put(KEY_NAME, name);
        putText(holder, KEY_DEFINITION, definition);
        return holder;
    }

    private static void candidate(ArrayNode candidates, UUID id, String name, String definition) {
        ObjectNode candidate = candidates.addObject();
        candidate.put("id", id.toString());
        candidate.put(KEY_NAME, name);
        putText(candidate, KEY_DEFINITION, definition);
    }

    private static void putText(ObjectNode node, String key, String text) {
        if (text == null) {
            node.putNull(key);
        } else {
            node.put(key, text);
        }
    }

    /** A suggestion as the worker reported it, its shape checked; {@code name} and {@code targetId} as its action uses. */
    record Suggested(String action, String name, UUID targetId, String reason) {
        @Override
        public String toString() {
            return "Suggested[action=" + action + ", targetId=" + targetId + "]";
        }
    }

    @Override
    public void completed(JobRef job, JsonNode result) {
        Suggested suggested = suggestion(result);
        Optional<ProposalAdviceRow> found = pending(job, "completed");
        if (found.isEmpty()) {
            return;
        }
        ProposalAdviceRow advice = found.get();
        Optional<ProposalRow> proposal = current(advice);
        String refusal = proposal.isEmpty() ? STALE : refusal(proposal.get(), suggested);
        if (refusal != null) {
            end(job, advice, failed(advice, refusal));
            return;
        }
        boolean rename = ProposalAdviceRow.RENAME.equals(suggested.action());
        end(job, advice, new ProposalAdviceRow(advice.id(), advice.ownerId(), advice.systemId(), advice.proposalId(),
                advice.proposalVersion(), advice.jobId(), ProposalAdviceRow.READY, null, suggested.action(),
                rename ? vault.encryptText(binding(advice, Ontology.FIELD_NAME), suggested.name()) : null,
                ProposalAdviceRow.MERGE.equals(suggested.action()) ? suggested.targetId() : null,
                vault.encryptText(binding(advice, FIELD_REASON), suggested.reason()), advice.createdAt()));
    }

    /**
     * Why the suggestion cannot be applied to the proposal as the system is now, as the class says; null when it can.
     */
    private String refusal(ProposalRow proposal, Suggested suggested) {
        if (ProposalAdviceRow.RENAME.equals(suggested.action())) {
            return names.taken(proposal.systemId(), suggested.name(), NameSpace.NONE) ? NAME_TAKEN : null;
        }
        if (ProposalAdviceRow.REJECT.equals(suggested.action())) {
            return null;
        }
        if (ProposalRow.RECORD_TYPE.equals(proposal.kind())) {
            return types.findRecordType(suggested.targetId())
                    .filter(type -> type.systemId().equals(proposal.systemId())).isPresent() ? null : TARGET_INVALID;
        }
        if (store.findTerm(suggested.targetId()).filter(term -> term.systemId().equals(proposal.systemId()))
                .isEmpty()) {
            return TARGET_INVALID;
        }
        // The merge would add the proposal's name as an alias: refused while the system has that name.
        return names.taken(proposal.systemId(), proposalText(proposal, Ontology.FIELD_NAME, proposal.name()),
                NameSpace.NONE) ? NAME_TAKEN : null;
    }

    @Override
    public void failed(JobRef job, String code) {
        pending(job, "failed").ifPresent(advice -> end(job, advice, failed(advice, code)));
    }

    private static ProposalAdviceRow failed(ProposalAdviceRow advice, String code) {
        return new ProposalAdviceRow(advice.id(), advice.ownerId(), advice.systemId(), advice.proposalId(),
                advice.proposalVersion(), advice.jobId(), ProposalAdviceRow.FAILED, code, null, null, null, null,
                advice.createdAt());
    }

    private void end(JobRef job, ProposalAdviceRow advice, ProposalAdviceRow ended) {
        store.endAdvice(ended);
        log.atInfo().addKeyValue("jobId", job.id()).addKeyValue("adviceId", advice.id())
                .addKeyValue("proposalId", advice.proposalId()).addKeyValue("state", ended.state())
                .addKeyValue("action", ended.action()).addKeyValue("code", ended.code())
                .log("knowledge.proposal_advice_ended");
    }

    /** {@code result} as a suggestion, as the class says; {@link JobResultInvalid} when malformed. */
    static Suggested suggestion(JsonNode result) {
        if (result == null || !result.isObject() || !result.path("action").isString()
                || !result.path(FIELD_REASON).isString()) {
            throw new JobResultInvalid(RESULT_INVALID);
        }
        String action = result.path("action").asString();
        String reason = result.path(FIELD_REASON).asString().strip();
        int length = reason.codePointCount(0, reason.length());
        if (length < 1 || length > REASON_MAX || LINE_BREAK.matcher(reason).find()) {
            throw new JobResultInvalid(RESULT_INVALID);
        }
        return switch (action) {
            case ProposalAdviceRow.RENAME -> new Suggested(action, renameOf(result), null, reason);
            case ProposalAdviceRow.MERGE -> new Suggested(action, null, targetOf(result), reason);
            case ProposalAdviceRow.REJECT -> new Suggested(action, null, null, reason);
            default -> throw new JobResultInvalid(RESULT_INVALID);
        };
    }

    /** A rename's {@code name}, trimmed, 1 to {@value Ontology#NAME_MAX} code points. */
    private static String renameOf(JsonNode result) {
        JsonNode name = result.path(KEY_NAME);
        String typed = name.isString() ? name.asString().strip() : "";
        int points = typed.codePointCount(0, typed.length());
        if (points < 1 || points > Ontology.NAME_MAX) {
            throw new JobResultInvalid(RESULT_INVALID);
        }
        return typed;
    }

    /** A merge's {@code targetId}, a UUID. */
    private static UUID targetOf(JsonNode result) {
        JsonNode target = result.path("targetId");
        if (!target.isString() || !UUID_TEXT.matcher(target.asString()).matches()) {
            throw new JobResultInvalid(RESULT_INVALID);
        }
        return UUID.fromString(target.asString());
    }

    /** The job's advice while it is pending; empty (and a line naming {@code by}) when it is gone or has ended. */
    private Optional<ProposalAdviceRow> pending(JobRef job, String by) {
        Optional<ProposalAdviceRow> found = store.adviceOfJob(job.id()).filter(ProposalAdviceRow::pending);
        if (found.isEmpty()) {
            log.atInfo().addKeyValue("jobId", job.id()).addKeyValue("by", by)
                    .log("knowledge.proposal_advice_not_pending");
        }
        return found;
    }

    /** The advice's proposal while it is pending at the version the advice was asked on. */
    private Optional<ProposalRow> current(ProposalAdviceRow advice) {
        return store.findProposal(advice.proposalId())
                .filter(row -> row.pending() && row.version() == advice.proposalVersion());
    }

    // --- texts

    /**
     * The language the account reads in: {@value #EN} when it chose English, else {@value #PT_BR} (the default, also
     * for an account that chose none or cannot be read).
     */
    private String language() {
        UUID owner = OwnerContext.require();
        try {
            return accounts.byId(owner).map(Account::language).filter(EN::equals).orElse(PT_BR);
        } catch (RuntimeException unreadable) {
            log.atWarn().addKeyValue("ownerId", owner).addKeyValue("errorType", unreadable.getClass().getName())
                    .log("knowledge.proposal_advice_language_unreadable");
            return PT_BR;
        }
    }

    /** A record type's name: a core type's as the interface shows it in {@code language}, else as approved. */
    private String typeName(RecordTypeRow type, String language) {
        Optional<String> core = type.core() == null ? Optional.empty()
                : CoreRecordTypes.shownName(type.core(), PT_BR.equals(language));
        return core.orElseGet(() -> vault.decryptText(new Binding(Ontology.RECORD_TYPE, Ontology.FIELD_NAME, type.id(),
                type.ownerId()), type.name()));
    }

    private String termName(TermRow term) {
        return vault.decryptText(new Binding(Proposals.TERM_ENTITY, Ontology.FIELD_NAME, term.id(), term.ownerId()),
                term.name());
    }

    private String termDefinition(TermRow term) {
        return vault.decryptText(new Binding(Proposals.TERM_ENTITY, Proposals.FIELD_DEFINITION, term.id(),
                term.ownerId()), term.definition());
    }

    private String proposalText(ProposalRow row, String field, byte[] stored) {
        return vault.decryptText(Proposals.binding(row.id(), row.ownerId(), field), stored);
    }

    private static Binding binding(ProposalAdviceRow advice, String field) {
        return new Binding(ENTITY, field, advice.id(), advice.ownerId());
    }

    private static void requireTransaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("knowledge.transaction_required");
        }
        OwnerContext.require();
    }
}
