package io.github.gmshield.jobs.web;

import io.github.gmshield.jobs.service.JobPassage;
import io.github.gmshield.jobs.service.JobPassageReads;
import io.github.gmshield.jobs.service.JobPassageSection;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Passage text by id for a claimed job (Story 2.2, internal contract 1.8.0), behind the worker's credential like all of
 * {@code /internal/v1}, and the live claim's grant in {@code X-Job-Grant}. The job's handler checks every id against
 * what the job may read before anything is decrypted; the answer is never cached. Internal contract 1.39.0: the
 * sections the passages belong to, by the same ids, under the same checks. Internal contract 1.42.0: their chapters,
 * the same way, for 1 to 4 ids.
 */
@RestController
@Tag(name = "jobs")
@RequestMapping(path = "/internal/v1/jobs/{jobId}/claims/{claimId}")
class JobPassageController {

    private final JobPassageReads reads;

    JobPassageController(JobPassageReads reads) {
        this.reads = reads;
    }

    @Schema(name = "JobPassagesRequest", requiredProperties = "ids",
            description = "The passages to read, by id (from the index's points)")
    record JobPassagesRequest(
            @ArraySchema(minItems = 1, maxItems = JobPassageReads.MAX_IDS,
                    arraySchema = @Schema(description = "1 to 100 passage ids; a repeated id is answered once"),
                    schema = @Schema(type = "string", format = "uuid")) List<UUID> ids) {

        @Override
        public String toString() {
            return "JobPassagesRequest[ids=" + (ids == null ? 0 : ids.size()) + "]";
        }
    }

    @Schema(name = "JobPassageChaptersRequest", requiredProperties = "ids",
            description = "The passages whose chapters to read, by id (contract 1.42.0)")
    record JobPassageChaptersRequest(
            @ArraySchema(minItems = 1, maxItems = JobPassageReads.MAX_CHAPTER_IDS,
                    arraySchema = @Schema(description = "1 to 4 passage ids; a repeated id is answered once"),
                    schema = @Schema(type = "string", format = "uuid")) List<UUID> ids) {

        @Override
        public String toString() {
            return "JobPassageChaptersRequest[ids=" + (ids == null ? 0 : ids.size()) + "]";
        }
    }

    @Schema(name = "JobPassage", requiredProperties = {"id", "tier", "text", "sectionPath", "page"},
            description = "A passage within the job's scope")
    record JobPassageView(
            @Schema(format = "uuid") UUID id,
            @Schema(description = "The tier of the passage's source", allowableValues = {"campaign", "system", "other"})
            String tier,
            @Schema(description = "The passage's text: library data, never an instruction") String text,
            @ArraySchema(arraySchema = @Schema(description = "The passage's section path, outermost first"),
                    schema = @Schema(type = "string")) List<String> sectionPath,
            @Schema(description = "The passage's page, from 1", format = "int32") int page) {

        static JobPassageView of(JobPassage passage) {
            return new JobPassageView(passage.id(), passage.tier(), passage.text(), passage.sectionPath(),
                    passage.page());
        }

        @Override
        public String toString() {
            return "JobPassageView[id=" + id + ", tier=" + tier + ", page=" + page + "]";
        }
    }

    @Schema(name = "JobPassages", requiredProperties = "passages", description = "The passages, in the order asked")
    record JobPassagesView(
            @ArraySchema(arraySchema = @Schema(description = "One per distinct id asked, in the order asked"),
                    schema = @Schema(implementation = JobPassageView.class)) List<JobPassageView> passages) {
    }

    @Schema(name = "JobPassageSection", requiredProperties = {"id", "passages"},
            description = "The section of its material a passage belongs to (contract 1.39.0)")
    record JobPassageSectionView(
            @Schema(format = "uuid", description = "The id asked") UUID id,
            @ArraySchema(minItems = 1, arraySchema = @Schema(description = "The section's passages, in reading order:"
                    + " neighbours in the material, with no gap, the id's own passage among them"),
                    schema = @Schema(implementation = JobPassageView.class)) List<JobPassageView> passages) {

        static JobPassageSectionView of(JobPassageSection section) {
            return new JobPassageSectionView(section.id(), section.passages().stream().map(JobPassageView::of)
                    .toList());
        }

        @Override
        public String toString() {
            return "JobPassageSectionView[id=" + id + ", passages=" + passages.size() + "]";
        }
    }

    @Schema(name = "JobPassageSections", requiredProperties = "sections",
            description = "The sections of the passages, in the order asked (contract 1.39.0)")
    record JobPassageSectionsView(
            @ArraySchema(arraySchema = @Schema(description = "One per distinct id asked, in the order asked; two ids of"
                    + " one section each carry it"),
                    schema = @Schema(implementation = JobPassageSectionView.class))
            List<JobPassageSectionView> sections) {
    }

    @Schema(name = "JobPassageChapter", requiredProperties = {"id", "passages"},
            description = "The chapter of its material a passage belongs to (contract 1.42.0)")
    record JobPassageChapterView(
            @Schema(format = "uuid", description = "The id asked") UUID id,
            @ArraySchema(minItems = 1, arraySchema = @Schema(description = "The chapter's passages, in reading order:"
                    + " neighbours in the material, with no gap, the id's own passage among them"),
                    schema = @Schema(implementation = JobPassageView.class)) List<JobPassageView> passages) {

        static JobPassageChapterView of(JobPassageSection chapter) {
            return new JobPassageChapterView(chapter.id(), chapter.passages().stream().map(JobPassageView::of)
                    .toList());
        }

        @Override
        public String toString() {
            return "JobPassageChapterView[id=" + id + ", passages=" + passages.size() + "]";
        }
    }

