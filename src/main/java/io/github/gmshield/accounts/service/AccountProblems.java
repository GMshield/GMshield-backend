package io.github.gmshield.accounts.service;

import io.github.gmshield.shared.service.ApiProblem;
import java.time.Instant;
import java.util.Map;

/**
 * The problems of sign-up, sign-in and sessions. None carries content: the params are the username's and the
 * password's limits, the kinds a password lacks, and the seconds to wait, only.
 */
public final class AccountProblems {

    public static final String CATEGORY_SESSION = "session";
    /** The reasons of the two refusals of Story 8.5 (429), and their one param. */
    public static final String TOO_MANY_ATTEMPTS = "too_many_attempts";
    public static final String MAIL_LIMIT = "mail_limit";
    public static final String RETRY_AFTER_SECONDS = "retryAfterSeconds";

    /** No attempt, a wrong state, an expired or reused attempt: nothing is created. */
    public static final ApiProblem SIGN_IN_EXPIRED =
            ApiProblem.of(400, ApiProblem.CATEGORY_REQUEST, "sign_in_expired", "Sign-in attempt expired");
    /** Google answered with an error, the exchange failed, or the identity is not acceptable. */
    public static final ApiProblem SIGN_IN_REFUSED =
            ApiProblem.of(400, ApiProblem.CATEGORY_REQUEST, "sign_in_refused", "Sign-in refused");
    public static final ApiProblem USERNAME_TAKEN =
            ApiProblem.of(409, ApiProblem.CATEGORY_REQUEST, "username_taken", "Username taken");
    public static final ApiProblem USERNAME_INVALID =
            ApiProblem.of(400, ApiProblem.CATEGORY_REQUEST, "username_invalid", "Username invalid")
                    .withParams(Map.<String, Object>of("min", Usernames.MIN_LENGTH, "max", Usernames.MAX_LENGTH));
    public static final ApiProblem TERMS_REQUIRED =
            ApiProblem.of(400, ApiProblem.CATEGORY_REQUEST, "terms_required", "Terms not accepted");
    /** The version of the terms that was shown (Story 10.2) is no longer the current one: nothing is created or recorded. */
    public static final ApiProblem TERMS_OUTDATED =
            ApiProblem.of(409, ApiProblem.CATEGORY_REQUEST, "terms_outdated", "Terms outdated");
    /** Password sign-up is not open (the switch is off): the sign-up and confirmation routes do not exist yet. */
    public static final ApiProblem SIGN_UP_CLOSED =
            ApiProblem.of(404, ApiProblem.CATEGORY_REQUEST, "sign_up_closed", "Sign-up closed");
    public static final ApiProblem EMAIL_INVALID =
            ApiProblem.of(400, ApiProblem.CATEGORY_REQUEST, "email_invalid", "Email address invalid");
    public static final ApiProblem PASSWORD_TOO_SHORT =
            ApiProblem.of(400, ApiProblem.CATEGORY_REQUEST, "password_too_short", "Password too short")
                    .withParams(Map.<String, Object>of("min", PasswordRules.MIN_LENGTH));
    public static final ApiProblem PASSWORD_TOO_LONG =
            ApiProblem.of(400, ApiProblem.CATEGORY_REQUEST, "password_too_long", "Password too long")
                    .withParams(Map.<String, Object>of("max", PasswordRules.MAX_LENGTH));
    /**
     * The password lacks an uppercase letter, a decimal digit or a special character; each refusal carries
     * {@code params.missing}, the kinds lacking ({@link PasswordRules#missingKinds}).
     */
    public static final ApiProblem PASSWORD_TOO_SIMPLE =
            ApiProblem.of(400, ApiProblem.CATEGORY_REQUEST, "password_too_simple", "Password too simple");
    /** The password is on the list of passwords known from breaches. */
    public static final ApiProblem PASSWORD_BREACHED =
            ApiProblem.of(400, ApiProblem.CATEGORY_REQUEST, "password_breached", "Password known from breaches");
    /** The password typed to confirm an address is not the one chosen at sign-up; the link stays usable. */
    public static final ApiProblem PASSWORD_WRONG =
            ApiProblem.of(400, ApiProblem.CATEGORY_REQUEST, "password_wrong", "Password wrong");
    /** A confirmation link that is malformed, unknown, expired or used already: nothing changes. */
    public static final ApiProblem CONFIRMATION_INVALID =
            ApiProblem.of(400, ApiProblem.CATEGORY_REQUEST, "confirmation_invalid", "Confirmation link invalid");
    /** A recovery link that is malformed, unknown, expired, used, or older than the account's last change: nothing changes. */
    public static final ApiProblem RECOVERY_INVALID =
            ApiProblem.of(400, ApiProblem.CATEGORY_REQUEST, "recovery_invalid", "Recovery link invalid");
    /** A pending sign-up that is malformed, unknown or expired, or whose account is gone: nothing is sent. */
    public static final ApiProblem PENDING_INVALID =
            ApiProblem.of(400, ApiProblem.CATEGORY_REQUEST, "pending_invalid", "Pending sign-up invalid");
    /** The account's address is not confirmed yet: it cannot sign in. */
    public static final ApiProblem ACCOUNT_UNCONFIRMED =
            ApiProblem.of(403, ApiProblem.CATEGORY_REQUEST, "account_unconfirmed", "Account not confirmed");
    /**
     * A password sign-in (Story 8.2) with an unknown login, a wrong password, an account without a password or one being
     * deleted: one answer for all of them.
     */
    public static final ApiProblem CREDENTIALS_WRONG =
            ApiProblem.of(400, ApiProblem.CATEGORY_REQUEST, "credentials_wrong", "Login or password wrong");
    /** The account is blocked: a password sign-in with the right password, or a Google sign-in, is refused. */
    public static final ApiProblem ACCOUNT_BLOCKED =
            ApiProblem.of(403, ApiProblem.CATEGORY_REQUEST, "account_blocked", "Account blocked");

