package io.github.gmshield.conversations.service;

import io.github.gmshield.conversations.data.RuleCheckConflictRow;
import io.github.gmshield.conversations.data.RuleCheckRow;
import io.github.gmshield.conversations.data.RuleCheckStore;
import io.github.gmshield.jobs.service.JobHandler;
import io.github.gmshield.jobs.service.JobRecord;
import io.github.gmshield.jobs.service.JobRef;
import io.github.gmshield.jobs.service.JobResultInvalid;
import io.github.gmshield.jobs.service.Lane;
import io.github.gmshield.scope.service.CampaignOverrides;
import io.github.gmshield.scope.service.ResolvedScope;
import io.github.gmshield.scope.service.ScopedRecord;
import io.github.gmshield.scope.service.ScopedRecordContent;
import io.github.gmshield.scope.service.Scopes;
import io.github.gmshield.vault.service.Vault;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

/**
 * The job of kind {@value #KIND} (Story 7.5 part A, internal contract 1.29.0): one check of a rule artifact against the
 * rule records of its campaign's scope, on the interactive lane, calling a model.
 *
 * <ul>
 *   <li>Its input is {@link Scopes#ruleCheckInput}: the question input's shape with {@code rule: {name, content}} (the
 *       rule as it was when the check was asked) in place of {@code question}, within the campaign's current scope
 *       under its stored settings, the checked artifact left out ({@link RuleChecks#scopeOf}), the campaign's and the
 *       shared artifacts among the sources as a question's.</li>
 *   <li>{@link #records}: the records with these ids within that scope ({@link Scopes#recordContents}, which refuses
 *       the whole read when any id is outside it); a record that is not a rule is refused too
 *       ({@code job.records_refused}). No passage is read.</li>
 *   <li>{@code completed} takes {@code result.conflicts}: at most {@value RuleChecks#MAX_CONFLICTS} objects of a
 *       distinct {@code recordId} and a {@code disagreement} of 1 to {@value RuleChecks#DISAGREEMENT_MAX} code points
 *       once trimmed, on one line; anything else is {@link JobResultInvalid}. Every id is then read within the same
 *       scope ({@link Scopes#citedRecords}): an id that is not a rule of it (one the worker was never handed, forged or
 *       another owner's) refuses the whole result the same way, and nothing is stored. The worker is answered
 *       {@code job.result_invalid} (400) either way; {@code rule_check.result_invalid} and
 *       {@code rule_check.result_refused} are only the reasons the log lines name. One the GM deleted since
 *       ({@link Scopes#deletedRecords}) is dropped. The record the checked artifact overrides (Story 5.5, read now
 *       through {@link CampaignOverrides}) is dropped too: the GM already marked the rule as replacing it. The rest are
 *       stored numbered in the worker's order, each with its name, type, fields, tier and place by value and the
 *       sentence, encrypted under the check; the check ends {@code done}.</li>
 *   <li>The job's end in {@code failed} ends the check {@code failed} with the job's code. A check replaced or deleted
 *       meanwhile changes nothing.</li>
 * </ul>
 *
 * Only the check is written: the rule and every record stay as they are. Lines carry ids, counts and codes, never the
 * rule, a name or a sentence.
 */
@Service
public class RuleCheckJobs implements JobHandler {

    public static final String KIND = "rule.check";
    static final String RESULT_INVALID = "rule_check.result_invalid";
    static final String RESULT_REFUSED = "rule_check.result_refused";
    private static final Pattern UUID_TEXT = Pattern.compile("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");
    /** Line breaks a one-line sentence never holds. */
    private static final Pattern LINE_BREAK = Pattern.compile("[\\n\\r\\u0085\\u2028\\u2029]");
    private static final Logger log = LoggerFactory.getLogger(RuleCheckJobs.class);

    private final RuleCheckStore store;
    private final RuleChecks checks;
    private final Scopes scopes;
    private final CampaignOverrides overrides;
    private final Vault vault;
    private final Clock clock;

