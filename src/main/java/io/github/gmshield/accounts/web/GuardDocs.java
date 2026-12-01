package io.github.gmshield.accounts.web;

import io.github.gmshield.shared.service.ProblemBody;

/** The contract's words for Story 8.5's refusals, shared by the guarded routes' annotations. */
final class GuardDocs {

    static final String TOO_MANY = "429";
    static final String PROBLEM = ProblemBody.SCHEMA_REF;
    static final String PROBLEM_MEDIA_TYPE = ProblemBody.MEDIA_TYPE;
    static final String RETRY_AFTER = "Retry-After";
    static final String RETRY_AFTER_DESCRIPTION = "Whole seconds to wait before trying again; the same as"
            + " params.retryAfterSeconds";
    static final String ATTEMPTS = "request.too_many_attempts: too many attempts with this login as typed, or from"
            + " the client address; the same whether or not the login names an account. params.retryAfterSeconds and"
            + " Retry-After say when to try again; a refused attempt is not checked and does not count";
    static final String REQUESTS = "request.too_many_attempts: too many requests from the client address;"
            + " or request.mail_limit: the day total of mails is reached. Checked before anything about the address is"
            + " read. params.retryAfterSeconds and Retry-After say when to try again";
    static final String MAIL_DAY = "request.mail_limit: the day total of mails is reached, checked before anything"
            + " else is read. params.retryAfterSeconds and Retry-After say when to try again";
    static final String CURRENT_PASSWORD = "request.too_many_attempts: too many wrong current passwords for the account;"
            + " the current password is not checked. params.retryAfterSeconds and"
            + " Retry-After say when to try again";
    static final String EMAIL_CHANGE = "request.mail_limit: the day total of mails is reached, checked first; or"
            + " request.too_many_attempts: too many wrong current passwords for the account."
            + " params.retryAfterSeconds and Retry-After say when to try again";
    static final String CLIENT_ADDRESS = "The visitor's IP address, set by the frontend only (never forwarded from a"
            + " browser). A literal IPv4 or IPv6 address, else ignored; IPv6 counts by its /64. Absent: only the address"
            + " counters are skipped";

    private GuardDocs() {
    }
}
