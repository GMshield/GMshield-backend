package io.github.gmshield.administration.web;

import io.github.gmshield.accounts.service.Account;
import io.github.gmshield.accounts.service.AccountBlocks;
import io.github.gmshield.accounts.service.AccountDeletion;
import io.github.gmshield.accounts.service.Sessions;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.time.Duration;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * An administrator blocks, unblocks and deletes an account (Story 9.7), behind {@link AdministratorFilter};
 * {@link AccountBlocks} and {@link AccountDeletion} decide and change it.
 */
@RestController
@Tag(name = "administration")
class AccountActionsController {

    static final String BLOCK = AdministratorFilter.ROUTES + "/blocks/{accountId}";
    static final String PERMANENT = BLOCK + "/permanent";
    static final String ACCOUNT = AdministratorFilter.ROUTES + "/accounts/{accountId}";
    private static final String REFUSALS = " request.not_found (404) for an unknown account, and for a caller who is not an administrator, as for an"
            + " unknown address. integrity.failed (500) when the account's seal fails. session.required (401) without a"
            + " session, session.renewal_required (401) when the token must be renewed first";

    private final AccountBlocks blocks;
    private final AccountDeletion deletion;
    private final Sessions sessions;
    private final Duration reauthenticationWithin;

    /** The window is the one of one's own deletion; {@code accounts.web.AccountController} checks it at start. */
    AccountActionsController(AccountBlocks blocks, AccountDeletion deletion, Sessions sessions,
                             @Value("${gmshield.accounts.reauthentication-within}") Duration reauthenticationWithin) {
        this.blocks = blocks;
        this.deletion = deletion;
        this.sessions = sessions;
        this.reauthenticationWithin = reauthenticationWithin;
    }

    @PutMapping(BLOCK)
    @Operation(operationId = "blockAccount", summary = "Blocks an active account with no end date (contract 1.83.0), for"
            + " administrators: its sessions end and it cannot sign in; its library stays. 204 also when it is blocked"
            + " already. request.account_allowlisted (409) for an account on the allowlist, one's own included."
            + " request.account_not_eligible (409) in any other state, or when the account changed meanwhile." + REFUSALS,
            parameters = {
                @Parameter(name = AdministratorFilter.SESSION, in = ParameterIn.HEADER,
                        description = "The session token", schema = @Schema(type = "string")),
                @Parameter(name = "accountId", in = ParameterIn.PATH, required = true, description = "The account's id",
                        schema = @Schema(type = "string", format = "uuid"))},
            responses = @ApiResponse(responseCode = "204", description = "The account is blocked"))
    ResponseEntity<Void> block(
            @Parameter(hidden = true) @RequestAttribute(AdministratorFilter.ACTOR) Account actor,
            @Parameter(hidden = true) @PathVariable("accountId") String accountId) {
        blocks.block(actor.id(), AccountPaths.id(accountId));
        return AccountPaths.done();
    }

    @PutMapping(PERMANENT)
    @Operation(operationId = "keepAccountBlocked", summary = "Makes an automatic block permanent (contract 1.84.0), for"
            + " administrators: it no longer ends by itself. 204 also when the block has no end already."
            + " request.account_allowlisted (409) for an account on the allowlist, one's own included."
            + " request.account_not_eligible (409) in any other state, or when the account changed meanwhile." + REFUSALS,
            parameters = {
                @Parameter(name = AdministratorFilter.SESSION, in = ParameterIn.HEADER,
                        description = "The session token", schema = @Schema(type = "string")),
                @Parameter(name = "accountId", in = ParameterIn.PATH, required = true, description = "The account's id",
                        schema = @Schema(type = "string", format = "uuid"))},
            responses = @ApiResponse(responseCode = "204", description = "The account is blocked with no end"))
    ResponseEntity<Void> keep(
            @Parameter(hidden = true) @RequestAttribute(AdministratorFilter.ACTOR) Account actor,
            @Parameter(hidden = true) @PathVariable("accountId") String accountId) {
        blocks.keep(actor.id(), AccountPaths.id(accountId));
        return AccountPaths.done();
    }

    @DeleteMapping(BLOCK)
    @Operation(operationId = "unblockAccount", summary = "Unblocks a blocked account (contract 1.83.0), for administrators:"
            + " it can sign in again, with its library as it was; no session from before comes back. 204 also when it is"
            + " active already. request.account_not_eligible (409) in any other state, or when the account changed"
            + " meanwhile." + REFUSALS,
            parameters = {
                @Parameter(name = AdministratorFilter.SESSION, in = ParameterIn.HEADER,
                        description = "The session token", schema = @Schema(type = "string")),
                @Parameter(name = "accountId", in = ParameterIn.PATH, required = true, description = "The account's id",
                        schema = @Schema(type = "string", format = "uuid"))},
            responses = @ApiResponse(responseCode = "204", description = "The account is active"))
    ResponseEntity<Void> unblock(
            @Parameter(hidden = true) @RequestAttribute(AdministratorFilter.ACTOR) Account actor,
            @Parameter(hidden = true) @PathVariable("accountId") String accountId) {
        blocks.unblock(actor.id(), AccountPaths.id(accountId));
        return AccountPaths.done();
    }

    @DeleteMapping(ACCOUNT)
    @Operation(operationId = "deleteAccountAsAdministrator", summary = "Deletes an account and everything it holds, with no"
            + " undo (contract 1.83.0), for administrators; the process is the one of deleteAccount. It needs the caller's"
            + " fresh sign-in, at most 10 minutes ago, else session.reauthentication_required (403). 204 also when it is"
            + " being deleted already. request.account_allowlisted (409) for an account on the allowlist, one's own"
            + " included. request.account_not_eligible (409) when the account changed meanwhile." + REFUSALS,
            parameters = {
                @Parameter(name = AdministratorFilter.SESSION, in = ParameterIn.HEADER,
                        description = "The session token", schema = @Schema(type = "string")),
                @Parameter(name = "accountId", in = ParameterIn.PATH, required = true, description = "The account's id",
                        schema = @Schema(type = "string", format = "uuid"))},
            responses = @ApiResponse(responseCode = "204", description = "The account is being deleted"))
    ResponseEntity<Void> delete(
            @Parameter(hidden = true) @RequestAttribute(AdministratorFilter.ACTOR) Account actor,
            @Parameter(hidden = true) @RequestHeader(name = AdministratorFilter.SESSION, required = false) String token,
            @Parameter(hidden = true) @PathVariable("accountId") String accountId) {
        UUID id = AccountPaths.id(accountId);
        sessions.requireFresh(token, reauthenticationWithin);
        deletion.deleteBy(actor.id(), id);
        return AccountPaths.done();
    }
}
