package io.github.gmshield.administration.web;

import io.github.gmshield.accounts.service.Account;
import io.github.gmshield.accounts.service.IncidentNotices;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.time.Instant;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * The security-incident notice (Story 10.3), behind {@link AdministratorFilter}: publish, mail, withdraw and read it with
 * its mailing's progress. {@link IncidentNotices} decides and changes it.
 */
@RestController
@Tag(name = "administration")
class IncidentNoticeAdministrationController {

    static final String NOTICES = AdministratorFilter.ROUTES + "/incident-notice";
    static final String NOTICE = NOTICES + "/{noticeId}";
    static final String MAIL = NOTICE + "/mail";
    private static final String REFUSALS = " request.not_found (404) for a caller who is not an administrator, as for an"
            + " unknown address. session.required (401) without a session, session.renewal_required (401) when the token"
            + " must be renewed first";
    private static final String UNKNOWN = " request.not_found (404) for an unknown notice.";

    private final IncidentNotices notices;

    IncidentNoticeAdministrationController(IncidentNotices notices) {
        this.notices = notices;
    }

    @Schema(name = "AdministrationIncidentMail", requiredProperties = {"state", "total", "sent", "failed", "continuesBy",
            "startedAt", "endedAt"})
    record MailView(
            @Schema(description = "sending; waiting (the incident share of the day's mails is used, or a failed"
                    + " delivery waits out its back-off; see continuesBy); finished; or stopped (the notice was withdrawn"
                    + " first)",
                    allowableValues = {"sending", "waiting", "finished", "stopped"}) String state,
            @Schema(description = "The confirmed accounts, active or blocked, when sending started; at least sent plus"
                    + " failed") int total,
            @Schema(description = "The mails handed over") int sent,
            @Schema(description = "The mails that failed three rounds") int failed,
            @Schema(description = "While waiting, the earliest time sending goes on (not before it); otherwise null",
                    nullable = true)
            Instant continuesBy,
            @Schema(description = "When sending started") Instant startedAt,
            @Schema(description = "When it finished or was stopped; null while sending", nullable = true) Instant endedAt) {
    }

    @Schema(name = "AdministrationIncidentNotice", requiredProperties = {"id", "textPtBr", "textEn", "publishedAt",
            "withdrawnAt", "mail"})
    record NoticeItem(
            @Schema(description = "The notice's id") UUID id,
            @Schema(description = "The text in Brazilian Portuguese") String textPtBr,
            @Schema(description = "The text in English") String textEn,
            @Schema(description = "When it was published") Instant publishedAt,
            @Schema(description = "When it was withdrawn; null while it is shown", nullable = true) Instant withdrawnAt,
            @Schema(description = "Its mailing; null when it was never asked", nullable = true) MailView mail) {

        static NoticeItem of(IncidentNotices.Notice notice) {
            IncidentNotices.Mail mail = notice.mail();
            return new NoticeItem(notice.id(), notice.textPtBr(), notice.textEn(), notice.publishedAt(),
                    notice.withdrawnAt(), mail == null ? null : new MailView(mail.state(), mail.total(), mail.sent(),
                    mail.failed(), mail.continuesBy(), mail.startedAt(), mail.endedAt()));
        }
    }

    @Schema(name = "AdministrationIncidentNoticeView", requiredProperties = "notice")
    record NoticeView(@Schema(description = "The notice published last, shown or withdrawn; null when none",
            nullable = true) NoticeItem notice) {
    }

    @Schema(name = "AdministrationIncidentNoticeRequest", requiredProperties = {"textPtBr", "textEn"})
    record PublishRequest(
            @Schema(description = "The text in Brazilian Portuguese: plain text, 1 to 500 characters, no line break")
            String textPtBr,
            @Schema(description = "The text in English: plain text, 1 to 500 characters, no line break") String textEn,
            @Schema(description = "Whether to also mail it to every confirmed account; absent: false") Boolean mail) {
    }

