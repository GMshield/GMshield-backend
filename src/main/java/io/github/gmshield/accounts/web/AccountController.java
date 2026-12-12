package io.github.gmshield.accounts.web;

import io.github.gmshield.accounts.service.Account;
import io.github.gmshield.accounts.service.AccountDeletion;
import io.github.gmshield.accounts.service.AccountSettings;
import io.github.gmshield.accounts.service.EmailChange;
import io.github.gmshield.accounts.service.Sessions;
import io.github.gmshield.accounts.service.SignIn;
import io.github.gmshield.library.service.Language;
import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.shared.service.ApiProblem;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * The signed-in account's own page (Story 8.4): what it holds, its stored language and theme, a password change (part
 * A) and an email change (part B). The session token arrives in {@code X-Session-Token}, never a cookie; every answer
 * is {@code no-store}. Passwords, addresses and link tokens travel in JSON bodies only and never reach a line or a
 * problem. An email-change link is checked and confirmed without a session: it may be opened in another browser.
 *
 * <p>Story 8.7 part A: {@code GET /api/v1/account/deletion} counts what a deletion of the account takes (behind
 * {@code LibraryOwnerFilter}, as the library routes), and {@code DELETE /api/v1/account} deletes the account, from a
 * session signed in at most {@code gmshield.accounts.reauthentication-within} (10 minutes) ago.
 */
@RestController
@Tag(name = "account")
class AccountController {

    static final String ACCOUNT = "/api/v1/account";
    static final String PREFERENCES = "/api/v1/account/preferences";
    static final String PASSWORD = "/api/v1/account/password";
    static final String EMAIL = "/api/v1/account/email";
    static final String EMAIL_CHECK = "/api/v1/account/email/check";
    static final String EMAIL_CONFIRM = "/api/v1/account/email/confirm";
    static final String TERMS = "/api/v1/account/terms";
    static final String DELETION = "/api/v1/account/deletion";

    private final Sessions sessions;
    private final AccountSettings settings;
    private final EmailChange emailChange;
    private final AccountDeletion deletion;
    private final Duration reauthenticationWithin;

    AccountController(Sessions sessions, AccountSettings settings, EmailChange emailChange, AccountDeletion deletion,
                      @Value("${gmshield.accounts.reauthentication-within}") Duration reauthenticationWithin) {
        if (reauthenticationWithin.isNegative() || reauthenticationWithin.isZero()) {
            throw new IllegalArgumentException("gmshield.accounts.reauthentication-within must be positive");
        }
        this.sessions = sessions;
        this.settings = settings;
        this.emailChange = emailChange;
        this.deletion = deletion;
        this.reauthenticationWithin = reauthenticationWithin;
    }

    @Schema(name = "AccountDeletionCounts",
            requiredProperties = {"systems", "campaigns", "materials", "artifacts", "conversations", "rolls"})
    record AccountDeletionCounts(
            @Schema(description = "The account's systems", example = "2") long systems,
            @Schema(description = "Their campaigns, archived ones included", example = "3") long campaigns,
            @Schema(description = "The account's materials that show (not discarded)", example = "5") long materials,
            @Schema(description = "The live artifacts of its campaigns", example = "1") long artifacts,
            @Schema(description = "The conversations of its campaigns", example = "4") long conversations,
            @Schema(description = "The dice rolls it stored", example = "5") long rolls) {
    }

    @Schema(name = "AccountDetails",
            requiredProperties = {"username", "email", "hasPassword", "hasGoogle", "tier", "language", "theme"})
    record AccountDetails(
            @Schema(description = "The username, as typed", example = "mestre_ana") String username,
            @Schema(description = "The account's email address", example = "ana@example.test") String email,
            @Schema(description = "Whether the account signs in with a password") boolean hasPassword,
            @Schema(description = "Whether the account signs in with Google") boolean hasGoogle,
            @Schema(description = "The account's tier", example = "ordinary") String tier,
            @Schema(description = "The stored interface language; null until the account chooses one",
                    allowableValues = {"pt-BR", "en"}, nullable = true, example = "pt-BR") String language,
            @Schema(description = "The stored theme; null until the account chooses one",
                    allowableValues = {"illustrated", "dark", "light"}, nullable = true, example = "dark") String theme) {

        static AccountDetails of(Account account) {
            return new AccountDetails(account.username(), account.email(), account.hasPassword(),
                    account.googleId() != null, account.tier(), account.language(), account.theme());
        }

        @Override
        public String toString() {
            return "AccountDetails[hidden]";
        }
    }

