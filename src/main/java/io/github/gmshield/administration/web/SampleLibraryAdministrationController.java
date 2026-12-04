package io.github.gmshield.administration.web;

import io.github.gmshield.accounts.service.Account;
import io.github.gmshield.administration.service.SampleLibrarySetUps;
import io.github.gmshield.administration.service.SampleLibrarySetUp;
import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.shared.service.ApiProblem;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RestController;

/**
 * The sample library's setup on the public API (Story 10.4, contract 1.89.0), for administrators only
 * ({@link AdministratorFilter}): the SRD PDF as the body, at most {@value #MAX_BYTES} bytes. The pipeline's command
 * {@code sample-library} calls it; nothing else does. Audited ({@value SampleLibrarySetUps#AUDIT_SET_UP}).
 */
@RestController
@Tag(name = "administration")
class SampleLibraryAdministrationController {

    static final String SAMPLE_LIBRARY = AdministratorFilter.ROUTES + "/sample-library";
    /** The largest file taken: one upload part (90 MiB). */
    static final int MAX_BYTES = 90 * 1024 * 1024;
    private static final byte[] PDF_MAGIC = {'%', 'P', 'D', 'F', '-'};
    private static final String PDF = "application/pdf";

    private final SampleLibrarySetUps samples;

    SampleLibraryAdministrationController(SampleLibrarySetUps samples) {
        this.samples = samples;
    }

    @Schema(name = "SampleLibrarySetUp", requiredProperties = {"systemId", "materialId", "state", "created"})
    record SetUpView(
            @Schema(description = "The reserved account's sample library system", format = "uuid") String systemId,
            @Schema(description = "The file's material in it", format = "uuid") String materialId,
            @Schema(description = "Its newest version, when it has one", format = "uuid", types = {"string", "null"})
            String versionId,
            @Schema(description = "That version's state", example = "waiting") String state,
            @Schema(description = "Whether the file was taken in now; false when it was set up already") boolean created) {

        static SetUpView of(SampleLibrarySetUp.Outcome outcome) {
            return new SetUpView(outcome.systemId().toString(), outcome.materialId().toString(),
                    outcome.versionId() == null ? null : outcome.versionId().toString(), outcome.state(),
                    outcome.created());
        }
    }

    @PostMapping(path = SAMPLE_LIBRARY, consumes = PDF, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "setUpSampleLibrary", summary = "Sets the sample library up with the D&D SRD 5.2.1 PDF"
            + " (contract 1.89.0), for administrators: creates the reserved account and its system when missing, and"
            + " takes the file in as that account's upload, accepted and its proposals approved once it reaches review."
            + " Idempotent by the file's SHA-256: the same file again stores nothing new (created false). Audited as"
            + " sample_library.set_up. request.invalid (400) for a body that is empty, not a PDF or over 90 MiB."
            + " request.not_found (404) for a caller who is not an administrator; session.required (401) without a"
            + " session, session.renewal_required (401) when the token must be renewed first",
            parameters = @Parameter(name = AdministratorFilter.SESSION, in = ParameterIn.HEADER,
                    description = "The session token", schema = @Schema(type = "string")),
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
                    content = @Content(mediaType = PDF, schema = @Schema(type = "string", format = "binary"))))
    ResponseEntity<SetUpView> setUp(
            @Parameter(hidden = true) @RequestAttribute(AdministratorFilter.ACTOR) Account actor,
            HttpServletRequest request) throws IOException {
        byte[] pdf = body(request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(SetUpView.of(samples.setUp(actor.id(), pdf)));
    }

    /** The body, refused with {@code request.invalid} when empty, over {@link #MAX_BYTES} or not a PDF. */
    private static byte[] body(HttpServletRequest request) throws IOException {
        long declared = request.getContentLengthLong();
        if (declared > MAX_BYTES) {
            throw invalid();
        }
        byte[] pdf;
        try (InputStream in = request.getInputStream()) {
            pdf = in.readNBytes(MAX_BYTES + 1);
        }
        if (pdf.length == 0 || pdf.length > MAX_BYTES || pdf.length < PDF_MAGIC.length
                || !Arrays.equals(pdf, 0, PDF_MAGIC.length, PDF_MAGIC, 0, PDF_MAGIC.length)) {
            throw invalid();
        }
        return pdf;
    }

    private static ApiException invalid() {
        return new ApiException(ApiProblem.forStatus(400));
    }
}
