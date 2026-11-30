package io.github.gmshield.conversations.service;

import io.github.gmshield.conversations.data.RuleCheckConflictRow;
import io.github.gmshield.conversations.data.RuleCheckRow;
import io.github.gmshield.conversations.data.RuleCheckStore;
import io.github.gmshield.jobs.service.JobRef;
import io.github.gmshield.jobs.service.Jobs;
import io.github.gmshield.jobs.service.Lane;
import io.github.gmshield.scope.service.CampaignOverrides;
import io.github.gmshield.scope.service.CampaignScopes;
import io.github.gmshield.scope.service.ResolvedScope;
import io.github.gmshield.scope.service.Scopes;
import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.shared.service.ApiProblem;
import io.github.gmshield.shared.service.Ids;
import io.github.gmshield.shared.service.OwnerContext;
import io.github.gmshield.vault.service.Binding;
import io.github.gmshield.vault.service.Vault;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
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
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * The GM's checks of a rule artifact against the rules in play (Story 7.5 part A, FR-53), and from part B of a rule
 * before it is saved. Everything here acts for the owner of the work ({@link OwnerContext}); the {@code artifacts}
 * module, which holds the artifact, calls it, and this module never depends on that one.
 *
 * <ul>
 *   <li>{@link #create}: in the caller's transaction, which must exist (the artifacts module has found the owner's rule
 *       artifact and read its newest version), the check of that version: the rule's name and text, one JSON object
 *       encrypted (binding {@value #ENTITY}/{@value #FIELD_CONTENT}), the text cut to
 *       {@value Scopes#MAX_RULE_CONTENT} code points, state {@code pending}, and its {@value RuleCheckJobs#KIND} job on
 *       the interactive lane. The artifact's earlier checks are replaced: their unended jobs are cancelled first, then
 *       their conflicts and rows are deleted. Part B: the unlinked overload records the check of a rule not saved yet
 *       (its typed text), of no artifact and no version, checked against the campaign's whole scope.</li>
 *   <li>{@link #link} (part B): in the save's transaction, an unlinked check of the owner and of the same campaign
 *       becomes the new artifact's, at its version 1; any other id (another owner's, another campaign's, a linked or
 *       unknown check) changes nothing and is never refused. A pending check stays pending.</li>
 *   <li>{@link #find} (part B): one check of the owner by its id, as {@link #latest} answers it.</li>
 *   <li>{@link #latest}: the artifact's newest check with its state, code (null unless failed), the version it
 *       checked and, when done, its conflicts by number, each decrypted with its record's name, type, the model's
 *       sentence and its source reference, {@code removed} as of the read as an answer's ({@link Scopes#removedVersions}
 *       for an extracted record, {@link Scopes#removedArtifacts} in the campaign for an artifact). Empty when the
 *       artifact has none. From part B a conflict with the record the artifact overrides now is left out when read.</li>
 * </ul>
 *
 * <p>Nothing here changes the rule or any record, and a check never blocks an edit or a save. Lines carry ids, counts
 * and codes, never the rule, a name or a sentence.
 */
@Service
public class RuleChecks {

    static final String ENTITY = "rule_check";
    static final String FIELD_CONTENT = "content";
    static final String CONFLICT = "rule_check_conflict";
    static final String FIELD_NAME = "name";
    static final String FIELD_FIELDS = "record_fields";
    static final String FIELD_DISAGREEMENT = "disagreement";
    static final String FIELD_MATERIAL_NAME = "material_name";
    static final String FIELD_SECTION_PATH = "section_path";
    /** The core record type key of a rule: only a rule artifact is checked, and only rule records are checked against. */
    public static final String RULE = "rule";
    /** The most conflicts one check stores. */
    public static final int MAX_CONFLICTS = 20;
    /** The most code points of one conflict's sentence. */
    public static final int DISAGREEMENT_MAX = 300;
    /** A check asked of an artifact that is not a rule: the check is offered for rules only. */
    public static final ApiProblem NOT_RULE = ApiProblem.of(400, "rule_check", "not_rule",
            "Only a rule is checked against the rules in play");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Logger log = LoggerFactory.getLogger(RuleChecks.class);

    private final RuleCheckStore store;
    private final Scopes scopes;
    private final CampaignScopes campaignScopes;
    private final CampaignOverrides overrides;
    private final Jobs jobs;
    private final Vault vault;
    private final ObjectProvider<PlatformTransactionManager> transactions;
    private final Clock clock;

    RuleChecks(RuleCheckStore store, Scopes scopes, CampaignScopes campaignScopes, CampaignOverrides overrides,
               Jobs jobs, Vault vault, ObjectProvider<PlatformTransactionManager> transactions,
               ObjectProvider<Clock> clock) {
        this.store = store;
        this.scopes = scopes;
        this.campaignScopes = campaignScopes;
        this.overrides = overrides;
        this.jobs = jobs;
        this.vault = vault;
        this.transactions = transactions;
        this.clock = clock.getIfAvailable(Clock::systemUTC);
    }

    /**
     * One conflict of a done check: its number, the record the rule contradicts (its id, type key and name as they were
     * when the check ran), the model's one sentence and the record's source reference in the shape of a turn's.
     * {@code toString} names ids and the number only.
     */
    public record Conflict(int number, UUID recordId, String recordType, String name, String disagreement,
                           TurnReference reference) {

        public Conflict {
            Objects.requireNonNull(recordId, "recordId");
            Objects.requireNonNull(reference, "reference");
        }

        @Override
        public String toString() {
            return "Conflict[number=" + number + ", recordId=" + recordId + ", recordType="
                    + Scopes.loggedType(recordType) + "]";
        }
    }

    /**
     * A check of a rule artifact: its id, state ({@code pending}, {@code done} or {@code failed}), code (null unless
     * failed), the artifact's version it checked (part B: null for a check of a rule not saved yet) and its conflicts
     * (empty unless done). {@code toString} names ids, words and counts only.
     */
    public record Check(UUID id, String state, String code, Integer version, List<Conflict> conflicts) {

        public Check {
            conflicts = List.copyOf(conflicts);
        }

        @Override
        public String toString() {
            return "Check[id=" + id + ", state=" + state + ", code=" + code + ", version=" + version + ", conflicts="
                    + conflicts.size() + "]";
        }
    }

    /** The refusal of a check of an artifact that is not a rule ({@code rule_check.not_rule}, 400). */
    public static ApiException notRule() {
        return new ApiException(NOT_RULE);
    }

    /**
     * Records a check of the owner's rule artifact {@code artifactId} of the campaign {@code campaignId} at its version
     * {@code version}, as the class says; answers its id. Runs in the caller's transaction, which must exist.
     */
    public UUID create(UUID campaignId, UUID artifactId, int version, String name, String text) {
        Objects.requireNonNull(artifactId, "artifactId");
        return record(campaignId, artifactId, version, name, text);
    }

    /**
     * Records a check of a rule of the owner's campaign {@code campaignId} not saved yet (Story 7.5 part B): its name
     * and text as the GM typed them, of no artifact, as the class says; answers its id. Runs in the caller's
     * transaction, which must exist (the artifacts module has found the campaign and checked the name).
     */
    public UUID create(UUID campaignId, String name, String text) {
        return record(campaignId, null, null, name, text);
    }

    private UUID record(UUID campaignId, UUID artifactId, Integer version, String name, String text) {
        Objects.requireNonNull(campaignId, "campaignId");
        Objects.requireNonNull(name, "name");
        UUID owner = OwnerContext.require();
        return writing(() -> {
            List<RuleCheckRow> earlier = artifactId == null ? List.of() : store.checksOf(artifactId);
            List<UUID> unended = List.copyOf(jobs.unended(earlier.stream().map(RuleCheckRow::jobId).toList()));
            unended.forEach(jobs::cancel);
            earlier.forEach(check -> store.deleteCheck(check.id()));
            UUID checkId = Ids.newId();
            Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
            String cut = cut(text == null ? "" : text, Scopes.MAX_RULE_CONTENT);
            ObjectNode rule = JsonNodeFactory.instance.objectNode();
            rule.put("name", name);
            rule.put("content", cut);
            byte[] json = JSON.writeValueAsBytes(rule);
            byte[] sealed;
            try {
                sealed = vault.encrypt(content(checkId, owner), json);
            } finally {
                Arrays.fill(json, (byte) 0);
            }
            JobRef job = jobs.create(RuleCheckJobs.KIND, Lane.INTERACTIVE, created -> store.insertCheck(
                    new RuleCheckRow(checkId, owner, campaignId, artifactId, version, created.id(), sealed,
                            RuleCheckRow.PENDING, null, now)));
            log.atInfo().addKeyValue("ownerId", owner).addKeyValue("campaignId", campaignId)
                    .addKeyValue("artifactId", artifactId).addKeyValue("checkId", checkId)
                    .addKeyValue("jobId", job.id()).addKeyValue("version", version)
                    .addKeyValue("replaced", earlier.size()).addKeyValue("cancelled", unended.size())
                    .addKeyValue("textLength", cut.codePointCount(0, cut.length()))
                    .addKeyValue("textCut", cut.length() != (text == null ? 0 : text.length()))
                    .addKeyValue("unsaved", artifactId == null).log("rule_check.created");
            return checkId;
        });
    }

    /**
     * Links the owner's check {@code checkId} to the new artifact {@code artifactId} of the campaign {@code campaignId}
     * at its version {@code version} (Story 7.5 part B), as the class says; true when it was linked now. Only a check
     * of the saved rule's own text is linked: {@code text}, cut as {@link #create} cuts it, must equal the text the
     * check read (the name is not compared). A null id, one that is not an unlinked check of the owner in that
     * campaign, or a check of another text changes nothing (false). Runs in the caller's transaction, which must exist
     * (the save's).
     */
    public boolean link(UUID checkId, UUID campaignId, UUID artifactId, int version, String text) {
        Objects.requireNonNull(campaignId, "campaignId");
        Objects.requireNonNull(artifactId, "artifactId");
        UUID owner = OwnerContext.require();
        String saved = cut(text == null ? "" : text, Scopes.MAX_RULE_CONTENT);
        boolean linked = checkId != null && Boolean.TRUE.equals(writing(() -> store.checkById(checkId)
                .filter(check -> check.unlinked() && campaignId.equals(check.campaignId())
                        && ruleOf(check).text().equals(saved))
                .map(check -> store.link(checkId, campaignId, artifactId, version)).orElse(false)));
        log.atInfo().addKeyValue("ownerId", owner).addKeyValue("campaignId", campaignId)
                .addKeyValue("artifactId", artifactId).addKeyValue("checkId", checkId).addKeyValue("linked", linked)
                .log("rule_check.linked");
        return linked;
    }

    /**
     * The owner's check {@code checkId} (Story 7.5 part B), as {@link #latest} answers it, a linked check's conflict
     * with the record its artifact overrides now left out; empty for an unknown check or another owner's.
     */
    public Optional<Check> find(UUID checkId) {
        Objects.requireNonNull(checkId, "checkId");
        UUID owner = OwnerContext.require();
        Optional<Check> found = reading(() -> store.checkById(checkId).map(check -> {
            UUID overridden = check.unlinked() ? null
                    : overrides.overrides(check.campaignId(), List.of(check.artifactId())).get(check.artifactId());
            return view(check, check.campaignId(), owner, overridden);
        }));
        log.atInfo().addKeyValue("ownerId", owner).addKeyValue("checkId", checkId)
                .addKeyValue("found", found.isPresent()).addKeyValue("state", found.map(Check::state).orElse(null))
                .log("rule_check.read");
        return found;
    }

    /**
     * The jobs of the owner's checks of these artifacts (Story 7.5 part A), for their deletion's prepare, which locks
     * them and cancels the unended ones as it does the artifacts' index jobs. Runs in the caller's transaction.
     */
    public List<UUID> jobsOf(Collection<UUID> artifactIds) {
        OwnerContext.require();
        return artifactIds.isEmpty() ? List.of()
                : store.checksOfArtifacts(artifactIds).stream().map(RuleCheckRow::jobId).toList();
    }

    /**
     * The newest check of the owner's artifact {@code artifactId} of the campaign {@code campaignId}, as the class says,
     * its conflict with {@code overridden} (part B: the record the artifact overrides now; null for none) left out;
     * empty when it has none. Runs in the caller's transaction, or a read of its own.
     */
    public Optional<Check> latest(UUID campaignId, UUID artifactId, UUID overridden) {
        Objects.requireNonNull(campaignId, "campaignId");
        if (artifactId == null) {
            return Optional.empty();
        }
        UUID owner = OwnerContext.require();
        return reading(() -> store.checksOf(artifactId).stream().findFirst()
                .map(check -> view(check, campaignId, owner, overridden)));
    }

    private Check view(RuleCheckRow check, UUID campaignId, UUID owner, UUID overridden) {
        List<Conflict> conflicts = RuleCheckRow.DONE.equals(check.state())
                ? conflictsOf(check, campaignId, owner, overridden) : List.of();
        return new Check(check.id(), check.state(), check.code(), check.artifactVersion(), conflicts);
    }

    /**
     * The check's conflicts decrypted, by number, each reference {@code removed} as of now, the one with
     * {@code overridden} (null for none) left out and the rest numbered from 1 again.
     */
    private List<Conflict> conflictsOf(RuleCheckRow check, UUID campaignId, UUID owner, UUID overridden) {
        List<RuleCheckConflictRow> rows = store.conflicts(check.id()).stream()
                .filter(row -> !row.recordId().equals(overridden)).toList();
        if (rows.isEmpty()) {
            return List.of();
        }
        Set<UUID> removedVersions = scopes.removedVersions(rows.stream().map(RuleCheckConflictRow::versionId)
                .filter(Objects::nonNull).collect(Collectors.toUnmodifiableSet()));
        Set<UUID> removedArtifacts = scopes.removedArtifacts(campaignId, rows.stream()
                .filter(RuleCheckConflictRow::artifact).map(RuleCheckConflictRow::recordId)
                .collect(Collectors.toUnmodifiableSet()));
        List<Conflict> found = new ArrayList<>(rows.size());
        for (RuleCheckConflictRow row : rows) {
            int number = row.number();
            // Numbered 1..n as shown, the one left out leaving no gap; each field is bound to its stored number.
            int shown = found.size() + 1;
            UUID id = check.id();
            String name = vault.decryptText(conflict(FIELD_NAME, number, id, owner), row.name());
            List<TurnReference.Field> fields = TurnReferences.fields(vault.decrypt(conflict(FIELD_FIELDS, number, id,
                    owner), row.recordFields()));
            String disagreement = vault.decryptText(conflict(FIELD_DISAGREEMENT, number, id, owner),
                    row.disagreement());
            TurnReference.Cited cited = new TurnReference.Cited(row.recordId(), row.recordType(), name, fields,
                    row.artifactVersion());
            TurnReference reference = row.artifact()
                    ? new TurnReference(shown, null, List.of(), 0, List.of(),
                            removedArtifacts.contains(row.recordId()), row.tier(), cited)
                    : new TurnReference(shown,
                            vault.decryptText(conflict(FIELD_MATERIAL_NAME, number, id, owner), row.materialName()),
                            TurnReferences.path(vault.decrypt(conflict(FIELD_SECTION_PATH, number, id, owner),
                                    row.sectionPath())),
                            row.page(), row.passageIds(), removedVersions.contains(row.versionId()), row.tier(),
                            cited);
            found.add(new Conflict(shown, row.recordId(), row.recordType(), name, disagreement, reference));
        }
        return List.copyOf(found);
    }

    /**
     * The check's campaign's current scope under its stored settings, without the checked artifact
     * ({@link ResolvedScope#without}): a rule is never checked against itself. Part B: a check of a rule not saved yet
     * has the whole scope, there being no artifact to leave out; once linked, its artifact is left out. No pending
     * passage is computed: the check reads records only.
     */
    ResolvedScope scopeOf(RuleCheckRow check) {
        ResolvedScope scope = scopes.resolveSources(check.campaignId(), campaignScopes.settings(check.campaignId()));
        return check.unlinked() ? scope : scope.without(check.artifactId());
    }

    /** The rule as it was checked: its name and text. */
    record Rule(String name, String text) {
        @Override
        public String toString() {
            return "Rule";
        }
    }

    /** The check's rule, decrypted. */
    Rule ruleOf(RuleCheckRow check) {
        byte[] json = vault.decrypt(content(check.id(), check.ownerId()), check.content());
        try {
            JsonNode rule = JSON.readTree(json);
            return new Rule(rule.path("name").asString(), rule.path("content").asString());
        } finally {
            Arrays.fill(json, (byte) 0);
        }
    }

    /** At most {@code max} code points of {@code text}. */
    static String cut(String text, int max) {
        return text.codePointCount(0, text.length()) <= max ? text : text.substring(0, text.offsetByCodePoints(0, max));
    }

    static Binding content(UUID checkId, UUID owner) {
        return new Binding(ENTITY, FIELD_CONTENT, checkId, owner);
    }

    /** A conflict's field, bound to its number and its check. */
    static Binding conflict(String field, int number, UUID checkId, UUID owner) {
        return new Binding(CONFLICT, field + ":" + number, checkId, Objects.requireNonNull(owner, "owner"));
    }

    private <T> T writing(Supplier<T> work) {
        return new TransactionTemplate(transactions.getObject()).execute(status -> work.get());
    }

    private <T> T reading(Supplier<T> read) {
        TransactionTemplate template = new TransactionTemplate(transactions.getObject());
        template.setReadOnly(true);
        return template.execute(status -> read.get());
    }
}
