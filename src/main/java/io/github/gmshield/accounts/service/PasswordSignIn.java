package io.github.gmshield.accounts.service;

import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.shared.service.ApiProblem;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Sign-in with a username or an address and a password (Story 8.2 part A). It exists only while password sign-up is
 * open (the switch {@code GMSHIELD_PASSWORD_SIGN_UP}): otherwise {@code request.sign_up_closed} (404), checked first.
 *
 * <p>An unknown login, a wrong password, an account without a password and an account being deleted all get one
 * answer, {@code request.credentials_wrong} (400), and one Argon2 verify each (see {@link Accounts#withPassword}); a
 * password longer than any sign-up accepts gets it at once. Only the right password reveals the account's state: an
 * active account gets a session, as Google sign-in does; an unconfirmed one gets a pending token for "Enviar de novo"
 * (Story 8.1 part B); a blocked one is {@code request.account_blocked} (403). Story 8.5's counters go in front of it.
 */
@Service
public class PasswordSignIn {

    private static final Logger log = LoggerFactory.getLogger(PasswordSignIn.class);

    private final SignUp signUp;
    private final Accounts accounts;
    private final Sessions sessions;

    PasswordSignIn(SignUp signUp, Accounts accounts, Sessions sessions) {
        this.signUp = signUp;
        this.accounts = accounts;
        this.sessions = sessions;
    }

    /** A session for an active account, or the pending token of an unconfirmed one; exactly one is present. */
    public record Outcome(Optional<Sessions.Grant> session, Optional<String> pending) {
        @Override
        public String toString() {
            return "Outcome[signedIn=" + session.isPresent() + "]";
        }
    }

    /** Whether password sign-in exists: the switch of password sign-up. */
    public boolean open() {
        return signUp.open();
    }

    /** Signs in with a login (a username, or an address when it holds "@") and a password; see the class. */
    public Outcome signIn(String login, String password) {
        if (!signUp.open()) {
            throw new ApiException(AccountProblems.SIGN_UP_CLOSED);
        }
        if (password != null && password.length() > SignUp.CONFIRM_PASSWORD_MAX_CHARS) {
            // Longer than any password a sign-up accepts: wrong, without spending Argon2 time on it.
            throw refused("too_long", null, AccountProblems.CREDENTIALS_WRONG);
        }
        Optional<Account> matched = accounts.withPassword(login == null ? "" : login,
                PasswordRules.normalized(password == null ? "" : password));
        if (matched.isEmpty()) {
            throw refused("credentials_wrong", null, AccountProblems.CREDENTIALS_WRONG);
        }
        Account account = matched.get();
        return switch (account.state()) {
            case Account.STATE_ACTIVE -> {
                log.atInfo().addKeyValue("accountId", account.id()).log("sign_in.password");
                yield new Outcome(Optional.of(sessions.start(account)), Optional.empty());
            }
            case Account.STATE_UNCONFIRMED -> {
                log.atInfo().addKeyValue("accountId", account.id()).addKeyValue("outcome", "unconfirmed")
                        .log("sign_in.password");
                yield new Outcome(Optional.empty(), Optional.of(signUp.pending(account)));
            }
            case Account.STATE_BLOCKED -> throw refused("account_blocked", account, AccountProblems.ACCOUNT_BLOCKED);
            default -> throw refused("account_" + account.state(), account, AccountProblems.CREDENTIALS_WRONG);
        };
    }

    private static ApiException refused(String reason, Account account, ApiProblem problem) {
        var line = log.atInfo().addKeyValue("reason", reason).addKeyValue("method", "password");
        if (account != null) {
            line = line.addKeyValue("accountId", account.id());
        }
        line.log("sign_in.refused");
        return new ApiException(problem);
    }
}
