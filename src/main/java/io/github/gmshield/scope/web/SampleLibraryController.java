package io.github.gmshield.scope.web;

import io.github.gmshield.library.service.Language;
import io.github.gmshield.library.service.Library;
import io.github.gmshield.scope.service.SampleLibraries;
import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.shared.service.ApiProblem;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The sample library on the public API (Story 10.4, contract 1.89.0): open it (create once, or choose, the account's
 * sample campaign), and read its materials, record types and records for the account's sample system, read-only. The
 * owner is the session's account, set by the request edge ({@code accounts.web}). Another id, an unknown one, a malformed
 * one and a system that is not the account's sample system are the same {@code request.not_found} (404). Every answer
 * is {@code no-store}.
 */
@RestController
@Tag(name = "sample-library")
class SampleLibraryController {

    static final String OPEN = "/api/v1/sample-library";
    static final String SYSTEM = "/api/v1/systems/{id}/sample";
    static final String RECORDS = SYSTEM + "/record-types/{key}/records";
    static final String RECORD = SYSTEM + "/records/{recordId}";
    static final int DEFAULT_LIMIT = 20;
    static final int MAX_LIMIT = 50;
    static final int MAX_OFFSET = 100_000;
    private static final Pattern UUID_TEXT = Pattern.compile("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");
    private static final Pattern NUMBER = Pattern.compile("\\d{1,6}");
    private static final String SESSION = "X-Session-Token";
    private static final String SESSION_SUMMARY = " session.required (401) without a session.";

    private final SampleLibraries samples;

    SampleLibraryController(SampleLibraries samples) {
        this.samples = samples;
    }

    @Schema(name = "SampleLibraryOpening")
    record OpeningBody(
            @Schema(description = "The interface language the sample system and campaign are named in when they are"
                    + " created (pt-BR when absent or unknown)", allowableValues = {"pt-BR", "en"}, example = "pt-BR",
                    types = {"string", "null"}) String language) {
    }

    @Schema(name = "SampleLibraryOpened", requiredProperties = {"campaignId", "systemId"})
    record OpenedView(
            @Schema(description = "The account's sample campaign, now its current campaign", format = "uuid")
            String campaignId,
            @Schema(description = "The account's sample system, the campaign's", format = "uuid") String systemId) {
    }

    @Schema(name = "SampleMaterial", requiredProperties = {"id", "name"})
    record MaterialView(
            @Schema(description = "The sample library material's id", format = "uuid") String id,
            @Schema(description = "Its name", example = "SRD 5.2.1") String name) {

        @Override
        public String toString() {
            return "MaterialView[id=" + id + "]";
        }
    }

    @Schema(name = "SampleRecordType", requiredProperties = {"key", "name", "core", "records"})
    record RecordTypeView(
            @Schema(description = "The record type's key", pattern = "^[a-z][a-z0-9_]{0,31}$", example = "spell")
            String key,
            @Schema(description = "Its stored name; a client shows its own translation of a core type's key",
                    example = "spell") String name,
            @Schema(description = "Whether it is one of the eight core types") boolean core,
            @Schema(description = "How many records of it the sample library holds", format = "int64") long records) {

        static RecordTypeView of(SampleLibraries.RecordType type) {
            return new RecordTypeView(type.key(), type.name(), type.core(), type.records());
        }
    }

    @Schema(name = "SampleSystem", requiredProperties = {"systemId", "campaignId", "materials", "recordTypes"})
    record SystemView(
            @Schema(description = "The account's sample system", format = "uuid") String systemId,
            @Schema(description = "The account's sample campaign in it; null when it has none", format = "uuid",
                    types = {"string", "null"}) String campaignId,
            @ArraySchema(arraySchema = @Schema(description = "The sample library's ready materials"),
                    schema = @Schema(implementation = MaterialView.class)) List<MaterialView> materials,
            @ArraySchema(arraySchema = @Schema(description = "The sample library's record types: the core types first,"
                    + " in their fixed order, then the others by name"),
                    schema = @Schema(implementation = RecordTypeView.class)) List<RecordTypeView> recordTypes) {

        static SystemView of(SampleLibraries.SampleSystem system) {
            return new SystemView(system.systemId().toString(),
                    system.campaignId() == null ? null : system.campaignId().toString(),
                    system.materials().stream().map(material -> new MaterialView(material.id().toString(),
                            material.name())).toList(),
                    system.recordTypes().stream().map(RecordTypeView::of).toList());
        }
    }

