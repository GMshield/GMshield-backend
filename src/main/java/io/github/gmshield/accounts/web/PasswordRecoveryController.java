package io.github.gmshield.accounts.web;

import io.github.gmshield.accounts.service.AccountProblems;
import io.github.gmshield.accounts.service.ClientAddress;
import io.github.gmshield.accounts.service.PasswordRecovery;
import io.github.gmshield.library.service.Language;
import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.shared.service.ApiProblem;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * Recovery of a forgotten password (Story 8.3), called by the frontend only. The address, the link's token and the
 * password travel in JSON bodies and never in a URL; every answer is {@code no-store}. While password sign-up is closed,
 * every route answers {@code request.sign_up_closed} (404), checked first.
 */
@RestController
@Tag(name = "password-recovery")
class PasswordRecoveryController {

    static final String REQUEST = "/api/v1/password-recovery";
    static final String CHECK = "/api/v1/password-recovery/check";
    static final String RESET = "/api/v1/password-recovery/reset";

    private final PasswordRecovery recovery;

    PasswordRecoveryController(PasswordRecovery recovery) {
        this.recovery = recovery;
    }

    @Schema(name = "PasswordRecoveryRequest", requiredProperties = "email")
    record RecoveryRequest(
            @Schema(description = "The address of the account; at most 254 characters, compared without case") String email,
            @Schema(description = "The interface's language: the mail is in it. Optional, pt-BR when absent",
                    allowableValues = {"pt-BR", "en"}, defaultValue = "pt-BR", example = "pt-BR") String language) {

        @Override
        public String toString() {
            return "RecoveryRequest[hidden]";
        }
    }

    @Schema(name = "PasswordRecoveryCheck", requiredProperties = "token")
    record RecoveryCheck(@Schema(description = "The token of the recovery link") String token) {

        @Override
        public String toString() {
            return "RecoveryCheck[hidden]";
        }
    }

    @Schema(name = "PasswordRecoveryReset", requiredProperties = {"token", "password"})
    record RecoveryReset(
            @Schema(description = "The token of the recovery link") String token,
            @Schema(description = "The new password: 12 to 128 characters (code points, in NFC), with an uppercase"
                    + " letter, a digit and a special character, not known from breaches; a refusal leaves the link usable") String password) {

        @Override
        public String toString() {
            return "RecoveryReset[hidden]";
        }
    }

    @PostMapping(path = REQUEST, consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "requestPasswordRecovery", summary = "Ask for a password-recovery link: the same 202 whatever"
            + " the address; an account with a password gets a link that works once for 30 minutes, an account that signs"
            + " in only with Google a mail that says so",
            responses = {@ApiResponse(responseCode = "202", description = "Answered; nothing is said about the address"),
                @ApiResponse(responseCode = GuardDocs.TOO_MANY, description = GuardDocs.REQUESTS,
                    headers = @Header(name = GuardDocs.RETRY_AFTER, description = GuardDocs.RETRY_AFTER_DESCRIPTION,
                            schema = @Schema(type = "integer")),
                    content = @Content(mediaType = GuardDocs.PROBLEM_MEDIA_TYPE, schema = @Schema(ref = GuardDocs.PROBLEM)))})
    ResponseEntity<Void> request(@RequestBody RecoveryRequest request,
            @Parameter(description = GuardDocs.CLIENT_ADDRESS)
            @RequestHeader(name = ClientAddress.HEADER, required = false) String clientAddress) {
        requireOpen();
        recovery.request(request.email(), language(request.language()), ClientAddress.of(clientAddress));
        return ResponseEntity.status(HttpStatus.ACCEPTED).cacheControl(CacheControl.noStore()).build();
    }

    @PostMapping(path = CHECK, consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "checkPasswordRecovery", summary = "Check a recovery link without using it",
            responses = @ApiResponse(responseCode = "204", description = "The link can be used"))
    ResponseEntity<Void> check(@RequestBody RecoveryCheck request) {
        requireOpen();
        recovery.check(request.token());
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @PostMapping(path = RESET, consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "resetPassword", summary = "Set a new password with a recovery link: every session of the"
            + " account ends, an unconfirmed account becomes active, and a new session starts; the link then stops working")
    ResponseEntity<SignInController.SessionGrant> reset(@RequestBody RecoveryReset request) {
        requireOpen();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(SignInController.SessionGrant.of(recovery.reset(request.token(), request.password())));
    }

    /** The switch first: a closed recovery answers request.sign_up_closed whatever the body holds. */
    private void requireOpen() {
        if (!recovery.open()) {
            throw new ApiException(AccountProblems.SIGN_UP_CLOSED);
        }
    }

    private static Language language(String tag) {
        return tag == null || tag.isBlank() ? Language.DEFAULT
                : Language.fromTag(tag).orElseThrow(() -> new ApiException(ApiProblem.forStatus(400)));
    }
}
