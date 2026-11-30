package io.github.gmshield.conversations.service;

import io.github.gmshield.conversations.data.BalanceCheckRecordRow;
import io.github.gmshield.conversations.data.BalanceCheckRow;
import io.github.gmshield.conversations.data.BalanceCheckStore;
import io.github.gmshield.conversations.data.BalanceCheckValueRow;
import io.github.gmshield.jobs.service.JobRef;
import io.github.gmshield.jobs.service.Jobs;
import io.github.gmshield.jobs.service.Lane;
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
 * The GM's balance checks of an artifact against the records of its own type and of the same level or tier in its
 * campaign's scope (Story 7.6 part A, FR-54), and from part B of a finished draft before it is saved. Everything here
 * acts for the owner of the work ({@link OwnerContext}); the
 * {@code artifacts} module, which holds the artifact and decides which types are offered, calls it, and this module
 * never depends on that one.
 *
 * <ul>
 *   <li>{@link #create}: in the caller's transaction, which must exist (the artifacts module has found the owner's
 *       artifact of an offered type and read its newest version), the check of that version: its type key, its name and
 *       text, one JSON object encrypted (binding {@value #ENTITY}/{@value #FIELD_CONTENT}), the text cut to
 *       {@value Scopes#MAX_RULE_CONTENT} code points, state {@code pending}, and its {@value BalanceCheckJobs#KIND} job
 *       on the interactive lane. The artifact's earlier checks are replaced: their unended jobs are cancelled first,
 *       then their records, values and rows are deleted. Part B: the unlinked overload records the check of content
 *       not saved yet (a finished draft's, as its save confirmation shows it), of no artifact and no version, checked
 *       against the campaign's whole scope.</li>
 *   <li>{@link #link} (part B): in the save's transaction, an unlinked check of the owner, of the same campaign, of
 *       the saved type and of the saved text becomes the new artifact's, at its version 1; any other id changes
 *       nothing and is never refused. A pending check stays pending.</li>
 *   <li>{@link #find} (part B): one check of the owner by its id, as {@link #latest} answers it.</li>
 *   <li>{@link #latest}: the artifact's newest check with its state, code (null unless failed), the version it checked
 *       and, when done, its outcome, its level (decrypted; null for {@code no_level}), its comparable records by number,
 *       each with its name, type and source reference ({@code removed} as of the read as an answer's), and its values
 *       by number, each with its name, verdict and explanation. Empty when the artifact has none.</li>
 * </ul>
 *
 * <p>Nothing here changes the artifact or any record, and a check never blocks an edit or a save. No level, scale or
 * range is worked out here: the level and the verdicts are the model's, read from the sources in scope. Lines carry ids,
 * counts, codes and words, never the content, a name, a level or an explanation.
 */
@Service
public class BalanceChecks {

    static final String ENTITY = "balance_check";
    static final String FIELD_CONTENT = "content";
    static final String FIELD_LEVEL = "level";
    static final String RECORD = "balance_check_record";
    static final String VALUE = "balance_check_value";
    static final String FIELD_NAME = "name";
    static final String FIELD_FIELDS = "record_fields";
    static final String FIELD_MATERIAL_NAME = "material_name";
    static final String FIELD_SECTION_PATH = "section_path";
    static final String FIELD_EXPLANATION = "explanation";
    /** The fewest comparable records a verdict needs; with fewer the check says so and gives none. */
    public static final int MIN_COMPARABLE = 3;
    /** The most comparable records one check stores (the most records the worker hands the model). */
    public static final int MAX_RECORDS = 24;
    /** The most values one verdict stores. */
    public static final int MAX_VALUES = 12;
    /** The most code points of a level or of a value's name. */
    public static final int LEVEL_MAX = 120;
    public static final int VALUE_NAME_MAX = 120;
    /** The most code points of one value's explanation. */
    public static final int EXPLANATION_MAX = 300;
    /** A check asked of an artifact whose type is not offered (a rule, a note, an encounter, ...). */
    public static final ApiProblem NOT_OFFERED = ApiProblem.of(400, "balance_check", "not_offered",
            "A balance check is not offered for this record type");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Logger log = LoggerFactory.getLogger(BalanceChecks.class);

    private final BalanceCheckStore store;
    private final Scopes scopes;
    private final CampaignScopes campaignScopes;
    private final Jobs jobs;
    private final Vault vault;
    private final ObjectProvider<PlatformTransactionManager> transactions;
    private final Clock clock;

    BalanceChecks(BalanceCheckStore store, Scopes scopes, CampaignScopes campaignScopes, Jobs jobs, Vault vault,
                  ObjectProvider<PlatformTransactionManager> transactions, ObjectProvider<Clock> clock) {
        this.store = store;
        this.scopes = scopes;
        this.campaignScopes = campaignScopes;
        this.jobs = jobs;
        this.vault = vault;
        this.transactions = transactions;
        this.clock = clock.getIfAvailable(Clock::systemUTC);
    }

    /**
     * One comparable record of a done check: its number, the record (its id, type key and name as they were when the
     * check ran) and its source reference in the shape of a turn's. {@code toString} names ids and the number only.
     */
    public record Compared(int number, UUID recordId, String recordType, String name, TurnReference reference) {

        public Compared {
            Objects.requireNonNull(recordId, "recordId");
            Objects.requireNonNull(reference, "reference");
        }

        @Override
        public String toString() {
            return "Compared[number=" + number + ", recordId=" + recordId + ", recordType="
                    + Scopes.loggedType(recordType) + "]";
        }
    }

    /** One value of a verdict: its name, its verdict (within, above or below) and the model's one line. */
    public record Value(String name, String verdict, String explanation) {
        @Override
        public String toString() {
            return "Value[verdict=" + verdict + "]";
        }
    }

    /**
     * A balance check of an artifact: its id, state ({@code pending}, {@code done} or {@code failed}), code (null unless
     * failed), the artifact's version it checked, and when done its outcome ({@code verdict}, {@code too_few} or
     * {@code no_level}), its level (null for {@code no_level} and unless done), its comparable records and its values
     * (empty unless a verdict). {@code toString} names ids, words and counts only.
     */
    public record Check(UUID id, String state, String code, Integer version, String outcome, String level,
                        List<Compared> records, List<Value> values) {

        public Check {
            records = List.copyOf(records);
            values = List.copyOf(values);
        }

        @Override
        public String toString() {
            return "Check[id=" + id + ", state=" + state + ", code=" + code + ", version=" + version + ", outcome="
                    + outcome + ", records=" + records.size() + ", values=" + values.size() + "]";
        }
    }

    /** The refusal of a check of an artifact whose type is not offered ({@code balance_check.not_offered}, 400). */
    public static ApiException notOffered() {
        return new ApiException(NOT_OFFERED);
    }

    /**
     * Records a check of the owner's artifact {@code artifactId} of the campaign {@code campaignId} at its version
     * {@code version}, of the type {@code recordType}, as the class says; answers its id. Runs in the caller's
     * transaction, which must exist.
     */
    public UUID create(UUID campaignId, UUID artifactId, int version, String recordType, String name, String text) {
        Objects.requireNonNull(artifactId, "artifactId");
        return record(campaignId, artifactId, version, recordType, name, text);
    }

    /**
     * Records a check of content of the owner's campaign {@code campaignId} not saved yet (part B): its type, name and
     * text as the GM has them in a draft's save confirmation, of no artifact, as the class says; answers its id. Runs in
     * the caller's transaction, which must exist (the artifacts module has found the campaign, checked that the type is
     * offered and checked the name).
     */
    public UUID create(UUID campaignId, String recordType, String name, String text) {
        return record(campaignId, null, null, recordType, name, text);
    }

    private UUID record(UUID campaignId, UUID artifactId, Integer version, String recordType, String name,
                        String text) {
        Objects.requireNonNull(campaignId, "campaignId");
        Objects.requireNonNull(recordType, "recordType");
        Objects.requireNonNull(name, "name");
        UUID owner = OwnerContext.require();
        return writing(() -> {
            List<BalanceCheckRow> earlier = artifactId == null ? List.of() : store.checksOf(artifactId);
            List<UUID> unended = List.copyOf(jobs.unended(earlier.stream().map(BalanceCheckRow::jobId).toList()));
            unended.forEach(jobs::cancel);
            earlier.forEach(check -> store.deleteCheck(check.id()));
            UUID checkId = Ids.newId();
            Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
            String source = text == null ? "" : text;
            String cut = RuleChecks.cut(source, Scopes.MAX_RULE_CONTENT);
            ObjectNode content = JsonNodeFactory.instance.objectNode();
            content.put("name", name);
            content.put("content", cut);
            byte[] json = JSON.writeValueAsBytes(content);
            byte[] sealed;
            try {
                sealed = vault.encrypt(content(checkId, owner), json);
            } finally {
                Arrays.fill(json, (byte) 0);
            }
            JobRef job = jobs.create(BalanceCheckJobs.KIND, Lane.INTERACTIVE, created -> store.insertCheck(
                    new BalanceCheckRow(checkId, owner, campaignId, artifactId, version, recordType, created.id(),
                            sealed, BalanceCheckRow.PENDING, null, null, null, now)));
            log.atInfo().addKeyValue("ownerId", owner).addKeyValue("campaignId", campaignId)
                    .addKeyValue("artifactId", artifactId).addKeyValue("checkId", checkId)
                    .addKeyValue("jobId", job.id()).addKeyValue("version", version)
                    .addKeyValue("recordType", Scopes.loggedType(recordType))
                    .addKeyValue("replaced", earlier.size()).addKeyValue("cancelled", unended.size())
                    .addKeyValue("textLength", cut.codePointCount(0, cut.length()))
                    .addKeyValue("textCut", cut.length() != source.length())
                    .addKeyValue("unsaved", artifactId == null).log("balance_check.created");
            return checkId;
        });
    }

    /**
     * Links the owner's check {@code checkId} to the new artifact {@code artifactId} of the campaign {@code campaignId}
     * at its version {@code version} (part B), as the class says; true when it was linked now. Only a check of the
     * saved artifact's own type and text is linked: {@code recordType} must be the type the check read, and
     * {@code text}, cut as {@link #create} cuts it, must equal the text it read (the name is not compared). A null id,
     * one that is not an unlinked check of the owner in that campaign, or a check of another type or text changes
     * nothing (false), and is never refused. A pending check stays pending. Runs in the caller's transaction, which must
     * exist (the save's).
     */
    public boolean link(UUID checkId, UUID campaignId, UUID artifactId, int version, String recordType, String text) {
        Objects.requireNonNull(campaignId, "campaignId");
        Objects.requireNonNull(artifactId, "artifactId");
        UUID owner = OwnerContext.require();
        String saved = RuleChecks.cut(text == null ? "" : text, Scopes.MAX_RULE_CONTENT);
        boolean linked = checkId != null && Boolean.TRUE.equals(writing(() -> store.checkById(checkId)
                .filter(check -> check.unlinked() && campaignId.equals(check.campaignId())
                        && check.recordType().equals(recordType) && contentOf(check).text().equals(saved))
                .map(check -> store.link(checkId, campaignId, artifactId, version)).orElse(false)));
        log.atInfo().addKeyValue("ownerId", owner).addKeyValue("campaignId", campaignId)
                .addKeyValue("artifactId", artifactId).addKeyValue("checkId", checkId).addKeyValue("linked", linked)
                .log("balance_check.linked");
        return linked;
    }

    /**
     * The owner's check {@code checkId} (part B), as {@link #latest} answers it, linked or not; empty for an unknown
     * check or another owner's.
     */
    public Optional<Check> find(UUID checkId) {
        Objects.requireNonNull(checkId, "checkId");
        UUID owner = OwnerContext.require();
        Optional<Check> found = reading(() -> store.checkById(checkId)
                .map(check -> view(check, check.campaignId(), owner)));
        log.atInfo().addKeyValue("ownerId", owner).addKeyValue("checkId", checkId)
                .addKeyValue("found", found.isPresent()).addKeyValue("state", found.map(Check::state).orElse(null))
                .log("balance_check.read");
        return found;
    }

    /**
     * The jobs of the owner's checks of these artifacts, for their deletion's prepare, which locks them and cancels the
     * unended ones as it does the artifacts' index jobs. Runs in the caller's transaction.
     */
    public List<UUID> jobsOf(Collection<UUID> artifactIds) {
        OwnerContext.require();
        return artifactIds.isEmpty() ? List.of()
                : store.checksOfArtifacts(artifactIds).stream().map(BalanceCheckRow::jobId).toList();
    }

    /**
     * The newest check of the owner's artifact {@code artifactId} of the campaign {@code campaignId}, as the class says,
     * when it is of the type {@code recordType} (the artifact's newest type); empty when it has none, or when the newest
     * check is of another type (the artifact was retyped since). Runs in the caller's transaction, or a read of its own.
     */
    public Optional<Check> latest(UUID campaignId, UUID artifactId, String recordType) {
        Objects.requireNonNull(campaignId, "campaignId");
        if (artifactId == null || recordType == null) {
            return Optional.empty();
        }
        UUID owner = OwnerContext.require();
        return reading(() -> store.checksOf(artifactId).stream().findFirst()
                .filter(check -> recordType.equals(check.recordType()))
                .map(check -> view(check, campaignId, owner)));
    }

    private Check view(BalanceCheckRow check, UUID campaignId, UUID owner) {
        if (!BalanceCheckRow.DONE.equals(check.state())) {
            return new Check(check.id(), check.state(), check.code(), check.artifactVersion(), null, null, List.of(),
                    List.of());
        }
        byte[] sealedLevel = check.level();
        String level = sealedLevel == null ? null
                : vault.decryptText(level(check.id(), owner), sealedLevel);
        List<Compared> records = BalanceCheckRow.NO_LEVEL.equals(check.outcome()) ? List.of()
                : recordsOf(check, campaignId, owner);
        List<Value> values = BalanceCheckRow.VERDICT.equals(check.outcome()) ? valuesOf(check, owner) : List.of();
        return new Check(check.id(), check.state(), check.code(), check.artifactVersion(), check.outcome(), level,
                records, values);
    }

    /** The check's comparable records decrypted, by number, each reference {@code removed} as of now. */
    private List<Compared> recordsOf(BalanceCheckRow check, UUID campaignId, UUID owner) {
        List<BalanceCheckRecordRow> rows = store.records(check.id());
        if (rows.isEmpty()) {
            return List.of();
        }
        Set<UUID> removedVersions = scopes.removedVersions(rows.stream().map(BalanceCheckRecordRow::versionId)
                .filter(Objects::nonNull).collect(Collectors.toUnmodifiableSet()));
        Set<UUID> removedArtifacts = scopes.removedArtifacts(campaignId, rows.stream()
                .filter(BalanceCheckRecordRow::artifact).map(BalanceCheckRecordRow::recordId)
                .collect(Collectors.toUnmodifiableSet()));
        List<Compared> found = new ArrayList<>(rows.size());
        UUID id = check.id();
        for (BalanceCheckRecordRow row : rows) {
            int number = row.number();
            String name = vault.decryptText(record(FIELD_NAME, number, id, owner), row.name());
            List<TurnReference.Field> fields = TurnReferences.fields(vault.decrypt(record(FIELD_FIELDS, number, id,
                    owner), row.recordFields()));
            TurnReference.Cited cited = new TurnReference.Cited(row.recordId(), row.recordType(), name, fields,
                    row.artifactVersion());
            TurnReference reference = row.artifact()
                    ? new TurnReference(number, null, List.of(), 0, List.of(),
                            removedArtifacts.contains(row.recordId()), row.tier(), cited)
                    : new TurnReference(number,
                            vault.decryptText(record(FIELD_MATERIAL_NAME, number, id, owner), row.materialName()),
                            TurnReferences.path(vault.decrypt(record(FIELD_SECTION_PATH, number, id, owner),
                                    row.sectionPath())),
                            row.page(), row.passageIds(), removedVersions.contains(row.versionId()), row.tier(),
                            cited);
            found.add(new Compared(number, row.recordId(), row.recordType(), name, reference));
        }
        return List.copyOf(found);
    }

    /** The check's values decrypted, by number. */
    private List<Value> valuesOf(BalanceCheckRow check, UUID owner) {
        UUID id = check.id();
        return store.values(id).stream().map(row -> new Value(
                vault.decryptText(value(FIELD_NAME, row.number(), id, owner), row.name()), row.verdict(),
                vault.decryptText(value(FIELD_EXPLANATION, row.number(), id, owner), row.explanation()))).toList();
    }

    /**
     * The check's campaign's current scope under its stored settings, without the checked artifact
     * ({@link ResolvedScope#without}): content is never compared with itself. Part B: a check of content not saved yet
     * has the whole scope, there being no artifact to leave out. No pending passage is computed: the check
     * reads records only.
     */
    ResolvedScope scopeOf(BalanceCheckRow check) {
        ResolvedScope scope = scopes.resolveSources(check.campaignId(), campaignScopes.settings(check.campaignId()));
        return check.unlinked() ? scope : scope.without(check.artifactId());
    }

    /** The content as it was checked: its name and text. */
    record Content(String name, String text) {
        @Override
        public String toString() {
            return "Content";
        }
    }

    /** The check's content, decrypted. */
    Content contentOf(BalanceCheckRow check) {
        byte[] json = vault.decrypt(content(check.id(), check.ownerId()), check.content());
        try {
            JsonNode content = JSON.readTree(json);
            return new Content(content.path("name").asString(), content.path("content").asString());
        } finally {
            Arrays.fill(json, (byte) 0);
        }
    }

    static Binding content(UUID checkId, UUID owner) {
        return new Binding(ENTITY, FIELD_CONTENT, checkId, owner);
    }

    static Binding level(UUID checkId, UUID owner) {
        return new Binding(ENTITY, FIELD_LEVEL, checkId, owner);
    }

    /** A comparable record's field, bound to its number and its check. */
    static Binding record(String field, int number, UUID checkId, UUID owner) {
        return new Binding(RECORD, field + ":" + number, checkId, Objects.requireNonNull(owner, "owner"));
    }

    /** A value's field, bound to its number and its check. */
    static Binding value(String field, int number, UUID checkId, UUID owner) {
        return new Binding(VALUE, field + ":" + number, checkId, Objects.requireNonNull(owner, "owner"));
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
