package io.github.gmshield.conversations.service;

import io.github.gmshield.conversations.data.BalanceCheckRecordRow;
import io.github.gmshield.conversations.data.BalanceCheckRow;
import io.github.gmshield.conversations.data.BalanceCheckStore;
import io.github.gmshield.conversations.data.BalanceCheckValueRow;
import io.github.gmshield.jobs.service.JobHandler;
import io.github.gmshield.jobs.service.JobRecord;
import io.github.gmshield.jobs.service.JobRef;
import io.github.gmshield.jobs.service.JobResultInvalid;
import io.github.gmshield.jobs.service.Lane;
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
import java.util.LinkedHashSet;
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
 * The job of kind {@value #KIND} (Story 7.6 part A, internal contract 1.30.0): one balance check of an artifact against
 * the records of its own type in its campaign's scope, on the interactive lane, calling a model.
 *
 * <ul>
 *   <li>Its input is {@link Scopes#balanceCheckInput}: the question input's shape with {@code content: {name, content}}
 *       (the artifact as it was when the check was asked) in place of {@code question} and {@code recordType} (its
 *       type), within the campaign's current scope under its stored settings, the checked artifact left out
 *       ({@link BalanceChecks#scopeOf}), the campaign's and the shared artifacts among the sources as a question's.</li>
 *   <li>{@link #records}: the records with these ids within that scope ({@link Scopes#recordContents}, which refuses
 *       the whole read when any id is outside it); a record of another type than the check's is refused too
 *       ({@code job.records_refused}). No passage is read.</li>
 *   <li>{@code completed} takes {@code {level, comparableIds, values}}: {@code level} null or a string of 1 to
 *       {@value BalanceChecks#LEVEL_MAX} code points once trimmed, on one line; {@code comparableIds} at most
 *       {@value BalanceChecks#MAX_RECORDS} distinct ids; {@code values} at most {@value BalanceChecks#MAX_VALUES}
 *       objects of a {@code name} (1 to {@value BalanceChecks#VALUE_NAME_MAX} code points, one line), a {@code verdict}
 *       ({@code within}, {@code above} or {@code below}) and an {@code explanation} (1 to
 *       {@value BalanceChecks#EXPLANATION_MAX}, one line). Anything else is {@link JobResultInvalid}. Every id is then
 *       read within the same scope ({@link Scopes#citedRecords}): an id that is not a record of the check's type in it
 *       (one the worker was never handed, forged or another owner's) refuses the whole result the same way, and nothing
 *       is stored. One the GM deleted since ({@link Scopes#deletedRecords}) is dropped. The outcome follows: a null
 *       level is {@code no_level} (nothing else is stored); fewer than {@value BalanceChecks#MIN_COMPARABLE} records
 *       left is {@code too_few} (the level and the records are stored, the values dropped); otherwise {@code verdict}
 *       (the level, the records and the values). Each record is stored numbered in the worker's order, by value, with
 *       its name, type, fields, tier and place, encrypted under the check; each value with its name and explanation
 *       encrypted. The check ends {@code done}.</li>
 *   <li>The job's end in {@code failed} ends the check {@code failed} with the job's code. A check replaced or deleted
 *       meanwhile changes nothing.</li>
 * </ul>
 *
 * Only the check is written: the artifact and every record stay as they are. Lines carry ids, counts, codes and words,
 * never the content, a name, a level or an explanation.
 */
@Service
public class BalanceCheckJobs implements JobHandler {

    public static final String KIND = "balance.check";
    static final String RESULT_INVALID = "balance_check.result_invalid";
    static final String RESULT_REFUSED = "balance_check.result_refused";
    private static final Pattern UUID_TEXT = Pattern.compile("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");
    /** Line breaks a one-line text never holds. */
    private static final Pattern LINE_BREAK = Pattern.compile("[\\n\\r\\u0085\\u2028\\u2029]");
    private static final Logger log = LoggerFactory.getLogger(BalanceCheckJobs.class);

    private final BalanceCheckStore store;
    private final BalanceChecks checks;
    private final Scopes scopes;
    private final Vault vault;
    private final Clock clock;

    BalanceCheckJobs(BalanceCheckStore store, BalanceChecks checks, Scopes scopes, Vault vault,
                     ObjectProvider<Clock> clock) {
        this.store = store;
        this.checks = checks;
        this.scopes = scopes;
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
        BalanceCheckRow check = checkOf(job);
        BalanceChecks.Content content = checks.contentOf(check);
        return scopes.balanceCheckInput(checks.scopeOf(check), check.recordType(), content.name(), content.text());
    }

    @Override
    public List<JobRecord> records(JobRef job, List<UUID> ids) {
        BalanceCheckRow check = checkOf(job);
        List<ScopedRecordContent> read = scopes.recordContents(checks.scopeOf(check), ids);
        if (read.stream().anyMatch(content -> !check.recordType().equals(content.record().recordType()))) {
            log.atInfo().addKeyValue("jobId", job.id()).addKeyValue("requested", ids.size())
                    .addKeyValue("reason", "other_type").log("balance_check.records_refused");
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

    /** One value as the worker reported it. */
    record ReportedValue(String name, String verdict, String explanation) {
        @Override
        public String toString() {
            return "ReportedValue[verdict=" + verdict + "]";
        }
    }

    /** The result as the worker reported it, checked but for its records. */
    record Reported(String level, List<UUID> comparableIds, List<ReportedValue> values) {
        @Override
        public String toString() {
            return "Reported[level=" + (level != null) + ", comparable=" + comparableIds.size() + ", values="
                    + values.size() + "]";
        }
    }

    @Override
    public void completed(JobRef job, JsonNode result) {
        Reported reported = reported(result);
        Optional<BalanceCheckRow> found = pending(job, "completed");
        if (found.isEmpty()) {
            return;
        }
        BalanceCheckRow check = found.get();
        ResolvedScope scope = checks.scopeOf(check);
        List<UUID> ids = reported.comparableIds();
        Map<UUID, ScopedRecordContent> read = new HashMap<>();
        if (!ids.isEmpty()) {
            scopes.citedRecords(scope, ids).forEach(content -> read.put(content.record().recordId(), content));
        }
        List<UUID> missing = ids.stream().filter(id -> !read.containsKey(id)).toList();
        Set<UUID> deleted = missing.isEmpty() ? Set.of() : scopes.deletedRecords(scope, missing);
        long otherTypes = read.values().stream()
                .filter(content -> !check.recordType().equals(content.record().recordType())).count();
        if (missing.size() > deleted.size() || otherTypes > 0) {
            log.atInfo().addKeyValue("jobId", job.id()).addKeyValue("checkId", check.id())
                    .addKeyValue("comparable", ids.size()).addKeyValue("refused", missing.size() - deleted.size())
                    .addKeyValue("otherTypes", otherTypes).addKeyValue("reason", RESULT_REFUSED)
                    .log("balance_check.result_refused");
            throw new JobResultInvalid(RESULT_REFUSED);
        }
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        UUID id = check.id();
        UUID owner = check.ownerId();
        if (reported.level() == null) {
            store.endCheck(id, BalanceCheckRow.DONE, null, BalanceCheckRow.NO_LEVEL, null);
            log.atInfo().addKeyValue("jobId", job.id()).addKeyValue("checkId", id)
                    .addKeyValue("outcome", BalanceCheckRow.NO_LEVEL).addKeyValue("comparable", ids.size())
                    .log("balance_check.done");
            return;
        }
        List<BalanceCheckRecordRow> rows = new ArrayList<>();
        for (UUID recordId : ids) {
            ScopedRecordContent content = read.get(recordId);
            if (content != null) {
                rows.add(row(check, rows.size() + 1, content, now));
            }
        }
        String outcome = rows.size() < BalanceChecks.MIN_COMPARABLE ? BalanceCheckRow.TOO_FEW
                : BalanceCheckRow.VERDICT;
        List<BalanceCheckValueRow> values = new ArrayList<>();
        if (BalanceCheckRow.VERDICT.equals(outcome)) {
            for (ReportedValue value : reported.values()) {
                int number = values.size() + 1;
                values.add(new BalanceCheckValueRow(id, owner, number,
                        vault.encryptText(BalanceChecks.value(BalanceChecks.FIELD_NAME, number, id, owner),
                                value.name()),
                        value.verdict(),
                        vault.encryptText(BalanceChecks.value(BalanceChecks.FIELD_EXPLANATION, number, id, owner),
                                value.explanation()),
                        now));
            }
        }
        if (!rows.isEmpty()) {
            store.insertRecords(rows);
        }
        if (!values.isEmpty()) {
            store.insertValues(values);
        }
        store.endCheck(id, BalanceCheckRow.DONE, null, outcome,
                vault.encryptText(BalanceChecks.level(id, owner), reported.level()));
        log.atInfo().addKeyValue("jobId", job.id()).addKeyValue("checkId", id).addKeyValue("outcome", outcome)
                .addKeyValue("comparable", ids.size()).addKeyValue("records", rows.size())
                .addKeyValue("deleted", deleted.size()).addKeyValue("values", values.size())
                .addKeyValue("dropped", reported.values().size() - values.size()).log("balance_check.done");
    }

    /** One comparable record as stored: by value, its name, fields and place's names encrypted under the check. */
    private BalanceCheckRecordRow row(BalanceCheckRow check, int number, ScopedRecordContent content, Instant now) {
        ScopedRecord record = content.record();
        UUID id = check.id();
        UUID owner = check.ownerId();
        // As an answer's reference: the fields, never an artifact's content.
        List<ScopedRecordContent.Field> fields = content.fields();
        byte[] name = vault.encryptText(BalanceChecks.record(BalanceChecks.FIELD_NAME, number, id, owner),
                record.name());
        byte[] sealedFields = vault.encrypt(BalanceChecks.record(BalanceChecks.FIELD_FIELDS, number, id, owner),
                TurnReferences.fieldsJson(fields));
        if (record.artifact()) {
            return new BalanceCheckRecordRow(id, owner, number, record.recordId(), record.recordType(), name,
                    sealedFields, record.tier().word(), null, null, null, null, null, null, record.artifactVersion(),
                    now);
        }
        return new BalanceCheckRecordRow(id, owner, number, record.recordId(), record.recordType(), name,
                sealedFields, record.tier().word(), record.versionId(), record.materialId(), record.page(),
                record.passageIds(),
                vault.encryptText(BalanceChecks.record(BalanceChecks.FIELD_MATERIAL_NAME, number, id, owner),
                        record.materialName()),
                vault.encrypt(BalanceChecks.record(BalanceChecks.FIELD_SECTION_PATH, number, id, owner),
                        TurnReferences.pathJson(record.sectionPath())),
                null, now);
    }

    @Override
    public void failed(JobRef job, String code) {
        pending(job, "failed").ifPresent(check -> {
            store.endCheck(check.id(), BalanceCheckRow.FAILED, code, null, null);
            log.atInfo().addKeyValue("jobId", job.id()).addKeyValue("checkId", check.id()).addKeyValue("code", code)
                    .log("balance_check.failed");
        });
    }

    /** The result, as the class says; {@link JobResultInvalid} when malformed. */
    static Reported reported(JsonNode result) {
        if (result == null || !result.isObject()) {
            throw new JobResultInvalid(RESULT_INVALID);
        }
        JsonNode level = result.get("level");
        JsonNode ids = result.get("comparableIds");
        JsonNode values = result.get("values");
        if (level == null || !(level.isNull() || level.isString()) || ids == null || !ids.isArray()
                || ids.size() > BalanceChecks.MAX_RECORDS || values == null || !values.isArray()
                || values.size() > BalanceChecks.MAX_VALUES) {
            throw new JobResultInvalid(RESULT_INVALID);
        }
        String levelText = level.isNull() ? null : line(level, BalanceChecks.LEVEL_MAX);
        Set<UUID> comparable = new LinkedHashSet<>();
        for (JsonNode id : ids) {
            if (!id.isString() || !UUID_TEXT.matcher(id.asString()).matches()
                    || !comparable.add(UUID.fromString(id.asString()))) {
                throw new JobResultInvalid(RESULT_INVALID);
            }
        }
        List<ReportedValue> found = new ArrayList<>();
        for (JsonNode value : values) {
            if (!value.isObject()) {
                throw new JobResultInvalid(RESULT_INVALID);
            }
            JsonNode verdict = value.path("verdict");
            if (!verdict.isString() || !BalanceCheckValueRow.VERDICTS.contains(verdict.asString())) {
                throw new JobResultInvalid(RESULT_INVALID);
            }
            found.add(new ReportedValue(line(value.path("name"), BalanceChecks.VALUE_NAME_MAX), verdict.asString(),
                    line(value.path("explanation"), BalanceChecks.EXPLANATION_MAX)));
        }
        return new Reported(levelText, List.copyOf(comparable), List.copyOf(found));
    }

    /** A string of 1 to {@code max} code points once trimmed, on one line; {@link JobResultInvalid} otherwise. */
    private static String line(JsonNode node, int max) {
        if (node == null || !node.isString()) {
            throw new JobResultInvalid(RESULT_INVALID);
        }
        String text = node.asString().strip();
        int length = text.codePointCount(0, text.length());
        if (length < 1 || length > max || LINE_BREAK.matcher(text).find()) {
            throw new JobResultInvalid(RESULT_INVALID);
        }
        return text;
    }

    /** The job's check while it is pending; empty (and a line naming {@code by}) when it is gone or has ended. */
    private Optional<BalanceCheckRow> pending(JobRef job, String by) {
        Optional<BalanceCheckRow> found = store.checkOfJob(job.id())
                .filter(row -> BalanceCheckRow.PENDING.equals(row.state()));
        if (found.isEmpty()) {
            log.atInfo().addKeyValue("jobId", job.id()).addKeyValue("by", by).log("balance_check.not_pending");
        }
        return found;
    }

    private BalanceCheckRow checkOf(JobRef job) {
        return store.checkOfJob(job.id())
                .orElseThrow(() -> new IllegalStateException("conversations.balance_check_missing"));
    }
}
