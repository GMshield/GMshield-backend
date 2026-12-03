package io.github.gmshield.administration.web;

import io.github.gmshield.administration.service.AuditReads;
import io.github.gmshield.audit.service.AuditEntry;
import io.github.gmshield.audit.service.AuditLog;
import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.shared.service.ApiProblem;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** The audit log for administrators (Story 9.1), behind {@link AdministratorFilter}: read only. */
@RestController
@Tag(name = "administration")
class AuditController {

    static final String AUDIT = AdministratorFilter.ROUTES + "/audit";
    private static final int DEFAULT_LIMIT = 20;
    private static final int MAX_LIMIT = 50;
    private static final int MAX_OFFSET = 100_000;
    private static final Pattern NUMBER = Pattern.compile("[0-9]{1,6}");

    private final AuditReads audit;

    AuditController(AuditReads audit) {
        this.audit = audit;
    }

    @Schema(name = "AuditItem", requiredProperties = {"id", "at", "action", "actorId", "actorUsername", "accountId",
        "accountUsername", "details"})
    record AuditItem(
            @Schema(description = "The entry's id") UUID id,
            @Schema(description = "When it happened") Instant at,
            @Schema(description = "What happened, area.event", example = "account.allowlisted") String action,
            @Schema(description = "The account that acted; null for the system, the installation, and entries from before"
                    + " contract 1.78.0", nullable = true) UUID actorId,
            @Schema(description = "The actor's current username; null without an actor or when its account is gone",
                    nullable = true, example = "mestre_ana") String actorUsername,
            @Schema(description = "The account concerned; null when none is", nullable = true) UUID accountId,
            @Schema(description = "Its current username; null when none is concerned or the account is gone",
                    nullable = true, example = "mestre_ana") String accountUsername,
            @Schema(description = "Ids, whole numbers, flags and short codes by name", types = {"object"},
                    additionalProperties = Schema.AdditionalPropertiesValue.TRUE)
            Map<String, Object> details) {

        static AuditItem of(AuditReads.Item item) {
            AuditEntry entry = item.entry();
            return new AuditItem(entry.id(), entry.at(), entry.action(), entry.actorId(), item.actorUsername(),
                    entry.accountId(), item.accountUsername(), entry.details());
        }
    }

    @Schema(name = "AuditPage", requiredProperties = {"items", "total"})
    record AuditPageView(
            @Schema(description = "The entries, newest first") List<AuditItem> items,
            @Schema(description = "How many entries match in all", example = "42") long total) {
    }

    @GetMapping(path = AUDIT, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "listAuditEntries", summary = "The audit log, newest first by time then id (contract 1.78.0),"
            + " for administrators; request.not_found (404) for any other account, as for an unknown address."
            + " request.invalid (400) for a limit, offset or action outside its form; a username no account has answers"
            + " an empty page. session.required (401) without a session, session.renewal_required (401) when the token"
            + " must be renewed first",
            parameters = {
                @Parameter(name = AdministratorFilter.SESSION, in = ParameterIn.HEADER,
                        description = "The session token", schema = @Schema(type = "string")),
                @Parameter(name = "action", in = ParameterIn.QUERY, description = "Only this action, area.event",
                        schema = @Schema(type = "string")),
                @Parameter(name = "account", in = ParameterIn.QUERY, description = "Only entries that concern the account"
                        + " with exactly this username, whatever its case", schema = @Schema(type = "string")),
                @Parameter(name = "limit", in = ParameterIn.QUERY, description = "At most this many, 1 to 50",
                        schema = @Schema(type = "integer", format = "int32", minimum = "1", maximum = "50",
                                defaultValue = "20")),
                @Parameter(name = "offset", in = ParameterIn.QUERY, description = "How many to skip, 0 to 100000, for a"
                        + " numbered page", schema = @Schema(type = "integer", format = "int32", minimum = "0",
                                maximum = "100000", defaultValue = "0"))})
    ResponseEntity<AuditPageView> list(
            @Parameter(hidden = true) @RequestParam(value = "action", required = false) String action,
            @Parameter(hidden = true) @RequestParam(value = "account", required = false) String account,
            @Parameter(hidden = true) @RequestParam(value = "limit", required = false) String limit,
            @Parameter(hidden = true) @RequestParam(value = "offset", required = false) String offset) {
        if (action != null && !AuditLog.validAction(action)) {
            throw invalid();
        }
        int size = number(limit, DEFAULT_LIMIT, 1, MAX_LIMIT);
        int from = number(offset, 0, 0, MAX_OFFSET);
        AuditReads.Page page = audit.page(action, account, from, size);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new AuditPageView(page.items().stream().map(AuditItem::of).toList(), page.total()));
    }

    private static int number(String text, int absent, int min, int max) {
        if (text == null) {
            return absent;
        }
        if (!NUMBER.matcher(text).matches()) {
            throw invalid();
        }
        int value = Integer.parseInt(text);
        if (value < min || value > max) {
            throw invalid();
        }
        return value;
    }

    private static ApiException invalid() {
        return new ApiException(ApiProblem.forStatus(HttpStatus.BAD_REQUEST.value()));
    }
}
