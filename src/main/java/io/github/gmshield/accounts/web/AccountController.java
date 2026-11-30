package io.github.gmshield.accounts.web;

import io.github.gmshield.accounts.service.Account;
import io.github.gmshield.accounts.service.AccountSettings;
import io.github.gmshield.accounts.service.Sessions;
import io.github.gmshield.library.service.Language;
import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.shared.service.ApiProblem;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * The signed-in account's own page (Story 8.4 part A): what it holds, its stored language and theme, and a password
 * change. The session token arrives in {@code X-Session-Token}, never a cookie; every answer is {@code no-store}.
 * Passwords travel in the JSON body only and never reach a line or a problem.
 */
@RestController
@Tag(name = "account")
class AccountController {

    static final String ACCOUNT = "/api/v1/account";
    static final String PREFERENCES = "/api/v1/account/preferences";
    static final String PASSWORD = "/api/v1/account/password";

    private final Sessions sessions;
    private final AccountSettings settings;

    AccountController(Sessions sessions, AccountSettings settings) {
        this.sessions = sessions;
        this.settings = settings;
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
                    allowableValues = {"illustrated", "dark", "light"}, example = "dark") String theme) {
    }

    @Schema(name = "PasswordChange", requiredProperties = {"currentPassword", "newPassword"})
    record PasswordChange(
            @Schema(description = "The account's current password") String currentPassword,
            @Schema(description = "The new password: 12 to 128 characters (code points, in NFC), not known from"
                    + " breaches") String newPassword,
            @Schema(description = "The interface's language: the notice mail is in the account's stored language, else"
                    + " in this one. Optional, pt-BR when absent", allowableValues = {"pt-BR", "en"},
                    defaultValue = "pt-BR", example = "pt-BR") String language) {

        @Override
        public String toString() {
            return "PasswordChange[hidden]";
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

    @PatchMapping(path = PREFERENCES, consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "storeAccountPreferences", summary = "Store the language and/or theme the account chose;"
            + " every later sign-in hands them to the frontend. request.preference_invalid (400) for a value not"
            + " offered or a body that names neither; nothing is stored then",
            responses = @ApiResponse(responseCode = "204", description = "Stored"))
    ResponseEntity<Void> preferences(@RequestHeader(name = SessionController.HEADER, required = false) String sessionToken,
                                     @RequestBody(required = false) AccountPreferences request) {
        Account account = sessions.account(sessionToken);
        settings.storePreferences(account, request == null ? null : request.language(),
                request == null ? null : request.theme());
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @PostMapping(path = PASSWORD, consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "changePassword", summary = "Change the password while signed in: every session of the"
            + " account ends and a new one starts, and a notice is mailed to the account's address."
            + " request.password_not_set (400) for an account that signs in only with Google; then"
            + " request.password_too_short, request.password_too_long or request.password_breached for the new one;"
            + " then request.current_password_wrong (400). Nothing changes on a refusal")
    ResponseEntity<SignInController.SessionGrant> password(
            @RequestHeader(name = SessionController.HEADER, required = false) String sessionToken,
            @RequestBody PasswordChange request) {
        Account account = sessions.account(sessionToken);
        Language language = request.language() == null || request.language().isBlank() ? Language.DEFAULT
                : Language.fromTag(request.language()).orElseThrow(() -> new ApiException(ApiProblem.forStatus(400)));
        Sessions.Grant grant = settings.changePassword(account, request.currentPassword(), request.newPassword(), language);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(SignInController.SessionGrant.of(grant));
    }
}
