package io.github.gmshield.administration.web;

import io.github.gmshield.accounts.service.Account;
import io.github.gmshield.accounts.service.Allowlist;
import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.shared.service.ApiProblem;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RestController;

/** Who is on the allowlist (Story 9.6), behind {@link AdministratorFilter}; {@link Allowlist} decides and changes it. */
@RestController
@Tag(name = "administration")
class AllowlistController {

    static final String ENTRY = AdministratorFilter.ROUTES + "/allowlist/{accountId}";
    private static final String REFUSALS = " request.account_not_eligible (409) also when the account changed meanwhile."
            + " request.not_found (404) for an unknown account, and for a caller who is not an administrator, as for an"
            + " unknown address. integrity.failed (500) when the account's seal fails. session.required (401) without a"
            + " session, session.renewal_required (401) when the token must be renewed first";
    private static final Pattern UUID_TEXT =
            Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    private final Allowlist allowlist;

    AllowlistController(Allowlist allowlist) {
        this.allowlist = allowlist;
    }

    @PutMapping(ENTRY)
    @Operation(operationId = "addToAllowlist", summary = "Puts an account on the allowlist, so it is an administrator from"
            + " its next request, after a renewal (contract 1.82.0), for administrators. 204 also when it is on it already."
            + " request.account_not_eligible (409) unless the account is active and confirmed." + REFUSALS,
            parameters = {
                @Parameter(name = AdministratorFilter.SESSION, in = ParameterIn.HEADER,
                        description = "The session token", schema = @Schema(type = "string")),
                @Parameter(name = "accountId", in = ParameterIn.PATH, required = true, description = "The account's id",
                        schema = @Schema(type = "string", format = "uuid"))},
            responses = @ApiResponse(responseCode = "204", description = "The account is on the allowlist"))
    ResponseEntity<Void> add(
            @Parameter(hidden = true) @RequestAttribute(AdministratorFilter.ACTOR) Account actor,
            @Parameter(hidden = true) @PathVariable("accountId") String accountId) {
        allowlist.add(actor.id(), id(accountId));
        return done();
    }

    @DeleteMapping(ENTRY)
    @Operation(operationId = "removeFromAllowlist", summary = "Takes an account, blocked or not, off the allowlist, so it"
            + " is ordinary from its next request, after a renewal (contract 1.82.0), for administrators; their own"
            + " account too. 204 also when it is not on it. request.last_administrator (409) when no other active,"
            + " confirmed administrator would be left. request.account_not_eligible (409) when the account is being"
            + " deleted." + REFUSALS,
            parameters = {
                @Parameter(name = AdministratorFilter.SESSION, in = ParameterIn.HEADER,
                        description = "The session token", schema = @Schema(type = "string")),
                @Parameter(name = "accountId", in = ParameterIn.PATH, required = true, description = "The account's id",
                        schema = @Schema(type = "string", format = "uuid"))},
            responses = @ApiResponse(responseCode = "204", description = "The account is not on the allowlist"))
    ResponseEntity<Void> remove(
            @Parameter(hidden = true) @RequestAttribute(AdministratorFilter.ACTOR) Account actor,
            @Parameter(hidden = true) @PathVariable("accountId") String accountId) {
        allowlist.remove(actor.id(), id(accountId));
        return done();
    }

    private static UUID id(String text) {
        if (!UUID_TEXT.matcher(text).matches()) {
            throw new ApiException(ApiProblem.forStatus(HttpStatus.NOT_FOUND.value()));
        }
        return UUID.fromString(text);
    }

    private static ResponseEntity<Void> done() {
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }
}
