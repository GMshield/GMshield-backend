package io.github.gmshield.exports.web;

import io.github.gmshield.exports.service.DataExports;
import io.github.gmshield.library.service.Language;
import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.shared.service.ApiProblem;
import io.github.gmshield.shared.service.ContentDispositions;
import io.github.gmshield.shared.service.OwnerContext;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.OutputStream;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * The account's data export (Story 8.6 part B, contract 1.76.0): ask for it, read where it stands, and download it
 * once. The owner is the session's account ({@code LibraryOwnerFilter}); another account's, an unknown, a malformed, an
 * expired or a delivered export is the same {@code request.not_found} (404). Every answer is {@code no-store}.
 */
@RestController
@Tag(name = "account")
class DataExportController {

    static final String EXPORT = "/api/v1/account/export";
    static final String FILE = "/api/v1/account/exports/{id}/file";
    private static final String SESSION_SUMMARY = " session.required (401) without a session.";
    private static final Pattern UUID_TEXT =
            Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    private static final Logger log = LoggerFactory.getLogger(DataExportController.class);

    private final DataExports exports;

    DataExportController(DataExports exports) {
        this.exports = exports;
    }

    @Schema(name = "DataExportRequest")
    record ExportRequest(
            @Schema(description = "The account's language, for the archive's README (LEIA-ME.md or README.md) and the"
                    + " names of core record types. Optional, pt-BR when absent", allowableValues = {"pt-BR", "en"},
                    defaultValue = "pt-BR", example = "pt-BR") String language) {
    }

    @Schema(name = "DataExport", requiredProperties = {"id", "state", "requestedAt", "readyAt", "expiresAt",
        "sizeBytes"})
    record ExportView(
            @Schema(description = "The export's id, which its download names", format = "uuid") String id,
            @Schema(description = "preparing (being written), ready (to download once) or failed (nothing kept; ask"
                    + " again)", allowableValues = {"preparing", "ready", "failed"}) String state,
            @Schema(description = "When it was asked for", format = "date-time") String requestedAt,
            @Schema(description = "When it became ready; null before", format = "date-time",
                    types = {"string", "null"}) String readyAt,
            @Schema(description = "Until when it is kept (24 hours after it was asked for); one complete download"
                    + " removes it before", format = "date-time") String expiresAt,
            @Schema(description = "The ZIP archive's size in bytes once ready; null before", format = "int64",
                    types = {"integer", "null"}) Long sizeBytes) {

        static ExportView of(DataExports.View view) {
            return new ExportView(view.id().toString(), view.state(), iso(view.requestedAt()), iso(view.readyAt()),
                    iso(view.expiresAt()), view.sizeBytes());
        }
    }