    /** {@link #ACCOUNT_BLOCKED} with {@code params.until} (Story 9.8), for who proved that the account is theirs. */
    static ApiProblem accountBlocked(Instant until) {
        return ACCOUNT_BLOCKED.withParams(Map.<String, Object>of("until", until.toString()));
    }

    /**
     * A Google sign-in (Story 8.2 part B) at an address Google does not host (neither Gmail nor Workspace), where an
     * active or unconfirmed password account is: nothing is linked or created, and the attempt is over.
     */
    public static final ApiProblem ADDRESS_IN_USE =
            ApiProblem.of(409, ApiProblem.CATEGORY_REQUEST, "address_in_use", "Address in use");
    /**
     * A password change while signed in (Story 8.4) whose current password is not the account's: nothing changes. Story
     * 8.5 limits the tries.
     */
    public static final ApiProblem CURRENT_PASSWORD_WRONG =
            ApiProblem.of(400, ApiProblem.CATEGORY_REQUEST, "current_password_wrong", "Current password wrong");
    /** A password change (Story 8.4) for an account that signs in only with Google: it has no password to change. */
    public static final ApiProblem PASSWORD_NOT_SET =
            ApiProblem.of(400, ApiProblem.CATEGORY_REQUEST, "password_not_set", "Account has no password");
    /** A preference (Story 8.4) that is not offered, or a change that names neither the language nor the theme. */
    public static final ApiProblem PREFERENCE_INVALID =
            ApiProblem.of(400, ApiProblem.CATEGORY_REQUEST, "preference_invalid", "Preference invalid");
    /** An email change (Story 8.4 part B) to the address the account has now, compared without case: nothing is sent. */
    public static final ApiProblem EMAIL_UNCHANGED =
            ApiProblem.of(400, ApiProblem.CATEGORY_REQUEST, "email_unchanged", "Email address unchanged");
    /**
     * An email-change link (Story 8.4 part B) that is malformed, unknown, expired, used, replaced by a newer one, older
     * than the account's last change, or whose address another account took meanwhile: nothing changes.
     */
    public static final ApiProblem EMAIL_CHANGE_INVALID =
            ApiProblem.of(400, ApiProblem.CATEGORY_REQUEST, "email_change_invalid", "Email change link invalid");
    /** An email change (Story 8.4 part B) for an account linked to Google: it keeps the address Google gives it. */
    public static final ApiProblem EMAIL_MANAGED_BY_GOOGLE =
            ApiProblem.of(400, ApiProblem.CATEGORY_REQUEST, "email_managed_by_google", "Email address managed by Google");
    /**
     * A sign-up whose address's accounts kept changing under it (the same form sent twice at once, twice over); nothing
     * about the address is said. A mail that cannot be sent never answers this: mails go after the answer ({@link Mailer}).
     */
    public static final ApiProblem MAIL_UNAVAILABLE = ApiProblem.forStatus(503);
    /**
     * Too many sign-in attempts with one typed login, too many current passwords for one account on the Account page, or
     * too many attempts or requests from one client address (Story 8.5): {@code params.retryAfterSeconds} says when to
     * try again, as does {@code Retry-After}. The same whether or not the login names an account.
     */
    public static ApiProblem tooManyAttempts(long retryAfterSeconds) {
        return ApiProblem.of(429, ApiProblem.CATEGORY_REQUEST, TOO_MANY_ATTEMPTS, "Too many attempts")
                .withParams(Map.<String, Object>of(RETRY_AFTER_SECONDS, retryAfterSeconds));
    }