    @GetMapping(path = NOTICES, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "readAdministrationIncidentNotice", summary = "The security-incident notice published last,"
            + " shown or withdrawn, with its mailing's progress, or null (contract 1.88.0), for administrators."
            + REFUSALS,
            parameters = @Parameter(name = AdministratorFilter.SESSION, in = ParameterIn.HEADER,
                    description = "The session token", schema = @Schema(type = "string")))
    ResponseEntity<NoticeView> read() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new NoticeView(notices.latest().map(NoticeItem::of).orElse(null)));
    }

    @PostMapping(path = NOTICES, consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "publishIncidentNotice", summary = "Publishes a security-incident notice, shown on every"
            + " signed-in screen from its next read until it is withdrawn, and with mail true also starts mailing it"
            + " (contract 1.88.0), for administrators. Audited as incident.published (and incident.mail_started)."
            + " request.invalid (400, params field textPtBr or textEn, min, max) for a text that is empty, longer than 500"
            + " characters or holds a line break. request.notice_published (409) while another notice is shown." + REFUSALS,
            parameters = @Parameter(name = AdministratorFilter.SESSION, in = ParameterIn.HEADER,
                    description = "The session token", schema = @Schema(type = "string")),
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
                    content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE,
                            schema = @Schema(implementation = PublishRequest.class))),
            responses = @ApiResponse(responseCode = "201", description = "The notice is published",
                    content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE,
                            schema = @Schema(implementation = NoticeItem.class))))
    ResponseEntity<NoticeItem> publish(
            @Parameter(hidden = true) @RequestAttribute(AdministratorFilter.ACTOR) Account actor,
            @RequestBody PublishRequest body) {
        IncidentNotices.Notice published = notices.publish(actor.id(), body.textPtBr(), body.textEn(),
                Boolean.TRUE.equals(body.mail()));
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore())
                .body(NoticeItem.of(published));
    }

    @PostMapping(path = MAIL, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "mailIncidentNotice", summary = "Starts mailing the shown notice to every confirmed account,"
            + " active or blocked, a little at a time within the day's mail total, and answers it with its progress"
            + " (contract 1.88.0), for administrators. Audited as incident.mail_started. request.notice_not_sendable (409)"
            + " when it was mailed already or was withdrawn." + UNKNOWN + REFUSALS,
            parameters = {
                @Parameter(name = AdministratorFilter.SESSION, in = ParameterIn.HEADER,
                        description = "The session token", schema = @Schema(type = "string")),
                @Parameter(name = "noticeId", in = ParameterIn.PATH, required = true, description = "The notice's id",
                        schema = @Schema(type = "string", format = "uuid"))})
    ResponseEntity<NoticeItem> mail(
            @Parameter(hidden = true) @RequestAttribute(AdministratorFilter.ACTOR) Account actor,
            @Parameter(hidden = true) @PathVariable("noticeId") String noticeId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(NoticeItem.of(notices.mail(actor.id(), AccountPaths.id(noticeId))));
    }

    @DeleteMapping(NOTICE)
    @Operation(operationId = "withdrawIncidentNotice", summary = "Withdraws the notice: it leaves every screen from its"
            + " next read, and the mails not sent yet are stopped (contract 1.88.0), for administrators. Audited as"
            + " incident.withdrawn with the count sent. 204 also when it was withdrawn already, not audited again."
            + UNKNOWN + REFUSALS,
            parameters = {
                @Parameter(name = AdministratorFilter.SESSION, in = ParameterIn.HEADER,
                        description = "The session token", schema = @Schema(type = "string")),
                @Parameter(name = "noticeId", in = ParameterIn.PATH, required = true, description = "The notice's id",
                        schema = @Schema(type = "string", format = "uuid"))},
            responses = @ApiResponse(responseCode = "204", description = "The notice is withdrawn"))
    ResponseEntity<Void> withdraw(
            @Parameter(hidden = true) @RequestAttribute(AdministratorFilter.ACTOR) Account actor,
            @Parameter(hidden = true) @PathVariable("noticeId") String noticeId) {
        notices.withdraw(actor.id(), AccountPaths.id(noticeId));
        return AccountPaths.done();
    }
}
