package io.github.gmshield.accounts.web;

import io.github.gmshield.accounts.service.IncidentNotices;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.time.Instant;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The security-incident notice shown now (Story 10.3), for any signed-in account. The session is checked by the request
 * edge ({@link LibraryOwnerFilter}).
 */
@RestController
@Tag(name = "account")
class IncidentNoticeController {

    static final String INCIDENT_NOTICE = "/api/v1/incident-notice";

    private final IncidentNotices notices;

    IncidentNoticeController(IncidentNotices notices) {
        this.notices = notices;
    }

    @Schema(name = "ShownIncidentNotice", requiredProperties = {"id", "textPtBr", "textEn", "publishedAt"})
    record ShownNotice(
            @Schema(description = "The notice's id") UUID id,
            @Schema(description = "The text in Brazilian Portuguese: plain text, 1 to 500 characters, one line")
            String textPtBr,
            @Schema(description = "The text in English: plain text, 1 to 500 characters, one line") String textEn,
            @Schema(description = "When it was published") Instant publishedAt) {
    }

    @Schema(name = "IncidentNotice", requiredProperties = {"notice"})
    record NoticeView(@Schema(description = "The notice shown now; null when none", nullable = true) ShownNotice notice) {
    }

    @GetMapping(path = INCIDENT_NOTICE, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "getIncidentNotice", summary = "The security-incident notice every signed-in screen shows"
            + " until an administrator withdraws it, or null (contract 1.88.0). Shown as text, never as HTML or a link."
            + " session.required (401) without a session, session.renewal_required (401) when the token must be renewed"
            + " first",
            parameters = @Parameter(name = "X-Session-Token", in = ParameterIn.HEADER,
                    description = "The session token", schema = @Schema(type = "string")))
    ResponseEntity<NoticeView> notice() {
        ShownNotice shown = notices.shown().map(notice -> new ShownNotice(notice.id(), notice.textPtBr(), notice.textEn(),
                notice.publishedAt())).orElse(null);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new NoticeView(shown));
    }
}
