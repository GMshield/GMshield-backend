package io.github.gmshield.accounts.web;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.github.gmshield.accounts.service.AccountProblems;
import io.github.gmshield.accounts.service.ClientAddress;
import io.github.gmshield.accounts.service.PasswordSignIn;
import io.github.gmshield.accounts.service.Sessions;
import io.github.gmshield.accounts.service.SignIn;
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
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * Sign-in with Google, called by the frontend only: start, the relayed callback, and the username step of a
 * first sign-in; and sign-in with a password (Story 8.2), while password sign-up is open. Tokens, logins and passwords
 * travel in the JSON bodies and never in a URL; every answer is {@code no-store}.
 */
@RestController
@Tag(name = "sign-in")
class SignInController {

    static final String START = "/api/v1/sign-in/google";
    static final String CALLBACK = "/api/v1/sign-in/google/callback";
    static final String COMPLETE = "/api/v1/sign-in/complete";
    static final String PASSWORD = "/api/v1/sign-in/password";

    private final SignIn signIn;
    private final PasswordSignIn passwordSignIn;

    SignInController(SignIn signIn, PasswordSignIn passwordSignIn) {
        this.signIn = signIn;
        this.passwordSignIn = passwordSignIn;
    }

    @Schema(name = "SignInStarted", requiredProperties = {"attemptToken", "authorizationUrl", "expiresInSeconds"})
    record SignInStarted(
            @Schema(description = "The attempt token: the frontend keeps it in a cookie and sends it with the callback",
                    example = "example-attempt-token") String attemptToken,
            @Schema(description = "Where the browser goes next: Google's authorization endpoint, or in test mode the"
                    + " frontend's own callback (a path)",
                    example = "/auth/google/callback?state=example&code=stand-in.1.gm%40example.test") String authorizationUrl,
            @Schema(description = "Lifetime of the attempt", example = "600") long expiresInSeconds) {
    }