    @Schema(name = "AccountPreferences")
    record AccountPreferences(
            @Schema(description = "The interface language to store; absent leaves it as stored",
                    allowableValues = {"pt-BR", "en"}, example = "en") String language,
            @Schema(description = "The theme to store; absent leaves it as stored",
                    allowableValues = {"illustrated", "dark", "light"}, example = "dark") String theme,
            @Schema(description = "The first-run guidance's state to store (contract 1.90.0): open shows it again,"
                    + " skipped when the user skipped it or opened the sample library from it, done when the user"
                    + " pressed its \"Fazer a primeira pergunta\"; absent leaves it as stored",
                    allowableValues = {"open", "skipped", "done"}, example = "skipped") String firstRun) {
    }

    @Schema(name = "AcceptTerms", requiredProperties = {"termsVersion", "termsAccepted"})
    record AcceptTerms(
            @Schema(description = "The version of the terms of use and the privacy notice that was shown: their date. Any"
                    + " but the current one, this example, is request.terms_outdated (409)",
                    example = SignIn.TERMS_VERSION) String termsVersion,
            @Schema(description = "The account accepts both") Boolean termsAccepted) {
    }

    @Schema(name = "PasswordChange", requiredProperties = {"currentPassword", "newPassword"})
    record PasswordChange(
            @Schema(description = "The account's current password") String currentPassword,
            @Schema(description = "The new password: 12 to 128 characters (code points, in NFC), with an"
                    + " uppercase letter, a digit and a special character, not known from breaches") String newPassword,
            @Schema(description = "The interface's language: the notice mail is in the account's stored language, else"
                    + " in this one. Optional, pt-BR when absent", allowableValues = {"pt-BR", "en"},
                    defaultValue = "pt-BR", example = "pt-BR") String language) {

        @Override
        public String toString() {
            return "PasswordChange[hidden]";
        }
    }

    @Schema(name = "EmailChangeRequest", requiredProperties = {"email", "currentPassword"})
    record EmailChangeRequest(
            @Schema(description = "The new address; at most 254 characters") String email,
            @Schema(description = "The account's current password") String currentPassword,
            @Schema(description = "The interface's language: the mail to the new address is in it. Optional, pt-BR when"
                    + " absent", allowableValues = {"pt-BR", "en"}, defaultValue = "pt-BR", example = "pt-BR")
            String language) {

        @Override
        public String toString() {
            return "EmailChangeRequest[hidden]";
        }
    }

    @Schema(name = "EmailChangeCheck", requiredProperties = "token")
    record EmailChangeCheck(@Schema(description = "The token of the email-change link") String token) {

        @Override
        public String toString() {
            return "EmailChangeCheck[hidden]";
        }
    }

    @Schema(name = "EmailChangeConfirm", requiredProperties = "token")
    record EmailChangeConfirm(
            @Schema(description = "The token of the email-change link") String token,
            @Schema(description = "The interface's language: the notice to the old address is in the account's stored"
                    + " language, else in this one. Optional, pt-BR when absent", allowableValues = {"pt-BR", "en"},
                    defaultValue = "pt-BR", example = "pt-BR") String language) {

        @Override
        public String toString() {
            return "EmailChangeConfirm[hidden]";
        }
    }

    @GetMapping(path = ACCOUNT, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "getAccount", summary = "The signed-in account's page: username, address, sign-in methods,"
            + " tier and the stored language and theme (null until chosen). session.required (401) without a session,"
            + " session.renewal_required (401) when the token must be renewed first")
    ResponseEntity<AccountDetails> account(@RequestHeader(name = SessionController.HEADER, required = false)
                                           String sessionToken) {
        Account account = sessions.account(sessionToken);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(AccountDetails.of(account));
    }

