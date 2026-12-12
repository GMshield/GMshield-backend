package io.github.gmshield.accounts.web;

import io.github.gmshield.accounts.service.Account;
import io.github.gmshield.accounts.service.AccountProblems;
import io.github.gmshield.accounts.service.ClientAddress;
import io.github.gmshield.accounts.service.SignIn;
import io.github.gmshield.accounts.service.SignUp;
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
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * Sign-up with a password and the confirmation of its address (Story 8.1), called by the frontend only. The
 * password, the address and the link's token travel in JSON bodies and never in a URL; every answer is
 * {@code no-store}. While the switch is off, the sign-up, the resend and the confirmation answer
 * {@code request.sign_up_closed} (404), and {@code GET /api/v1/sign-up} says so.
 */
@RestController
@Tag(name = "sign-up")
class SignUpController {

    static final String SIGN_UP = "/api/v1/sign-up";
    static final String CONFIRM = "/api/v1/sign-up/confirm";
    static final String RESEND = "/api/v1/sign-up/resend";

    private final SignUp signUp;

    SignUpController(SignUp signUp) {
        this.signUp = signUp;
    }

    @Schema(name = "SignUpAvailability", requiredProperties = "open")
    record SignUpAvailability(
            @Schema(description = "Whether password sign-up is open: when false, the sign-up and the confirmation"
                    + " answer request.sign_up_closed (404)", example = "true") boolean open) {
    }

    @Schema(name = "SignUpRequest", requiredProperties = {"username", "email", "password", "termsAccepted"})
    record SignUpRequest(
            @Schema(description = "3 to 24 characters: letters a to z in upper or lower case, digits, \"_\", \".\" and"
                    + " \"-\"; unique whatever the case, shown as typed", example = "mestre_ana") String username,
            @Schema(description = "The email address the confirmation link goes to; at most 254 characters") String email,
            @Schema(description = "12 to 128 characters (code points, in NFC), with an uppercase letter, a digit"
                    + " and a special character, not known from breaches") String password,
            @Schema(description = "The visitor accepted the terms of use and the privacy notice") Boolean termsAccepted,
            @Schema(description = "The version of the terms of use and the privacy notice that was shown: their date. One"
                    + " that is no longer the current one, this example, is request.terms_outdated (409) and nothing is"
                    + " created. Absent: the draft from before contract 1.87.0", example = SignIn.TERMS_VERSION)
            String termsVersion,
            @Schema(description = "The interface's language: the mail is in it. Since contract 1.90.0 it names nothing"
                    + " else (a new account starts with no system and no campaign, its first-run guidance open)."
                    + " Optional, pt-BR when absent", allowableValues = {"pt-BR", "en"}, defaultValue = "pt-BR",
                    example = "pt-BR") String language) {

        @Override
        public String toString() {
            return "SignUpRequest[hidden]";
        }
    }

    @Schema(name = "SignUpAccepted", requiredProperties = "pending")
    record SignUpAccepted(
            @Schema(description = "An opaque token for POST /api/v1/sign-up/resend, valid for 1 hour; it names only the"
                    + " account the answer concerned and is the same kind of value whatever the address. Keep it out of"
                    + " URLs and logs") String pending) {

        @Override
        public String toString() {
            return "SignUpAccepted[hidden]";
        }
    }

    @Schema(name = "ResendSignUp", requiredProperties = "pending")
    record ResendSignUp(
            @Schema(description = "The pending token of a sign-up's 202 answer") String pending,
            @Schema(description = "The interface's language: the mail is in it. Optional, pt-BR when absent",
                    allowableValues = {"pt-BR", "en"}, defaultValue = "pt-BR", example = "pt-BR") String language) {

        @Override
        public String toString() {
            return "ResendSignUp[hidden]";
        }
    }