    @Schema(name = "SampleRecordSummary", requiredProperties = {"id", "name", "materialName", "page"})
    record RecordSummaryView(
            @Schema(description = "The record's id", format = "uuid") String id,
            @Schema(description = "The record's name", example = "Fire Bolt") String name,
            @Schema(description = "The material it was read from", example = "SRD 5.2.1") String materialName,
            @Schema(description = "Its first page", format = "int32", minimum = "1") int page) {

        @Override
        public String toString() {
            return "RecordSummaryView[id=" + id + ", page=" + page + "]";
        }
    }

    @Schema(name = "SampleRecordPage", requiredProperties = {"recordType", "items", "total"})
    record RecordPageView(
            @Schema(description = "The record type listed") RecordTypeView recordType,
            @ArraySchema(schema = @Schema(implementation = RecordSummaryView.class)) List<RecordSummaryView> items,
            @Schema(description = "How many records the type has in all", format = "int64") long total) {
    }

    @Schema(name = "SampleRecordField", requiredProperties = {"name", "value"})
    record FieldView(@Schema(description = "The field's name") String name,
                     @Schema(description = "The field's value") String value) {

        @Override
        public String toString() {
            return "FieldView";
        }
    }

    @Schema(name = "SampleRecordReference", requiredProperties = {"versionId", "materialId", "materialName",
        "sectionPath", "page", "passageIds"})
    record ReferenceView(
            @Schema(description = "The material version the record was read from", format = "uuid") String versionId,
            @Schema(description = "The material", format = "uuid") String materialId,
            @Schema(description = "The material's name") String materialName,
            @ArraySchema(schema = @Schema(description = "A section title, outermost first")) List<String> sectionPath,
            @Schema(description = "The page", format = "int32", minimum = "1") int page,
            @ArraySchema(arraySchema = @Schema(description = "The record's passages at this place"), minItems = 1,
                    schema = @Schema(type = "string", format = "uuid")) List<String> passageIds) {

        static ReferenceView of(SampleLibraries.Reference reference) {
            return new ReferenceView(reference.versionId().toString(), reference.materialId().toString(),
                    reference.materialName(), reference.sectionPath(), reference.page(),
                    reference.passageIds().stream().map(UUID::toString).toList());
        }

        @Override
        public String toString() {
            return "ReferenceView[versionId=" + versionId + ", page=" + page + "]";
        }
    }

    @Schema(name = "SampleRecord", requiredProperties = {"id", "name", "recordType", "fields", "references"})
    record RecordView(
            @Schema(description = "The record's id", format = "uuid") String id,
            @Schema(description = "The record's name") String name,
            @Schema(description = "Its record type") RecordTypeView recordType,
            @ArraySchema(schema = @Schema(implementation = FieldView.class)) List<FieldView> fields,
            @ArraySchema(arraySchema = @Schema(description = "Where it was read from, in page order; each opens the"
                    + " source view on the ground of the sample campaign's scope (getScopeSourcePage)"),
                    schema = @Schema(implementation = ReferenceView.class)) List<ReferenceView> references) {

        static RecordView of(SampleLibraries.SampleRecord record) {
            return new RecordView(record.id().toString(), record.name(), RecordTypeView.of(record.type()),
                    record.fields().stream().map(field -> new FieldView(field.name(), field.value())).toList(),
                    record.references().stream().map(ReferenceView::of).toList());
        }

        @Override
        public String toString() {
            return "RecordView[id=" + id + ", fields=" + fields.size() + "]";
        }
    }