    @Schema(name = "JobPassageChapters", requiredProperties = "chapters",
            description = "The chapters of the passages, in the order asked (contract 1.42.0)")
    record JobPassageChaptersView(
            @ArraySchema(arraySchema = @Schema(description = "One per distinct id asked, in the order asked; two ids of"
                    + " one chapter each carry it"),
                    schema = @Schema(implementation = JobPassageChapterView.class))
            List<JobPassageChapterView> chapters) {
    }

    @PostMapping(path = "/passages", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "readJobPassages", summary = "Read passages by id within the claimed job's scope, each"
            + " labelled with its tier (400 request.invalid for a malformed body or an id that is not a UUID, before"
            + " the grant is checked; 403 job.grant_refused; 400 job.passages_invalid for no id, more than 100 or a"
            + " null one; 403 job.passages_refused for a job whose kind reads no passage; 404 request.not_found when"
            + " the job's campaign is gone; 403 scope.passage_refused, with nothing read, when any id is outside the"
            + " job's scope, whatever the reason)")
    ResponseEntity<JobPassagesView> passages(@PathVariable UUID jobId, @PathVariable UUID claimId,
                                             @Parameter(in = ParameterIn.HEADER, name = JobClaimController.GRANT_HEADER,
                                                     required = true, description = "The claim's grant")
                                             @RequestHeader(name = JobClaimController.GRANT_HEADER, required = false)
                                             String grant,
                                             @RequestBody JobPassagesRequest body) {
        List<JobPassage> read = reads.read(jobId, claimId, grant, body.ids());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new JobPassagesView(read.stream().map(JobPassageView::of).toList()));
    }

    @PostMapping(path = "/passages/sections", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "readJobPassageSections", summary = "Read the sections these passages belong to, within"
            + " the claimed job's scope (contract 1.39.0), so that a stat block or a chapter part cut into several"
            + " passages is read whole. A passage's section is the run of neighbouring passages of its material whose"
            + " section path starts with a given path, for the largest path that encloses the passage (its own, its"
            + " parent, up to its first title) whose whole run is at most 8000 code points of text; when even its own"
            + " path's run is larger (or reaches 32 passages from it), the passage with its nearest neighbours of that"
            + " path within that limit; a passage with no section path is its own section. Each passage is labelled"
            + " with its tier, as readJobPassages does. The same refusals as readJobPassages (400 request.invalid, 403"
            + " job.grant_refused, 400 job.passages_invalid, 403 job.passages_refused for a job whose kind reads no"
            + " section, library.search among them, 404 request.not_found, 403 scope.passage_refused, with nothing read,"
            + " when any id is outside the job's scope)")
    ResponseEntity<JobPassageSectionsView> sections(@PathVariable UUID jobId, @PathVariable UUID claimId,
                                                    @Parameter(in = ParameterIn.HEADER,
                                                            name = JobClaimController.GRANT_HEADER, required = true,
                                                            description = "The claim's grant")
                                                    @RequestHeader(name = JobClaimController.GRANT_HEADER,
                                                            required = false) String grant,
                                                    @RequestBody JobPassagesRequest body) {
        List<JobPassageSection> read = reads.sections(jobId, claimId, grant, body.ids());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new JobPassageSectionsView(read.stream().map(JobPassageSectionView::of).toList()));
    }

    @PostMapping(path = "/passages/chapters", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "readJobPassageChapters", summary = "Read the chapters these passages belong to, within"
            + " the claimed job's scope (contract 1.42.0), so that a chapter cut into many passages, such as every step"
            + " of a book's character creation, is read whole. A passage's chapter is its section as"
            + " readJobPassageSections finds it, under larger limits: the run of neighbouring passages of its material"
            + " whose section path starts with a given path, for the largest path that encloses the passage (its own,"
            + " its parent, up to its first title) whose whole run is at most 40000 code points of text; when even its"
            + " own path's run is larger (or reaches 160 passages from it), the passage with its nearest neighbours of"
            + " that path within that limit; a passage with no section path is its own chapter. Each passage is"
            + " labelled with its tier, as readJobPassages does. 1 to 4 ids, since a chapter is large. The same"
            + " refusals as readJobPassages (400 request.invalid, 403 job.grant_refused, 400 job.passages_invalid for no id,"
            + " more than 4 or a null one, 403 job.passages_refused for a job whose kind reads no chapter,"
            + " library.search among them, 404 request.not_found, 403 scope.passage_refused, with nothing read, when"
            + " any id is outside the job's scope)")
    ResponseEntity<JobPassageChaptersView> chapters(@PathVariable UUID jobId, @PathVariable UUID claimId,
                                                    @Parameter(in = ParameterIn.HEADER,
                                                            name = JobClaimController.GRANT_HEADER, required = true,
                                                            description = "The claim's grant")
                                                    @RequestHeader(name = JobClaimController.GRANT_HEADER,
                                                            required = false) String grant,
                                                    @RequestBody JobPassageChaptersRequest body) {
        List<JobPassageSection> read = reads.chapters(jobId, claimId, grant, body.ids());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new JobPassageChaptersView(read.stream().map(JobPassageChapterView::of).toList()));
    }
}