    @Schema(name = "ConfirmSignUp", requiredProperties = {"token", "password"})
    record ConfirmSignUp(
            @Schema(description = "The token of the confirmation link") String token,
            @Schema(description = "The password chosen at sign-up; a wrong one is request.password_wrong and the link"
                    + " stays usable") String password) {

        @Override
        public String toString() {
            return "ConfirmSignUp[hidden]";
        }
    }

    @GetMapping(path = SIGN_UP, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "getSignUpAvailability", summary = "Whether password sign-up is open")
    ResponseEntity<SignUpAvailability> availability() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new SignUpAvailability(signUp.open()));
    }

    @PostMapping(path = SIGN_UP, consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "signUp", summary = "Sign up with a password: the same 202 whatever the address, and a"
            + " mail to it (a confirmation link, or a notice that the address has an account)",
            responses = {@ApiResponse(responseCode = "202", description = "The mail is sent; the answer is the same"
                    + " whatever the address, with a pending token for the resend"),
                @ApiResponse(responseCode = GuardDocs.TOO_MANY, description = GuardDocs.REQUESTS,
                    headers = @Header(name = GuardDocs.RETRY_AFTER, description = GuardDocs.RETRY_AFTER_DESCRIPTION,
                            schema = @Schema(type = "integer")),
                    content = @Content(mediaType = GuardDocs.PROBLEM_MEDIA_TYPE, schema = @Schema(ref = GuardDocs.PROBLEM)))})
    ResponseEntity<SignUpAccepted> signUp(@RequestBody SignUpRequest request,
            @Parameter(description = GuardDocs.CLIENT_ADDRESS)
            @RequestHeader(name = ClientAddress.HEADER, required = false) String clientAddress) {
        requireOpen();
        Account answered = signUp.signUp(request.username(), request.email(), request.password(),
                Boolean.TRUE.equals(request.termsAccepted()), request.termsVersion(), language(request.language()),
                ClientAddress.of(clientAddress));
        return ResponseEntity.status(HttpStatus.ACCEPTED).cacheControl(CacheControl.noStore())
                .body(new SignUpAccepted(signUp.pending(answered)));
    }

    @PostMapping(path = RESEND, consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "resendSignUp", summary = "Send a pending sign-up's mail again: a fresh link that replaces"
            + " the old one, or the notice that the address has an account; the answer is the same whatever the account",
            responses = {@ApiResponse(responseCode = "202", description = "The mail is sent again"),
                @ApiResponse(responseCode = GuardDocs.TOO_MANY, description = GuardDocs.MAIL_DAY,
                    headers = @Header(name = GuardDocs.RETRY_AFTER, description = GuardDocs.RETRY_AFTER_DESCRIPTION,
                            schema = @Schema(type = "integer")),
                    content = @Content(mediaType = GuardDocs.PROBLEM_MEDIA_TYPE, schema = @Schema(ref = GuardDocs.PROBLEM)))})
    ResponseEntity<Void> resend(@RequestBody ResendSignUp request) {
        requireOpen();
        signUp.resend(request.pending(), language(request.language()));
        return ResponseEntity.status(HttpStatus.ACCEPTED).cacheControl(CacheControl.noStore()).build();
    }

    @PostMapping(path = CONFIRM, consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "confirmSignUp",
            summary = "Confirm the address with the link and the password chosen at sign-up: the account becomes active and"
                    + " a session starts; the link then stops working")
    ResponseEntity<SignInController.SessionGrant> confirm(@RequestBody ConfirmSignUp request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(SignInController.SessionGrant.of(signUp.confirm(request.token(), request.password())));
    }

    /** The switch first: a closed sign-up answers request.sign_up_closed whatever the body holds. */
    private void requireOpen() {
        if (!signUp.open()) {
            throw new ApiException(AccountProblems.SIGN_UP_CLOSED);
        }
    }

    private static Language language(String tag) {
        return tag == null || tag.isBlank() ? Language.DEFAULT
                : Language.fromTag(tag).orElseThrow(() -> new ApiException(ApiProblem.forStatus(400)));
    }
}