    @PostMapping(path = OPEN, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "openSampleLibrary", summary = "Opens the sample library (contract 1.89.0): the first"
            + " time, creates the account's sample system (\"D&D SRD 5.2.1 (exemplo)\") and a sample campaign in it, both"
            + " read-only for the library's content, and chooses the campaign as the current one; later, chooses that"
            + " same campaign. request.sample_unavailable (409) while the sample library is not set up, nothing"
            + " created;" + SESSION_SUMMARY,
            parameters = @Parameter(name = SESSION, in = ParameterIn.HEADER, description = "The session token",
                    schema = @Schema(type = "string")))
    ResponseEntity<OpenedView> open(@RequestBody(required = false) OpeningBody body) {
        Language language = body == null || body.language() == null ? Language.DEFAULT
                : Language.fromTag(body.language()).orElse(Language.DEFAULT);
        Library.Campaign campaign = samples.open(language);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new OpenedView(campaign.id().toString(), campaign.system().id().toString()));
    }

    @GetMapping(path = SYSTEM, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "getSampleSystem", summary = "The sample library as the account's sample system shows it"
            + " (contract 1.89.0): its ready materials and its record types with their record counts. request.not_found"
            + " (404) for any system but the account's sample system;" + SESSION_SUMMARY,
            parameters = @Parameter(name = SESSION, in = ParameterIn.HEADER, description = "The session token",
                    schema = @Schema(type = "string")))
    ResponseEntity<SystemView> system(
            @Parameter(description = "The account's sample system's id", schema = @Schema(type = "string",
                    format = "uuid")) @PathVariable("id") String id) {
        return found(parse(id).flatMap(samples::system).map(SystemView::of));
    }

    @GetMapping(path = RECORDS, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "listSampleRecords", summary = "The sample library's records of one record type (contract"
            + " 1.89.0), alphabetical by name, a page at a time. request.not_found (404) for any system but the account's"
            + " sample system, or a key the library has no type for; request.invalid (400) for a limit outside 1 to 50"
            + " or an offset outside 0 to 100000;" + SESSION_SUMMARY,
            parameters = {
                @Parameter(name = SESSION, in = ParameterIn.HEADER, description = "The session token",
                        schema = @Schema(type = "string")),
                @Parameter(name = "limit", in = ParameterIn.QUERY, description = "At most this many, 1 to 50",
                        schema = @Schema(type = "integer", format = "int32", minimum = "1", maximum = "50",
                                defaultValue = "20")),
                @Parameter(name = "offset", in = ParameterIn.QUERY, description = "How many to skip, 0 to 100000",
                        schema = @Schema(type = "integer", format = "int32", minimum = "0", maximum = "100000",
                                defaultValue = "0"))})
    ResponseEntity<RecordPageView> records(
            @Parameter(description = "The account's sample system's id", schema = @Schema(type = "string",
                    format = "uuid")) @PathVariable("id") String id,
            @Parameter(description = "The record type's key", schema = @Schema(type = "string",
                    pattern = "^[a-z][a-z0-9_]{0,31}$")) @PathVariable("key") String key,
            @Parameter(hidden = true) @RequestParam(value = "limit", required = false) String limit,
            @Parameter(hidden = true) @RequestParam(value = "offset", required = false) String offset) {
        int size = bounded(limit, DEFAULT_LIMIT, 1, MAX_LIMIT);
        int from = bounded(offset, 0, 0, MAX_OFFSET);
        return found(parse(id).flatMap(system -> samples.records(system, key, from, size))
                .map(page -> new RecordPageView(RecordTypeView.of(page.type()), page.items().stream()
                        .map(item -> new RecordSummaryView(item.id().toString(), item.name(), item.materialName(),
                                item.page())).toList(), page.total())));
    }

    @GetMapping(path = RECORD, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "getSampleRecord", summary = "One record of the sample library (contract 1.89.0): its"
            + " name, record type, fields and references, read-only. request.not_found (404) for any system but the"
            + " account's sample system, or a record that is not one of the library's;" + SESSION_SUMMARY,
            parameters = @Parameter(name = SESSION, in = ParameterIn.HEADER, description = "The session token",
                    schema = @Schema(type = "string")))
    ResponseEntity<RecordView> record(
            @Parameter(description = "The account's sample system's id", schema = @Schema(type = "string",
                    format = "uuid")) @PathVariable("id") String id,
            @Parameter(description = "The record's id", schema = @Schema(type = "string", format = "uuid"))
            @PathVariable("recordId") String recordId) {
        return found(parse(id).flatMap(system -> parse(recordId).flatMap(record -> samples.record(system, record)))
                .map(RecordView::of));
    }

    private static <T> ResponseEntity<T> found(Optional<T> found) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(found.orElseThrow(() -> new ApiException(ApiProblem.forStatus(404))));
    }

    private static Optional<UUID> parse(String id) {
        return id != null && UUID_TEXT.matcher(id).matches() ? Optional.of(UUID.fromString(id)) : Optional.empty();
    }

    private static int bounded(String text, int fallback, int min, int max) {
        if (text == null) {
            return fallback;
        }
        if (!NUMBER.matcher(text).matches() || Integer.parseInt(text) < min || Integer.parseInt(text) > max) {
            throw new ApiException(ApiProblem.forStatus(400));
        }
        return Integer.parseInt(text);
    }
}