    @GetMapping(path = DELETION, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "getAccountDeletion", summary = "What a deletion of the signed-in account takes (contract"
            + " 1.77.0), for its confirmation dialog: how many systems, campaigns (archived ones included), materials,"
            + " artifacts, conversations and stored dice rolls the account owns. session.required (401) without a session,"
            + " session.renewal_required (401) when the token must be renewed first",
            parameters = @Parameter(name = "X-Session-Token", in = ParameterIn.HEADER,
                    description = "The session token", schema = @Schema(type = "string")))
    ResponseEntity<AccountDeletionCounts> deletionCounts() {
        var counts = deletion.counts();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new AccountDeletionCounts(
                counts.systems(), counts.campaigns(), counts.materials(), counts.artifacts(), counts.conversations(),
                counts.rolls()));
    }

    @DeleteMapping(path = ACCOUNT)
    @Operation(operationId = "deleteAccount", summary = "Delete the signed-in account and everything it holds (contract"
            + " 1.77.0), with no undo. It needs a fresh sign-in, by password or Google: the session must have been signed"
            + " in at most 10 minutes ago, else session.reauthentication_required (403) and nothing changes. From the"
            + " answer the account is being deleted: every session of it ends (any later call answers session.required),"
            + " its username and address are free for a new sign-up, and everything of it is removed in the background"
            + " within 24 hours. request.last_administrator (409, contract 1.83.0) when the account is on the allowlist and"
            + " no other active, confirmed administrator would be left; nothing changes. session.required (401) without a"
            + " session, session.renewal_required (401) when the"
            + " token must be renewed first",
            responses = {@ApiResponse(responseCode = "204", description = "The account is being deleted"),
                @ApiResponse(responseCode = "403", description = "session.reauthentication_required: sign in again"
                        + " first; nothing changed",
                    content = @Content(mediaType = GuardDocs.PROBLEM_MEDIA_TYPE, schema = @Schema(ref = GuardDocs.PROBLEM)))})
    ResponseEntity<Void> delete(@RequestHeader(name = SessionController.HEADER, required = false) String sessionToken) {
        Account account = sessions.freshAccount(sessionToken, reauthenticationWithin);
        deletion.delete(account);
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @PatchMapping(path = PREFERENCES, consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "storeAccountPreferences", summary = "Store the language, theme and/or first-run state"
            + " the account chose; every later sign-in hands the language and theme to the frontend, and GET /api/v1/me"
            + " answers the first-run state (contract 1.90.0). Not audited. request.preference_invalid (400) for a value"
            + " not offered or a body that names none; nothing is stored then",
            responses = @ApiResponse(responseCode = "204", description = "Stored"))
    ResponseEntity<Void> preferences(@RequestHeader(name = SessionController.HEADER, required = false) String sessionToken,
                                     @RequestBody(required = false) AccountPreferences request) {
        Account account = sessions.account(sessionToken);
        settings.storePreferences(account, request == null ? null : request.language(),
                request == null ? null : request.theme(), request == null ? null : request.firstRun());
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @PostMapping(path = TERMS, consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "acceptTerms", summary = "Accept the current terms of use and privacy notice (contract"
            + " 1.87.0): the version and the time are recorded; accepted again, the first time stays."
            + " request.terms_required (400) when not accepted, then request.terms_outdated (409) when the version shown is"
            + " not the current one; nothing is recorded then. session.required (401) without a session,"
            + " session.renewal_required (401) when the token must be renewed first",
            responses = @ApiResponse(responseCode = "204", description = "Accepted"))
    ResponseEntity<Void> terms(@RequestHeader(name = SessionController.HEADER, required = false) String sessionToken,
                               @RequestBody(required = false) AcceptTerms request) {
        Account account = sessions.account(sessionToken);
        settings.acceptTerms(account, request != null && Boolean.TRUE.equals(request.termsAccepted()),
                request == null ? null : request.termsVersion());
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @PostMapping(path = PASSWORD, consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "changePassword", summary = "Change the password while signed in: every session of the"
            + " account ends and a new one starts, and a notice is mailed to the account's address."
            + " request.password_not_set (400) for an account that signs in only with Google; then"
            + " request.password_too_short, request.password_too_long, request.password_too_simple (params.missing)"
            + " or request.password_breached for the new one;"
            + " then request.current_password_wrong (400). Nothing changes on a refusal",
            responses = {@ApiResponse(responseCode = "200", description = "Changed; the new session"),
                @ApiResponse(responseCode = GuardDocs.TOO_MANY, description = GuardDocs.CURRENT_PASSWORD,
                    headers = @Header(name = GuardDocs.RETRY_AFTER, description = GuardDocs.RETRY_AFTER_DESCRIPTION,
                            schema = @Schema(type = "integer")),
                    content = @Content(mediaType = GuardDocs.PROBLEM_MEDIA_TYPE, schema = @Schema(ref = GuardDocs.PROBLEM)))})
    ResponseEntity<SignInController.SessionGrant> password(
            @RequestHeader(name = SessionController.HEADER, required = false) String sessionToken,
            @RequestBody PasswordChange request) {
        Sessions.SignedIn signedIn = sessions.signedIn(sessionToken);
        Language language = request.language() == null || request.language().isBlank() ? Language.DEFAULT
                : Language.fromTag(request.language()).orElseThrow(() -> new ApiException(ApiProblem.forStatus(400)));
        Sessions.Grant grant = settings.changePassword(signedIn.account(), signedIn.method(), request.currentPassword(),
                request.newPassword(), language);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(SignInController.SessionGrant.of(grant));
    }

    @PostMapping(path = EMAIL, consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "requestEmailChange", summary = "Ask to move the account to a new address: it takes effect"
            + " only when the link mailed to that address is confirmed, within 24 hours; a newer request replaces the"
            + " link. request.email_managed_by_google (400) for an account linked to Google, first; then"
            + " request.account_allowlisted (409) for an administrator (contract 1.91.0: its address stays); then"
            + " request.email_invalid, request.email_unchanged (the address it has now, ignoring case) and"
            + " request.current_password_wrong (400). Then the same 202 whatever the address: one another account holds"
            + " gets a mail that says so and no link",
            responses = {@ApiResponse(responseCode = "202", description = "Answered; nothing is said about the address"),
                @ApiResponse(responseCode = GuardDocs.TOO_MANY, description = GuardDocs.EMAIL_CHANGE,
                    headers = @Header(name = GuardDocs.RETRY_AFTER, description = GuardDocs.RETRY_AFTER_DESCRIPTION,
                            schema = @Schema(type = "integer")),
                    content = @Content(mediaType = GuardDocs.PROBLEM_MEDIA_TYPE, schema = @Schema(ref = GuardDocs.PROBLEM)))})
    ResponseEntity<Void> email(@RequestHeader(name = SessionController.HEADER, required = false) String sessionToken,
                               @RequestBody(required = false) EmailChangeRequest request) {
        Account account = sessions.account(sessionToken);
        emailChange.request(account, request == null ? null : request.email(),
                request == null ? null : request.currentPassword(), request == null ? null : request.language());
        return ResponseEntity.status(HttpStatus.ACCEPTED).cacheControl(CacheControl.noStore()).build();
    }

    @PostMapping(path = EMAIL_CHECK, consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "checkEmailChange", summary = "Check an email-change link without using it; no session"
            + " needed. request.email_change_invalid (400) for a malformed, unknown, expired, used or replaced link, or"
            + " one older than the account's last change",
            responses = @ApiResponse(responseCode = "204", description = "The link can be used"))
    ResponseEntity<Void> checkEmail(@RequestBody EmailChangeCheck request) {
        emailChange.check(request.token());
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @PostMapping(path = EMAIL_CONFIRM, consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "confirmEmailChange", summary = "Confirm an email-change link; no session needed. The"
            + " account moves to the new address, its sessions renew, and a notice is mailed to the old address; the"
            + " link then stops working. request.email_change_invalid (400) for a link that cannot be used or an address"
            + " another account took meanwhile; nothing changes then",
            responses = @ApiResponse(responseCode = "204", description = "The address was changed"))
    ResponseEntity<Void> confirmEmail(@RequestBody EmailChangeConfirm request) {
        emailChange.confirm(request.token(), request.language());
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }
}