    @Schema(name = "GoogleCallback", requiredProperties = "attemptToken")
    record GoogleCallback(
            @Schema(description = "The attempt token of the visitor's cookie") String attemptToken,
            @Schema(description = "The state parameter of Google's redirect") String state,
            @Schema(description = "The code parameter of Google's redirect") String code,
            @Schema(description = "The error parameter of Google's redirect, when Google refused") String error,
            @Schema(description = "The interface's language (pt-BR or en), for the notice mailed when the sign-in reaches"
                    + " a password account at the same address. Optional and open: absent or any other tag means pt-BR,"
                    + " never a refusal", defaultValue = "pt-BR", example = "pt-BR") String language) {

        @Override
        public String toString() {
            return "GoogleCallback[hidden]";
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @Schema(name = "SessionGrant", requiredProperties = {"sessionToken", "expiresInSeconds", "renewAfterSeconds"})
    record SessionGrant(
            @Schema(description = "The session token: the frontend keeps it in a cookie and sends it as X-Session-Token",
                    example = "example-session-token") String sessionToken,
            @Schema(description = "What is left of the session's absolute lifetime", example = "604800")
            long expiresInSeconds,
            @Schema(description = "After this many seconds the frontend renews the token (POST /api/v1/session/renewal)",
                    example = "900") long renewAfterSeconds,
            @Schema(description = "The interface language the account stored (Story 8.4): the frontend writes it into its"
                    + " language cookie. Absent when the account chose none (the cookie stays as it is) and on a"
                    + " renewal", allowableValues = {"pt-BR", "en"}, example = "pt-BR") String language,
            @Schema(description = "The theme the account stored (Story 8.4): the frontend writes it into its theme"
                    + " cookie. Absent when the account chose none (the cookie stays as it is) and on a renewal",
                    allowableValues = {"illustrated", "dark", "light"}, example = "dark") String theme) {

        static SessionGrant of(Sessions.Grant grant) {
            return new SessionGrant(grant.token(), grant.expiresIn().toSeconds(), grant.renewAfter().toSeconds(),
                    grant.language(), grant.theme());
        }

        @Override
        public String toString() {
            return "SessionGrant[expiresInSeconds=" + expiresInSeconds + ", renewAfterSeconds=" + renewAfterSeconds + "]";
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @Schema(name = "SignInOutcome", requiredProperties = "outcome")
    record SignInOutcome(
            @Schema(description = "signed_in: a known account, with its session; username_required: a first sign-in,"
                    + " whose username step comes next", allowableValues = {"signed_in", "username_required"},
                    example = "signed_in") String outcome,
            @Schema(description = "Present when signed in") SessionGrant session) {
    }

    @Schema(name = "CompleteSignIn", requiredProperties = {"attemptToken", "username", "termsAccepted"})
    record CompleteSignIn(
            @Schema(description = "The attempt token of the visitor's cookie") String attemptToken,
            @Schema(description = "3 to 24 characters: letters a to z in upper or lower case, digits, \"_\", \".\" and"
                    + " \"-\"; unique whatever the case, shown as typed", example = "mestre_ana") String username,
            @Schema(description = "The visitor accepted the terms of use and the privacy notice") Boolean termsAccepted,
            @Schema(description = "The version of the terms of use and the privacy notice that was shown: their date. One"
                    + " that is no longer the current one, this example, is request.terms_outdated (409) and nothing is"
                    + " created. Absent: the draft from before contract 1.87.0", example = SignIn.TERMS_VERSION)
            String termsVersion,
            @Schema(description = "The interface's language. No longer used to name anything since contract 1.90.0 (a"
                    + " new account starts with no system and no campaign, its first-run guidance open); still checked."
                    + " Optional, pt-BR when absent", allowableValues = {"pt-BR", "en"}, defaultValue = "pt-BR",
                    example = "pt-BR") String language) {
    }

    @Schema(name = "PasswordSignInRequest", requiredProperties = {"login", "password"})
    record PasswordSignInRequest(
            @Schema(description = "A username, or an email address when it holds \"@\" (stripped); either compared"
                    + " without case") String login,
            @Schema(description = "The account's password") String password,
            @Schema(description = "The interface's language. Optional, pt-BR when absent",
                    allowableValues = {"pt-BR", "en"}, defaultValue = "pt-BR", example = "pt-BR") String language) {

        @Override
        public String toString() {
            return "PasswordSignInRequest[hidden]";
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @Schema(name = "PasswordSignInOutcome", requiredProperties = "outcome")
    record PasswordSignInOutcome(
            @Schema(description = "signed_in: an active account, with its session; unconfirmed: the right password of an"
                    + " account whose address is not confirmed yet, with a pending token for POST"
                    + " /api/v1/sign-up/resend", allowableValues = {"signed_in", "unconfirmed"},
                    example = "signed_in") String outcome,
            @Schema(description = "Present when signed in") SessionGrant session,
            @Schema(description = "Present when unconfirmed: an opaque token for POST /api/v1/sign-up/resend, valid for 1"
                    + " hour. Keep it out of URLs and logs") String pending) {

        @Override
        public String toString() {
            return "PasswordSignInOutcome[outcome=" + outcome + "]";
        }
    }

    @PostMapping(path = START, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "startGoogleSignIn", summary = "Start a sign-in with Google: a 10-minute attempt")
    ResponseEntity<SignInStarted> start() {
        SignIn.Started started = signIn.start();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(
                new SignInStarted(started.attemptToken(), started.authorizationUrl(), started.lifetime().toSeconds()));
    }

    @PostMapping(path = CALLBACK, consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "finishGoogleSignIn",
            summary = "Google's redirect, relayed with the attempt token: a session, or the username step next. An unknown"
                    + " Google id whose verified address belongs to a password account reaches that account (linked, with a"
                    + " notice mailed) when Google hosts the address (Gmail or Workspace), else request.address_in_use; a blocked one there is"
                    + " request.account_blocked, with params.until when its block ends by itself (contract 1.84.0)")
    ResponseEntity<SignInOutcome> callback(@RequestBody GoogleCallback request) {
        // An unknown or missing language is never a refusal here: it only chooses the notice's language.
        Language language = Language.fromTag(request.language()).orElse(Language.DEFAULT);
        SignIn.Outcome outcome = signIn.callback(request.attemptToken(), request.state(), request.code(), request.error(),
                language);
        SignInOutcome body = outcome.session()
                .map(grant -> new SignInOutcome("signed_in", SessionGrant.of(grant)))
                .orElseGet(() -> new SignInOutcome("username_required", null));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    @PostMapping(path = COMPLETE, consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "completeSignIn",
            summary = "The username step of a first sign-in: creates the account, with no system and no campaign and its"
                    + " first-run guidance open (contract 1.90.0), and starts a session")
    ResponseEntity<SessionGrant> complete(@RequestBody CompleteSignIn request) {
        // The language names nothing any more (Story 10.5), but an unknown one is still refused, as before.
        if (request.language() != null && Language.fromTag(request.language()).isEmpty()) {
            throw new ApiException(ApiProblem.forStatus(400));
        }
        Sessions.Grant grant = signIn.complete(request.attemptToken(), request.username(),
                Boolean.TRUE.equals(request.termsAccepted()), request.termsVersion());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(SessionGrant.of(grant));
    }

    @PostMapping(path = PASSWORD, consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "signInWithPassword", summary = "Sign in with a username or an email address and a"
            + " password: a session, or a pending token when the address is not confirmed yet. One answer"
            + " (request.credentials_wrong) for an unknown login, a wrong password or an account without a password; a"
            + " blocked account, with the right password, is request.account_blocked, with params.until (an instant) when its"
            + " block ends by itself (contract 1.84.0)",
            responses = {@ApiResponse(responseCode = "200", description = "Signed in, or the address is not confirmed yet"),
                @ApiResponse(responseCode = GuardDocs.TOO_MANY, description = GuardDocs.ATTEMPTS,
                    headers = @Header(name = GuardDocs.RETRY_AFTER, description = GuardDocs.RETRY_AFTER_DESCRIPTION,
                            schema = @Schema(type = "integer")),
                    content = @Content(mediaType = GuardDocs.PROBLEM_MEDIA_TYPE, schema = @Schema(ref = GuardDocs.PROBLEM)))})
    ResponseEntity<PasswordSignInOutcome> password(@RequestBody PasswordSignInRequest request,
            @Parameter(description = GuardDocs.CLIENT_ADDRESS)
            @RequestHeader(name = ClientAddress.HEADER, required = false) String clientAddress) {
        // The switch first: a closed sign-up answers request.sign_up_closed whatever the body holds.
        if (!passwordSignIn.open()) {
            throw new ApiException(AccountProblems.SIGN_UP_CLOSED);
        }
        if (request.language() != null && !request.language().isBlank() && Language.fromTag(request.language()).isEmpty()) {
            throw new ApiException(ApiProblem.forStatus(400));
        }
        PasswordSignIn.Outcome outcome = passwordSignIn.signIn(request.login(), request.password(),
                ClientAddress.of(clientAddress));
        PasswordSignInOutcome body = outcome.session()
                .map(grant -> new PasswordSignInOutcome("signed_in", SessionGrant.of(grant), null))
                .orElseGet(() -> new PasswordSignInOutcome("unconfirmed", null, outcome.pending().orElseThrow()));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }
}