    RuleCheckJobs(RuleCheckStore store, RuleChecks checks, Scopes scopes, CampaignOverrides overrides, Vault vault,
                  ObjectProvider<Clock> clock) {
        this.store = store;
        this.checks = checks;
        this.scopes = scopes;
        this.overrides = overrides;
        this.vault = vault;
        this.clock = clock.getIfAvailable(Clock::systemUTC);
    }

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
        RuleCheckRow check = checkOf(job);
        RuleChecks.Rule rule = checks.ruleOf(check);
        return scopes.ruleCheckInput(checks.scopeOf(check), rule.name(), rule.text());
    }

    @Override
    public List<JobRecord> records(JobRef job, List<UUID> ids) {
        List<ScopedRecordContent> read = scopes.recordContents(checks.scopeOf(checkOf(job)), ids);
        if (read.stream().anyMatch(content -> !RuleChecks.RULE.equals(content.record().recordType()))) {
            log.atInfo().addKeyValue("jobId", job.id()).addKeyValue("requested", ids.size())
                    .addKeyValue("reason", "not_rule").log("rule_check.records_refused");
            // The refusal a kind that reads no record answers: job.records_refused (403).
            return JobHandler.super.records(job, ids);
        }
        return read.stream().map(content -> {
            ScopedRecord record = content.record();
            List<JobRecord.Field> fields = new ArrayList<>(content.fields().stream()
                    .map(field -> new JobRecord.Field(field.name(), field.value())).toList());
            // An artifact's content is its last field, as its index input and an answer's records read have it.
            if (content.content() != null) {
                fields.add(new JobRecord.Field(ScopedRecordContent.CONTENT_FIELD, content.content()));
            }
            return new JobRecord(record.recordId(), record.tier().word(), record.recordType(), record.name(), fields,
                    record.page(), record.sectionPath(), content.overrides(), content.overriddenBy());
        }).toList();
    }

    /** One conflict as the worker reported it, checked but for its record. */
    record Reported(UUID recordId, String disagreement) {
        @Override
        public String toString() {
            return "Reported[recordId=" + recordId + "]";
        }
    }

    @Override
    public void completed(JobRef job, JsonNode result) {
        List<Reported> reported = conflicts(result);
        Optional<RuleCheckRow> found = pending(job, "completed");
        if (found.isEmpty()) {
            return;
        }
        RuleCheckRow check = found.get();
        ResolvedScope scope = checks.scopeOf(check);
        List<UUID> ids = reported.stream().map(Reported::recordId).toList();
        Map<UUID, ScopedRecordContent> read = new HashMap<>();
        if (!ids.isEmpty()) {
            scopes.citedRecords(scope, ids).forEach(content -> read.put(content.record().recordId(), content));
        }
        List<UUID> missing = ids.stream().filter(id -> !read.containsKey(id)).toList();
        Set<UUID> deleted = missing.isEmpty() ? Set.of() : scopes.deletedRecords(scope, missing);
        long notRules = read.values().stream()
                .filter(content -> !RuleChecks.RULE.equals(content.record().recordType())).count();
        if (missing.size() > deleted.size() || notRules > 0) {
            log.atInfo().addKeyValue("jobId", job.id()).addKeyValue("checkId", check.id())
                    .addKeyValue("conflicts", ids.size()).addKeyValue("refused", missing.size() - deleted.size())
                    .addKeyValue("notRules", notRules).addKeyValue("reason", RESULT_REFUSED)
                    .log("rule_check.result_refused");
            throw new JobResultInvalid(RESULT_REFUSED);
        }
        UUID overridden = overrides.overrides(check.campaignId(), List.of(check.artifactId())).get(check.artifactId());
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        List<RuleCheckConflictRow> rows = new ArrayList<>();
        for (Reported one : reported) {
            ScopedRecordContent content = read.get(one.recordId());
            if (content == null || one.recordId().equals(overridden)) {
                continue;
            }
            rows.add(row(check, rows.size() + 1, content, one.disagreement(), now));
        }
        if (!rows.isEmpty()) {
            store.insertConflicts(rows);
        }
        store.endCheck(check.id(), RuleCheckRow.DONE, null);
        log.atInfo().addKeyValue("jobId", job.id()).addKeyValue("checkId", check.id())
                .addKeyValue("reported", ids.size()).addKeyValue("conflicts", rows.size())
                .addKeyValue("deleted", deleted.size())
                .addKeyValue("overriddenDropped", overridden != null && ids.contains(overridden))
                .log("rule_check.done");
    }

    /** One conflict as stored: by value, its name, fields, sentence and place's names encrypted under the check. */
    private RuleCheckConflictRow row(RuleCheckRow check, int number, ScopedRecordContent content, String disagreement,
                                     Instant now) {
        ScopedRecord record = content.record();
        UUID id = check.id();
        UUID owner = check.ownerId();
        // As an answer's reference: the fields, never an artifact's content.
        List<ScopedRecordContent.Field> fields = content.fields();
        byte[] name = vault.encryptText(RuleChecks.conflict(RuleChecks.FIELD_NAME, number, id, owner), record.name());
        byte[] sealedFields = vault.encrypt(RuleChecks.conflict(RuleChecks.FIELD_FIELDS, number, id, owner),
                TurnReferences.fieldsJson(fields));
        byte[] sentence = vault.encryptText(RuleChecks.conflict(RuleChecks.FIELD_DISAGREEMENT, number, id, owner),
                disagreement);
        if (record.artifact()) {
            return new RuleCheckConflictRow(id, owner, number, record.recordId(), record.recordType(), name,
                    sealedFields, sentence, record.tier().word(), null, null, null, null, null, null,
                    record.artifactVersion(), now);
        }
        return new RuleCheckConflictRow(id, owner, number, record.recordId(), record.recordType(), name, sealedFields,
                sentence, record.tier().word(), record.versionId(), record.materialId(), record.page(),
                record.passageIds(),
                vault.encryptText(RuleChecks.conflict(RuleChecks.FIELD_MATERIAL_NAME, number, id, owner),
                        record.materialName()),
                vault.encrypt(RuleChecks.conflict(RuleChecks.FIELD_SECTION_PATH, number, id, owner),
                        TurnReferences.pathJson(record.sectionPath())),
                null, now);
    }

    @Override
    public void failed(JobRef job, String code) {
        pending(job, "failed").ifPresent(check -> {
            store.endCheck(check.id(), RuleCheckRow.FAILED, code);
            log.atInfo().addKeyValue("jobId", job.id()).addKeyValue("checkId", check.id()).addKeyValue("code", code)
                    .log("rule_check.failed");
        });
    }

    /** {@code result.conflicts}, as the class says; {@link JobResultInvalid} when malformed. */
    static List<Reported> conflicts(JsonNode result) {
        JsonNode conflicts = result == null ? null : result.get("conflicts");
        if (conflicts == null || !conflicts.isArray() || conflicts.size() > RuleChecks.MAX_CONFLICTS) {
            throw new JobResultInvalid(RESULT_INVALID);
        }
        Map<UUID, Reported> found = new LinkedHashMap<>();
        for (JsonNode conflict : conflicts) {
            JsonNode id = conflict.path("recordId");
            JsonNode sentence = conflict.path("disagreement");
            if (!conflict.isObject() || !id.isString() || !UUID_TEXT.matcher(id.asString()).matches()
                    || !sentence.isString()) {
                throw new JobResultInvalid(RESULT_INVALID);
            }
            String text = sentence.asString().strip();
            int length = text.codePointCount(0, text.length());
            UUID recordId = UUID.fromString(id.asString());
            if (length < 1 || length > RuleChecks.DISAGREEMENT_MAX || LINE_BREAK.matcher(text).find()
                    || found.putIfAbsent(recordId, new Reported(recordId, text)) != null) {
                throw new JobResultInvalid(RESULT_INVALID);
            }
        }
        return List.copyOf(found.values());
    }

    /** The job's check while it is pending; empty (and a line naming {@code by}) when it is gone or has ended. */
    private Optional<RuleCheckRow> pending(JobRef job, String by) {
        Optional<RuleCheckRow> found = store.checkOfJob(job.id())
                .filter(row -> RuleCheckRow.PENDING.equals(row.state()));
        if (found.isEmpty()) {
            log.atInfo().addKeyValue("jobId", job.id()).addKeyValue("by", by).log("rule_check.not_pending");
        }
        return found;
    }

    private RuleCheckRow checkOf(JobRef job) {
        return store.checkOfJob(job.id())
                .orElseThrow(() -> new IllegalStateException("conversations.rule_check_missing"));
    }
}
