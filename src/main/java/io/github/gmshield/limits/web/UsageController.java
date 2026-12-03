package io.github.gmshield.limits.web;

import io.github.gmshield.limits.service.UsageLimits;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The session's account's use of its limits (Story 9.3). The owner is set by the request edge ({@code accounts.web}).
 */
@RestController
@Tag(name = "account")
class UsageController {

    static final String USAGE = "/api/v1/account/usage";

    private final UsageLimits limits;

    UsageController(UsageLimits limits) {
        this.limits = limits;
    }

    @Schema(name = "LimitUse", requiredProperties = {"value", "used", "resetsAt"},
            description = "The use of one limit (contract 1.79.0)")
    record UseView(
            @Schema(description = "The limit's value; nothing past it is accepted from an ordinary account",
                    format = "int64", example = "500") long value,
            @Schema(description = "What is used", format = "int64", minimum = "0", example = "480") long used,
            @Schema(description = "When the use goes back to 0; null when it never does", format = "date-time",
                    types = {"string", "null"}) String resetsAt) {

        static UseView of(UsageLimits.Use use) {
            return new UseView(use.value(), use.used(), use.resetsAt() == null ? null : use.resetsAt().toString());
        }
    }

    @Schema(name = "AccountUsage", requiredProperties = {"unlimited", "fileBytes", "storage", "pages", "questions"},
            description = "The account's use of its limits (contract 1.79.0)")
    record UsageView(
            @Schema(description = "True for an allowlisted account: its use is counted and never refused")
            boolean unlimited,
            @Schema(description = "The largest file, in bytes", format = "int64", example = "104857600")
            long fileBytes,
            @Schema(description = "The bytes of the account's materials") UseView storage,
            @Schema(description = "The pages processed this month, in Brasília time") UseView pages,
            @Schema(description = "The questions and drafts asked today, in Brasília time") UseView questions) {
    }

    @GetMapping(path = USAGE, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "getAccountUsage", summary = "The account's use of its limits, each with its value and, for"
            + " pages and questions, when it resets (contract 1.79.0). limit.account_unreadable (403) when the account's"
            + " tier cannot be read; session.required (401) without a session, session.renewal_required (401) when the"
            + " token must be renewed first",
            parameters = @Parameter(name = "X-Session-Token", in = ParameterIn.HEADER,
                    description = "The session token", schema = @Schema(type = "string")))
    ResponseEntity<UsageView> usage() {
        UsageLimits.Usage usage = limits.usage();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new UsageView(usage.unlimited(),
                usage.fileBytes(), UseView.of(usage.storage()), UseView.of(usage.pages()),
                UseView.of(usage.questions())));
    }
}