    /**
     * The day total of mails is reached (Story 8.5): a request that would mail is refused before any lookup until the
     * oldest mail of the last 24 hours leaves the window, {@code params.retryAfterSeconds} from now.
     */
    public static ApiProblem mailLimit(long retryAfterSeconds) {
        return ApiProblem.of(429, ApiProblem.CATEGORY_REQUEST, MAIL_LIMIT, "Mail limit reached")
                .withParams(Map.<String, Object>of(RETRY_AFTER_SECONDS, retryAfterSeconds));
    }

    /** Nobody else administers: the account stays on the allowlist (Story 9.6) and is not deleted (Story 9.7). */
    public static final ApiProblem LAST_ADMINISTRATOR =
            ApiProblem.of(409, ApiProblem.CATEGORY_REQUEST, "last_administrator", "Last administrator");
    /** The account's state does not allow the administrator's change (Stories 9.6 and 9.7), or it changed meanwhile. */
    public static final ApiProblem ACCOUNT_NOT_ELIGIBLE =
            ApiProblem.of(409, ApiProblem.CATEGORY_REQUEST, "account_not_eligible", "Account not eligible");
    /** An account on the allowlist is neither blocked nor deleted by an administrator (Story 9.7): it leaves the list first. */
    public static final ApiProblem ACCOUNT_ALLOWLISTED =
            ApiProblem.of(409, ApiProblem.CATEGORY_REQUEST, "account_allowlisted", "Account on the allowlist");

    /** A security-incident notice is shown already (Story 10.3): withdraw it before publishing another. Nothing changes. */
    public static final ApiProblem NOTICE_PUBLISHED =
            ApiProblem.of(409, ApiProblem.CATEGORY_REQUEST, "notice_published", "A notice is published");
    /** A security-incident notice that was mailed already, or was withdrawn (Story 10.3): nothing is sent. */
    public static final ApiProblem NOTICE_NOT_SENDABLE =
            ApiProblem.of(409, ApiProblem.CATEGORY_REQUEST, "notice_not_sendable", "Notice not sendable");

    /** No session, an unknown, ended, stale or reused one, or an account that is no longer active. */
    public static final ApiProblem SESSION_REQUIRED =
            ApiProblem.of(401, CATEGORY_SESSION, "required", "Session required");
    /** The account's seal version rose since the token was issued: renew, then call again (Story 1.10). */
    public static final ApiProblem RENEWAL_REQUIRED =
            ApiProblem.of(401, CATEGORY_SESSION, "renewal_required", "Session renewal required");
    /**
     * An account deletion (Story 8.7) from a session signed in longer ago than the window
     * ({@code gmshield.accounts.reauthentication-within}, 10 minutes): sign in again, then delete. Nothing changes.
     */
    public static final ApiProblem REAUTHENTICATION_REQUIRED =
            ApiProblem.of(403, CATEGORY_SESSION, "reauthentication_required", "Fresh sign-in required");
    /** A renewal with the previous token within the overlap: another renewal came first; the session continues. */
    public static final ApiProblem ALREADY_RENEWED =
            ApiProblem.of(409, CATEGORY_SESSION, "already_renewed", "Session already renewed");

    private AccountProblems() {
    }
}