    @PostMapping(path = EXPORT, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "requestDataExport", summary = "Ask for an export of the account's data (contract"
            + " 1.76.0), prepared in the background as one ZIP archive: every artifact the account owns with every"
            + " version (JSON, and each version as Markdown), every conversation with all its turns and references,"
            + " the list of materials (never their originals, downloaded from each material's page) and every stored"
            + " roll, with a README. One export per account: while one is preparing it is answered as it is; a ready"
            + " or failed one is replaced (its file and row removed). 202 with the export, then read it with GET until"
            + " it is ready or failed. request.invalid (400) for a language not offered;" + SESSION_SUMMARY,
            parameters = @Parameter(name = "X-Session-Token", in = ParameterIn.HEADER,
                    description = "The session token", schema = @Schema(type = "string")),
            responses = @ApiResponse(responseCode = "202", description = "The export now preparing",
                    content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE,
                            schema = @Schema(implementation = ExportView.class))))
    ResponseEntity<ExportView> request(@RequestBody(required = false) ExportRequest body) {
        Language language = body == null || body.language() == null ? Language.DEFAULT
                : Language.fromTag(body.language())
                .orElseThrow(() -> new ApiException(ApiProblem.forStatus(400)));
        return ResponseEntity.status(HttpStatus.ACCEPTED).cacheControl(CacheControl.noStore())
                .body(ExportView.of(exports.request(language)));
    }

    @GetMapping(path = EXPORT, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "getDataExport", summary = "The account's export of its data (contract 1.76.0): preparing,"
            + " ready (with its size and until when it is kept) or failed. request.not_found (404) when there is none"
            + " (never asked for, delivered, or past its 24 hours);" + SESSION_SUMMARY,
            parameters = @Parameter(name = "X-Session-Token", in = ParameterIn.HEADER,
                    description = "The session token", schema = @Schema(type = "string")))
    ResponseEntity<ExportView> current() {
        DataExports.View view = exports.current().orElseThrow(() -> new ApiException(ApiProblem.forStatus(404)));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ExportView.of(view));
    }

    // No `produces`: a refusal is problem JSON, which a file's Accept would otherwise turn into a 406.
    @GetMapping(path = FILE)
    @Operation(operationId = "getDataExportFile", summary = "Download the account's ready export (contract 1.76.0): the"
            + " ZIP archive, streamed and decrypted one piece at a time, as an attachment named"
            + " gmshield-export-<date it was asked for>.zip, with Content-Length, no-store and nosniff. No Range. Once"
            + " the whole archive was sent, the export (file and row) is removed: a second download is not found; a"
            + " download cut part-way removes nothing. request.not_found (404) for an export that is not the account's"
            + " ready one (another account's, unknown, malformed, preparing, failed, expired or delivered);"
            + SESSION_SUMMARY,
            parameters = @Parameter(name = "X-Session-Token", in = ParameterIn.HEADER,
                    description = "The session token", schema = @Schema(type = "string")),
            responses = @ApiResponse(responseCode = "200", description = "The ZIP archive, as an attachment",
                    content = @Content(mediaType = "application/zip",
                            schema = @Schema(type = "string", format = "binary"))))
    void file(@Parameter(description = "The export's id", schema = @Schema(type = "string", format = "uuid"))
              @PathVariable("id") String id,
              @Parameter(hidden = true) HttpServletRequest request,
              @Parameter(hidden = true) HttpServletResponse response) throws IOException {
        DataExports.Download download = parse(id).flatMap(exports::download)
                .orElseThrow(() -> new ApiException(ApiProblem.forStatus(404)));
        response.setStatus(HttpStatus.OK.value());
        response.setContentType("application/zip");
        response.setContentLengthLong(download.size());
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION, ContentDispositions.attachment(fileName(download)));
        response.setHeader(HttpHeaders.CACHE_CONTROL, CacheControl.noStore().getHeaderValue());
        response.setHeader("X-Content-Type-Options", "nosniff");
        UUID owner = OwnerContext.require();
        if ("HEAD".equalsIgnoreCase(request.getMethod())) {
            // Spring runs a GET mapping for HEAD: the headers only, and the export stays (nobody received it).
            return;
        }
        try (OutputStream out = response.getOutputStream()) {
            download.writeTo(out);
            out.flush();
        } catch (IOException aborted) {
            // The client went away mid-stream (a cancelled download): the export stays, to be downloaded again.
            log.atInfo().addKeyValue("ownerId", owner).addKeyValue("exportId", download.exportId())
                    .log("export.download_aborted");
            return;
        } catch (RuntimeException missing) {
            // A piece went or could not be read meanwhile (another download completed, the export's time ended): the
            // answer is committed with its length, so the client sees a cut download; nothing more to say.
            log.atInfo().addKeyValue("ownerId", owner).addKeyValue("exportId", download.exportId())
                    .log("export.download_cut");
            return;
        }
        exports.delivered(download);
    }

    /** {@code gmshield-export-<the UTC date it was asked for>.zip}. */
    static String fileName(DataExports.Download download) {
        return "gmshield-export-" + download.requestedAt().atZone(ZoneOffset.UTC).toLocalDate() + ".zip";
    }

    private static String iso(Instant instant) {
        return instant == null ? null : instant.toString();
    }

    private static Optional<UUID> parse(String id) {
        return id != null && UUID_TEXT.matcher(id).matches() ? Optional.of(UUID.fromString(id)) : Optional.empty();
    }
}
