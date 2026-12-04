package io.github.gmshield.accounts.service;

import io.github.gmshield.accounts.data.AccountConfirmationStore;
import io.github.gmshield.accounts.data.SignInAttempt;
import io.github.gmshield.accounts.data.SignInAttemptStore;
import io.github.gmshield.audit.service.AuditLog;
import io.github.gmshield.library.service.Language;
import io.github.gmshield.library.service.Library;
import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.shared.service.ApiProblem;
import io.github.gmshield.shared.service.Ids;
import io.github.gmshield.shared.service.OwnerContext;
import io.github.gmshield.vault.service.Vault;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Sign-in with Google, run by the backend (AD-8). Starting issues an attempt token valid for 10 minutes;
 * Redis keeps only its vault hash. The OAuth state, the nonce and the PKCE verifier are derived from the
 * token with {@code vault.tokenHash} under separate purposes, so Redis holds nothing that completes a
 * sign-in, and only the browser that holds the token's cookie can finish it.
 *
 * <p>A callback takes the attempt out of Redis in one step: a second callback with the same attempt, a
 * wrong state or an expired attempt is {@code request.sign_in_expired}, and nothing is created. A known
 * Google identity gets a session; an unknown one is kept, encrypted for a newly minted account id, in the
 * attempt until the visitor chooses a username and accepts the terms.
 *
 * <p>The username step creates the account and its starter library (one system and one campaign, named in
 * the visitor's language; Story 1.11) in one transaction, run as the new account: both exist or neither does.
 * A failure leaves the attempt, and its account id, for another try.
 *
 * <p>An unknown Google id whose verified address belongs to a password account (Story 8.2 part B) reaches that
 * account instead, so one person has one account, when Google hosts the address (Gmail, or Workspace's {@code hd}):
 * in one transaction, as that account, the Google id is linked at the next seal version and
 * {@code account.google_linked} audited. An active account keeps its password; an unconfirmed one becomes active and
 * confirmed, loses its password hash and its link (Google wins over whoever signed the address up), and
 * {@code account.confirmed} is audited too. A notice is then mailed to the account's address, and a session starts. A
 * blocked password account at the address is {@code request.account_blocked} and a deleting one
 * {@code request.sign_in_refused}; an active or unconfirmed one at an address Google does not host is
 * {@code request.address_in_use}: nothing changes, and the attempt is over. A link that another change beat is
 * {@code request.sign_in_expired}.
 */
@Service
public class SignIn {

    public static final Duration ATTEMPT_LIFETIME = Duration.ofMinutes(10);
    /**
     * The version of the published terms of use and privacy notice (Story 10.2): one date for both, because one tick
     * accepts both. A change of either text is a new date, here and in the frontend.
     */
    public static final String TERMS_VERSION = "2026-12-03";
    /** The text a frontend from before Story 10.2 shows: it names no version. */
    public static final String DRAFT_TERMS_VERSION = "2026-11-16-draft";
    /** Nobody's acceptance: the owner took over an unconfirmed account that another person may have signed up. */
    public static final String NO_TERMS_VERSION = "none";
    static final String AUDIT_GOOGLE_LINKED = "account.google_linked";
    private static final Logger log = LoggerFactory.getLogger(SignIn.class);

    private final SignInAttemptStore attempts;
    private final Accounts accounts;
    private final Sessions sessions;
    private final GoogleSignIn google;
    private final Vault vault;
    private final Library library;
    private final AccountConfirmationStore confirmations;
    private final AuditLog audit;
    private final AccountMails mails;
    private final Mailer mailer;
    private final ObjectProvider<PlatformTransactionManager> transactions;
    private final Clock clock;
    private final FirstAdministrator firstAdministrator;
    private final AccountBlocks blocks;

    @SuppressWarnings("java:S107") // the collaborators of one flow, each used by it
    SignIn(SignInAttemptStore attempts, Accounts accounts, Sessions sessions, GoogleSignIn google, Vault vault,
           Library library, AccountConfirmationStore confirmations, AuditLog audit, AccountMails mails, Mailer mailer,
           ObjectProvider<PlatformTransactionManager> transactions, ObjectProvider<Clock> clock,
           FirstAdministrator firstAdministrator, AccountBlocks blocks) {
        this.blocks = blocks;
        this.attempts = attempts;
        this.accounts = accounts;
        this.sessions = sessions;
        this.google = google;
        this.vault = vault;
        this.library = library;
        this.confirmations = confirmations;
        this.audit = audit;
        this.mails = mails;
        this.mailer = mailer;
        this.transactions = transactions;
        this.clock = clock.getIfAvailable(Clock::systemUTC);
        this.firstAdministrator = firstAdministrator;
    }

    public record Started(String attemptToken, String authorizationUrl, Duration lifetime) {
        @Override
        public String toString() {
            return "Started[hidden]";
        }
    }

    /** A signed-in visitor's session grant, or none when the username step comes next. */
    public record Outcome(Optional<Sessions.Grant> session) {
        @Override
        public String toString() {
            return "Outcome[signedIn=" + session.isPresent() + "]";
        }
    }

    public Started start() {
        String token = Tokens.newToken();
        attempts.save(attemptKey(token), SignInAttempt.started(clock.instant().plus(ATTEMPT_LIFETIME)), ATTEMPT_LIFETIME);
        log.atInfo().log("sign_in.started");
        return new Started(token, google.authorizationUrl(state(token), nonce(token), vault.pkceChallenge(verifier(token))),
                ATTEMPT_LIFETIME);
    }

    /**
     * Google's redirect, relayed by the frontend with the attempt token of the visitor's cookie; {@code language} is the
     * visitor's, for the notice of a link (Story 8.2 part B).
     */
    public Outcome callback(String attemptToken, String state, String code, String error, Language language) {
        if (!Tokens.wellFormed(attemptToken)) {
            throw expired("no_attempt");
        }
        SignInAttempt attempt = attempts.take(attemptKey(attemptToken)).orElseThrow(() -> expired("no_attempt"));
        Instant now = clock.instant();
        if (attempt.stage() != SignInAttempt.Stage.STARTED) {
            throw expired("reused");
        }
        if (!now.isBefore(attempt.expiresAt())) {
            throw expired("expired");
        }
        if (!Tokens.sameText(state(attemptToken), state)) {
            throw expired("state");
        }
        if (error != null || code == null || code.isBlank()) {
            log.atInfo().addKeyValue("reason", "google_error").log("sign_in.refused");
            throw new ApiException(AccountProblems.SIGN_IN_REFUSED);
        }
        GoogleIdentity identity = google.exchange(code, verifier(attemptToken), nonce(attemptToken));
        // Story 9.8: an automatic block that is due ends here, as it does for the account at the address below.
        Optional<Account> known = accounts.byGoogleId(identity.subject()).map(blocks::current);
        if (known.isPresent()) {
            if (!known.get().active()) {
                // Refused before any change: a blocked or deleting account is left exactly as it is.
                log.atInfo().addKeyValue("reason", "account_" + known.get().state()).addKeyValue("accountId", known.get().id())
                        .log("sign_in.refused");
                // An unconfirmed (Story 8.1) or blocked (Story 8.2) account is told so; a deleting one is only refused.
                throw new ApiException(switch (known.get().state()) {
                    case Account.STATE_UNCONFIRMED -> AccountProblems.ACCOUNT_UNCONFIRMED;
                    case Account.STATE_BLOCKED -> blocked(known.get());
                    default -> AccountProblems.SIGN_IN_REFUSED;
                });
            }
            Account account = accounts.withEmail(known.get(), identity.email());
            if (!account.email().equals(known.get().email())) {
                account = firstAdministrator.considered(account);
            }
            log.atInfo().addKeyValue("accountId", account.id()).log("sign_in.returning");
            return new Outcome(Optional.of(sessions.start(account)));
        }
        Optional<Account> atAddress = accounts.passwordAccountAt(identity.email()).map(blocks::current);
        if (atAddress.isPresent()) {
            return new Outcome(Optional.of(linked(atAddress.get(), identity, language)));
        }
        UUID accountId = Ids.newId();
        attempts.save(attemptKey(attemptToken), SignInAttempt.identified(attempt.expiresAt(), accountId,
                        accounts.encryptGoogleId(accountId, identity.subject()), accounts.encryptEmail(accountId, identity.email())),
                Duration.between(now, attempt.expiresAt()));
        log.atInfo().log("sign_in.username_required");
        return new Outcome(Optional.empty());
    }

    /**
     * The username step of a first sign-in: creates the account and its starter library named in
     * {@code language}, ends the attempt and starts a session. The attempt stays when the username is taken
     * or invalid, the terms are not accepted or the creation fails, so the visitor can try again within the
     * attempt's 10 minutes, with the same account id. {@code termsVersion} is the version the visitor was shown, null
     * from a frontend that names none.
     */
    public Sessions.Grant complete(String attemptToken, String username, boolean termsAccepted, String termsVersion,
                                   Language language) {
        if (!Tokens.wellFormed(attemptToken)) {
            throw expired("no_attempt");
        }
        byte[] key = attemptKey(attemptToken);
        SignInAttempt attempt = attempts.find(key).orElseThrow(() -> expired("no_attempt"));
        Instant now = clock.instant();
        if (attempt.stage() != SignInAttempt.Stage.IDENTIFIED || !now.isBefore(attempt.expiresAt())) {
            throw expired(attempt.stage() != SignInAttempt.Stage.IDENTIFIED ? "not_identified" : "expired");
        }
        if (!Usernames.valid(username)) {
            throw new ApiException(AccountProblems.USERNAME_INVALID);
        }
        String accepted = acceptedTerms(termsAccepted, termsVersion);
        Account account;
        try {
            account = OwnerContext.callAs(attempt.accountId(), () -> new TransactionTemplate(transactions.getObject())
                    .execute(status -> {
                        Account created = accounts.create(attempt.accountId(), attempt.googleId(), attempt.email(),
                                username, accepted, now);
                        library.createStarter(language);
                        return created;
                    }));
        } catch (ApiException failed) {
            if (failed.problem().equals(AccountProblems.SIGN_IN_EXPIRED)) {
                // The identity has an account already (another attempt finished first): this one is over.
                attempts.delete(key);
            }
            throw failed;
        }
        attempts.delete(key);
        return sessions.start(firstAdministrator.considered(account));
    }

    /**
     * The version a new account records: the one its visitor was shown, never another. Unticked terms are
     * {@code request.terms_required}; a version that is no longer the current one is {@code request.terms_outdated}.
     */
    static String acceptedTerms(boolean termsAccepted, String termsVersion) {
        if (!termsAccepted) {
            throw new ApiException(AccountProblems.TERMS_REQUIRED);
        }
        if (termsVersion == null) {
            return DRAFT_TERMS_VERSION;
        }
        if (!TERMS_VERSION.equals(termsVersion)) {
            throw new ApiException(AccountProblems.TERMS_OUTDATED);
        }
        return termsVersion;
    }

    /**
     * Links the Google identity to the password account at its address (Story 8.2 part B) and starts a session; the
     * notice follows the commit, and a notice that cannot be sent changes neither.
     */
    private Sessions.Grant linked(Account found, GoogleIdentity identity, Language language) {
        boolean unconfirmed = Account.STATE_UNCONFIRMED.equals(found.state());
        if (!unconfirmed && !found.active()) {
            // Refused before any change: a new Google account must not get around a block either.
            log.atInfo().addKeyValue("reason", "account_" + found.state()).addKeyValue("accountId", found.id())
                    .log("sign_in.refused");
            if (!Account.STATE_BLOCKED.equals(found.state())) {
                throw new ApiException(AccountProblems.SIGN_IN_REFUSED);
            }
            // An address Google does not host proves nothing about the account, so it is not told when the block ends.
            throw new ApiException(identity.googleHosted() ? blocked(found) : AccountProblems.ACCOUNT_BLOCKED);
        }
        if (!identity.googleHosted()) {
            // Google verified the address but does not host it, so it does not prove who owns it now: no link, no new
            // account at the address either (the attempt was taken already, so it is over).
            log.atInfo().addKeyValue("reason", "address_not_hosted").addKeyValue("accountId", found.id())
                    .log("sign_in.refused");
            throw new ApiException(AccountProblems.ADDRESS_IN_USE);
        }
        Optional<Account> linked = Objects.requireNonNull(OwnerContext.callAs(found.id(), () -> new TransactionTemplate(transactions.getObject())
                .execute(status -> {
                    if (unconfirmed) {
                        // The link before the account row, in the order a confirmation takes them, so the two cannot
                        // deadlock; a link that fails below rolls this back.
                        confirmations.deleteByAccount(found.id());
                    }
                    Optional<Account> account = accounts.linkGoogle(found, identity);
                    if (account.isEmpty()) {
                        status.setRollbackOnly();
                        return account;
                    }
                    Map<String, Object> details = Map.of("sealVersion", account.get().sealVersion());
                    audit.appendBy(found.id(), AUDIT_GOOGLE_LINKED, found.id(), details);
                    if (unconfirmed) {
                        audit.appendBy(found.id(), SignUp.AUDIT_CONFIRMED, found.id(), details);
                    }
                    return account;
                })), "a link decides");
        if (linked.isEmpty()) {
            throw expired("link_changed");
        }
        log.atInfo().addKeyValue("accountId", found.id())
                .addKeyValue("outcome", unconfirmed ? "unconfirmed_taken" : "linked").log("sign_in.google_linked");
        mailer.send(mails.googleLinked(linked.get().email(), linked.get(), unconfirmed, language));
        // As for a returning Google account: Google's spelling of the address, then the session at the final seal version.
        Account account = firstAdministrator.considered(accounts.withEmail(linked.get(), identity.email()));
        return sessions.start(account);
    }

    private ApiProblem blocked(Account account) {
        return blocks.endOf(account).map(AccountProblems::accountBlocked).orElse(AccountProblems.ACCOUNT_BLOCKED);
    }

    private byte[] attemptKey(String token) {
        return vault.tokenHash("sign-in", token);
    }

    private String state(String token) {
        return Tokens.base64Url(vault.tokenHash("sign-in-state", token));
    }

    private String nonce(String token) {
        return Tokens.base64Url(vault.tokenHash("sign-in-nonce", token));
    }

    /** 43 characters, as PKCE requires (RFC 7636: 43 to 128). */
    private String verifier(String token) {
        return Tokens.base64Url(vault.tokenHash("sign-in-pkce", token));
    }

    private static ApiException expired(String reason) {
        log.atInfo().addKeyValue("reason", reason).log("sign_in.refused");
        return new ApiException(AccountProblems.SIGN_IN_EXPIRED);
    }
}
