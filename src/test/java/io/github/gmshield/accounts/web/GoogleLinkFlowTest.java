package io.github.gmshield.accounts.web;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.gmshield.accounts.data.AccountRow;
import io.github.gmshield.accounts.data.InMemoryAccountConfirmationStore;
import io.github.gmshield.accounts.data.InMemoryAccountStore;
import io.github.gmshield.accounts.service.MailTransport;
import io.github.gmshield.accounts.service.SignIn;
import io.github.gmshield.audit.data.AuditRow;
import io.github.gmshield.audit.data.InMemoryAuditStore;
import io.github.gmshield.shared.service.JsonLineLogFormatter;
import io.github.gmshield.vault.service.Vault;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * A Google sign-in reaches the password account at the same address (Story 8.2 part B), as the frontend calls it in
 * test mode: every row of the story's I/O matrix, the notice in the callback's language, and what the log and the
 * audit never hold (no address and no Google id). Addresses are Gmail ones, which Google hosts, unless a test says
 * otherwise; a stand-in code ending in {@code .hd} says the ID token carries Workspace's {@code hd}. Tests that change
 * the shared in-memory rows by hand put them back in {@code finally}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "GMSHIELD_MODE=test")
@ActiveProfiles({"test-mode", "unit"})
@Import(SignUpFlowTest.Stores.class)
class GoogleLinkFlowTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** A low-entropy phrase of at least 12 characters, not on the breached list, so Gitleaks reads no secret. */
    private static final String PHRASE = "aaaa bbbb cccc";
    /** The address domain whose mails the test mailer refuses while it is refusing ({@link SignUpFlowTest}). */
    private static final String UNDELIVERABLE = "@refused.example.test";

    @Value("${local.server.port}")
    private int port;

    @Autowired
    private InMemoryAccountStore accounts;

    @Autowired
    private InMemoryAccountConfirmationStore confirmations;

    @Autowired
    private InMemoryAuditStore audit;

    @Autowired
    private MailTransport transport;

    @Autowired
    private Vault vault;

    private final HttpClient client = HttpClient.newHttpClient();
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
    private final Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
    /** What must never reach the log or an audit entry: addresses, Google ids, usernames, tokens and the password. */
    private final List<String> secrets = new ArrayList<>(List.of(PHRASE));

    @BeforeEach
    void captureLog() {
        ((SignUpFlowTest.RefusingTransport) transport).refusing = true;
        logged.list = new java.util.concurrent.CopyOnWriteArrayList<>();
        logged.start();
        root.addAppender(logged);
    }

    @AfterEach
    void nothingSecretWasLoggedOrAudited() {
        ((SignUpFlowTest.RefusingTransport) transport).refusing = true;
        root.detachAppender(logged);
        logged.stop();
        String lines = String.join("", logged.list.stream().map(new JsonLineLogFormatter()::format).toList());
        for (String secret : secrets) {
            assertThat(lines).as("the log").doesNotContainIgnoringCase(secret);
            for (AuditRow row : audit.rows) {
                assertThat(row.details()).doesNotContainIgnoringCase(secret);
            }
        }
        assertThat(lines).as("the log").doesNotContain("example.test").doesNotContainIgnoringCase("gmail.com");
    }

    @Test
    void theOwnerOfAnActivePasswordAccountReachesItWithGoogleAndKeepsThePassword() throws Exception {
        String username = username("dono");
        String email = address("dono");
        String confirmSession = activeAccount(username, email);
        AccountRow before = onlyPasswordAccountOf(email);
        String sub = sub();

        JsonNode answer = callback(code(sub, email), "en", 200);

        assertThat(answer.path("outcome").asString()).isEqualTo("signed_in");
        String session = sessionOf(answer);
        assertThat(me(session).path("id").asString()).isEqualTo(before.id().toString());
        AccountRow linked = accounts.findById(before.id()).orElseThrow();
        assertThat(linked.googleIdFingerprint()).isEqualTo(vault.fingerprint("account", "google_id", sub));
        assertThat(linked.passwordHash()).isEqualTo(before.passwordHash());
        assertThat(linked.username()).isEqualTo(before.username());
        assertThat(linked.termsVersion()).isEqualTo(before.termsVersion());
        assertThat(linked.termsAcceptedAt()).isEqualTo(before.termsAcceptedAt());
        assertThat(linked.state()).isEqualTo("active");
        assertThat(linked.confirmed()).isTrue();
        assertThat(linked.sealVersion()).isEqualTo(before.sealVersion() + 1);
        // The seal version rose, so the session of the confirmation must renew, as after an address change.
        HttpResponse<String> stale = meRaw(confirmSession);
        assertThat(stale.statusCode()).isEqualTo(401);
        assertThat(JSON.readTree(stale.body()).path("code").asString()).isEqualTo("session.renewal_required");
        assertThat(actions(before.id())).containsExactly("account.confirmed", "account.google_linked");
        assertThat(detailsOf(before.id(), "account.google_linked")).isEqualTo("{\"sealVersion\":" + linked.sealVersion() + "}");

        // The notice, in the callback's language.
        JsonNode mail = latestMail(email);
        assertThat(mail.path("kind").asString()).isEqualTo("google_linked");
        assertThat(mail.path("subject").asString()).isEqualTo("Your account now also signs in with Google");
        assertThat(mail.path("text").asString()).contains("Hello, " + username + "!").contains("reply to this email");

        // A sign-up at the address now gets the "account exists" mail for an account with both credentials.
        assertThat(signUp(username("de_novo"), email).statusCode()).isEqualTo(202);
        JsonNode exists = latestMail(email);
        assertThat(exists.path("kind").asString()).isEqualTo("account_exists");
        assertThat(exists.path("text").asString()).contains("entra com o Google ou com a senha dela");

        // The password still signs in, and a returning Google sign-in finds the account by its id.
        HttpResponse<String> password = signIn(username, PHRASE);
        assertThat(password.statusCode()).as(password.body()).isEqualTo(200);
        secrets.add(JSON.readTree(password.body()).path("session").path("sessionToken").asString());
        JsonNode again = callback(code(sub, email), null, 200);
        assertThat(me(sessionOf(again)).path("id").asString()).isEqualTo(before.id().toString());
        assertThat(accounts.findById(before.id()).orElseThrow().sealVersion()).isEqualTo(linked.sealVersion());
        assertThat(actions(before.id())).containsExactly("account.confirmed", "account.google_linked");
    }

    @Test
    void googlesAddressInAnotherCaseReachesTheAccount() throws Exception {
        String email = address("caixa");
        activeAccount(username("caixa"), email);
        AccountRow before = onlyPasswordAccountOf(email);
        String googleEmail = email.substring(0, 1).toUpperCase(Locale.ROOT) + email.substring(1).toUpperCase(Locale.ROOT);
        secrets.add(googleEmail);

        JsonNode answer = callback(code(sub(), googleEmail), "pt-BR", 200);

        assertThat(me(sessionOf(answer)).path("id").asString()).isEqualTo(before.id().toString());
        assertThat(accounts.findById(before.id()).orElseThrow().googleIdFingerprint()).isNotNull();
        assertThat(latestMail(email).path("subject").asString()).isEqualTo("Sua conta agora também entra com Google");
    }

    @Test
    void aNoticeThatCannotBeSentUndoesNeitherTheLinkNorTheSignIn() throws Exception {
        String email = "falha-" + UUID.randomUUID().toString().substring(0, 8) + UNDELIVERABLE;
        secrets.add(email);
        ((SignUpFlowTest.RefusingTransport) transport).refusing = false;
        activeAccount(username("falha"), email);
        ((SignUpFlowTest.RefusingTransport) transport).refusing = true;
        AccountRow before = onlyPasswordAccountOf(email);

        // A Workspace address (hd), so Google hosts it although it is not Gmail.
        JsonNode answer = callback(code(sub(), email) + ".hd", "en", 200);

        assertThat(me(sessionOf(answer)).path("id").asString()).isEqualTo(before.id().toString());
        assertThat(accounts.findById(before.id()).orElseThrow().googleIdFingerprint()).isNotNull();
        assertThat(latestMail(email).path("kind").asString()).isEqualTo("confirmation");
        assertThat(logged.list).anySatisfy(event -> {
            assertThat(event.getFormattedMessage()).isEqualTo("mail.failed");
            assertThat(event.getKeyValuePairs()).anySatisfy(pair -> {
                assertThat(pair.key).isEqualTo("kind");
                assertThat(pair.value).isEqualTo("google_linked");
            });
        });
    }

    @Test
    void anUnconfirmedPasswordAccountBecomesGoogleOnlyActiveAndConfirmed() throws Exception {
        String username = username("ocupado");
        String email = address("ocupado");
        assertThat(signUp(username, email).statusCode()).isEqualTo(202);
        String link = token(latestMail(email));
        secrets.add(link);
        AccountRow before = onlyPasswordAccountOf(email);
        assertThat(confirmations.rows).containsKey(before.id());

        // A language that is not offered is ignored: the notice goes in pt-BR.
        JsonNode answer = callback(code(sub(), email), "fr", 200);

        JsonNode me = me(sessionOf(answer));
        assertThat(me.path("id").asString()).isEqualTo(before.id().toString());
        // Story 10.2: whoever signed up accepted the terms, not the owner, so the owner is asked.
        assertThat(me.path("termsAccepted").asBoolean(true)).isFalse();
        AccountRow linked = accounts.findById(before.id()).orElseThrow();
        assertThat(linked.state()).isEqualTo("active");
        assertThat(linked.confirmed()).isTrue();
        assertThat(linked.termsVersion()).isEqualTo(SignIn.NO_TERMS_VERSION);
        assertThat(linked.passwordHash()).isNull();
        assertThat(linked.googleIdFingerprint()).isNotNull();
        assertThat(linked.username()).isEqualTo(before.username());
        assertThat(linked.sealVersion()).isEqualTo(before.sealVersion() + 1);
        assertThat(confirmations.rows).doesNotContainKey(before.id());
        assertThat(actions(before.id())).containsExactly("account.google_linked", "account.confirmed");
        JsonNode mail = latestMail(email);
        assertThat(mail.path("kind").asString()).isEqualTo("google_linked");
        // Its own wording: the account now signs in only with Google; it promises no password (Story 8.3).
        assertThat(mail.path("subject").asString()).isEqualTo("Sua conta agora entra com Google");
        assertThat(mail.path("text").asString()).contains("entra só com o Google").doesNotContain("recuperação")
                .contains("responda a este e-mail").doesNotContain("também");

        // The squatter's password and link no longer work.
        HttpResponse<String> password = signIn(username, PHRASE);
        assertThat(password.statusCode()).isEqualTo(400);
        assertThat(JSON.readTree(password.body()).path("code").asString()).isEqualTo("request.credentials_wrong");
        HttpResponse<String> confirmed = confirm(link);
        assertThat(confirmed.statusCode()).isEqualTo(400);
        assertThat(JSON.readTree(confirmed.body()).path("code").asString()).isEqualTo("request.confirmation_invalid");
        assertThat(accounts.findById(before.id()).orElseThrow()).isEqualTo(linked);
    }

    @Test
    void aBlockedPasswordAccountAtTheAddressRefusesTheSignInAndNothingChanges() throws Exception {
        String email = address("bloq");
        activeAccount(username("bloq"), email);
        AccountRow original = onlyPasswordAccountOf(email);
        try {
            AccountRow blocked = setState(original, "blocked");
            String sub = sub();
            Map<String, String> attempt = start();

            JsonNode problem = callback(attempt, code(sub, email), "en", 403);

            assertThat(problem.path("code").asString()).isEqualTo("request.account_blocked");
            assertThat(accounts.findById(blocked.id()).orElseThrow()).isEqualTo(blocked);
            assertThat(actions(blocked.id())).containsExactly("account.confirmed");
            attemptIsUsedUp(attempt, sub);
        } finally {
            accounts.put(original);
        }
    }

    @Test
    void aDeletingPasswordAccountAtTheAddressIsOnlyRefused() throws Exception {
        String email = address("saindo");
        activeAccount(username("saindo"), email);
        AccountRow original = onlyPasswordAccountOf(email);
        try {
            AccountRow deleting = setState(original, "deleting");
            String sub = sub();
            Map<String, String> attempt = start();

            JsonNode problem = callback(attempt, code(sub, email), "en", 400);

            assertThat(problem.path("code").asString()).isEqualTo("request.sign_in_refused");
            assertThat(accounts.findById(deleting.id()).orElseThrow()).isEqualTo(deleting);
            assertThat(actions(deleting.id())).containsExactly("account.confirmed");
            attemptIsUsedUp(attempt, sub);
        } finally {
            accounts.put(original);
        }
    }

    @Test
    void aConfirmationBetweenTheLookupAndTheLinkEndsTheAttemptAndChangesNothing() throws Exception {
        String email = address("confirmado");
        assertThat(signUp(username("confirmado"), email).statusCode()).isEqualTo(202);
        secrets.add(token(latestMail(email)));
        AccountRow before = onlyPasswordAccountOf(email);
        AccountRow confirmed = before.withState("active", true, before.sealVersion() + 1,
                seal(before, "active", true, before.sealVersion() + 1));
        // The owner confirms (the account becomes active at the next seal version) after the callback read the address.
        accounts.afterNextEmailLookup = () -> accounts.put(confirmed);
        try {
            JsonNode problem = callback(code(sub(), email), "en", 400);

            assertThat(problem.path("code").asString()).isEqualTo("request.sign_in_expired");
            assertThat(accounts.findById(before.id()).orElseThrow()).isEqualTo(confirmed);
            // The link's removal was rolled back with the refused link, and nothing was audited or mailed.
            assertThat(confirmations.rows).containsKey(before.id());
            assertThat(actions(before.id())).isEmpty();
            assertThat(latestMail(email).path("kind").asString()).isEqualTo("confirmation");
        } finally {
            accounts.afterNextEmailLookup = null;
            accounts.put(before);
        }
    }

    @Test
    void aWorkspaceAddressReachesTheAccountAsAGmailAddressDoes() throws Exception {
        String email = otherAddress("equipe");
        activeAccount(username("equipe"), email);
        AccountRow before = onlyPasswordAccountOf(email);

        JsonNode answer = callback(code(sub(), email) + ".hd", "en", 200);

        assertThat(me(sessionOf(answer)).path("id").asString()).isEqualTo(before.id().toString());
        assertThat(accounts.findById(before.id()).orElseThrow().googleIdFingerprint()).isNotNull();
        assertThat(latestMail(email).path("subject").asString()).isEqualTo("Your account now also signs in with Google");
    }

    @Test
    void anAddressGoogleDoesNotHostNeitherLinksNorTakesNorMakesAnAccount() throws Exception {
        String activeEmail = otherAddress("fora");
        activeAccount(username("fora"), activeEmail);
        AccountRow active = onlyPasswordAccountOf(activeEmail);
        String pendingEmail = otherAddress("pendente");
        assertThat(signUp(username("pendente"), pendingEmail).statusCode()).isEqualTo(202);
        secrets.add(token(latestMail(pendingEmail)));
        AccountRow unconfirmed = onlyPasswordAccountOf(pendingEmail);

        for (AccountRow row : List.of(active, unconfirmed)) {
            String email = row.id().equals(active.id()) ? activeEmail : pendingEmail;
            List<String> actionsBefore = actions(row.id());
            String sub = sub();
            Map<String, String> attempt = start();

            JsonNode problem = callback(attempt, code(sub, email), "en", 409);

            assertThat(problem.path("code").asString()).isEqualTo("request.address_in_use");
            assertThat(accounts.findById(row.id()).orElseThrow()).isEqualTo(row);
            assertThat(actions(row.id())).isEqualTo(actionsBefore);
            assertThat(latestMail(email).path("kind").asString()).isEqualTo("confirmation");
            attemptIsUsedUp(attempt, sub);
        }
        assertThat(confirmations.rows).containsKey(unconfirmed.id());
    }

    @Test
    void anAddressWithOnlyAnotherGoogleAccountGoesToTheUsernameStep() throws Exception {
        String email = address("outro");
        String first = sub();
        AccountRow other = googleAccount(first, email, username("outro"));

        JsonNode answer = callback(code(sub(), email), "en", 200);

        assertThat(answer.path("outcome").asString()).isEqualTo("username_required");
        assertThat(accounts.findById(other.id()).orElseThrow()).isEqualTo(other);
    }

    @Test
    void anotherChangeBetweenTheLookupAndTheLinkEndsTheAttemptAndATryAgainLinks() throws Exception {
        String email = address("corrida");
        activeAccount(username("corrida"), email);
        AccountRow before = onlyPasswordAccountOf(email);
        String sub = sub();
        // Another change of the account (its seal version rises) lands between the link's read and its write.
        accounts.afterNextFindById = () -> accounts.put(new AccountRow(before.id(), before.tier(), before.state(),
                before.confirmed(), null, null, before.email(), before.emailFingerprint(), before.username(),
                before.usernameFingerprint(), before.passwordHash(), before.termsVersion(), before.termsAcceptedAt(),
                before.sealVersion() + 1, seal(before, before.state(), before.sealVersion() + 1)));

        try {
            JsonNode problem = callback(code(sub, email), "en", 400);

            assertThat(problem.path("code").asString()).isEqualTo("request.sign_in_expired");
            AccountRow moved = accounts.findById(before.id()).orElseThrow();
            assertThat(moved.googleIdFingerprint()).isNull();
            assertThat(actions(before.id())).containsExactly("account.confirmed");

            // The visitor starts again, and the account is linked.
            JsonNode answer = callback(code(sub, email), "en", 200);
            assertThat(me(sessionOf(answer)).path("id").asString()).isEqualTo(before.id().toString());
        } finally {
            accounts.afterNextFindById = null;
            accounts.put(before);
        }
    }

    @Test
    void aGoogleIdTakenBetweenTheLookupAndTheLinkEndsTheAttempt() throws Exception {
        String email = address("tomado");
        activeAccount(username("tomado"), email);
        AccountRow before = onlyPasswordAccountOf(email);
        AccountRow google = googleAccount(sub(), address("tomado"), username("tomado"));
        String sub = sub();
        // Another first sign-in of the same Google id commits between the link's read and its write.
        accounts.afterNextFindById = () -> accounts.put(new AccountRow(google.id(), google.tier(), google.state(),
                google.confirmed(), google.googleId(), vault.fingerprint("account", "google_id", sub), google.email(),
                google.emailFingerprint(), google.username(), google.usernameFingerprint(), null, google.termsVersion(),
                google.termsAcceptedAt(), google.sealVersion(), google.seal()));

        try {
            JsonNode problem = callback(code(sub, email), "en", 400);

            assertThat(problem.path("code").asString()).isEqualTo("request.sign_in_expired");
            assertThat(accounts.findById(before.id()).orElseThrow()).isEqualTo(before);
            assertThat(actions(before.id())).containsExactly("account.confirmed");
        } finally {
            accounts.afterNextFindById = null;
            accounts.put(google);
        }
    }

    // --- helpers ---

    /** A confirmed password account with {@link #PHRASE}, as sign-up and its link make it; the confirmation's session. */
    private String activeAccount(String username, String email) throws Exception {
        assertThat(signUp(username, email).statusCode()).isEqualTo(202);
        String token = token(latestMail(email));
        secrets.add(token);
        HttpResponse<String> confirmed = confirm(token);
        assertThat(confirmed.statusCode()).as(confirmed.body()).isEqualTo(200);
        String session = JSON.readTree(confirmed.body()).path("sessionToken").asString();
        secrets.add(session);
        return session;
    }

    /** A Google account made through the stand-in, as a first sign-in makes it. */
    private AccountRow googleAccount(String sub, String email, String username) throws Exception {
        Map<String, String> attempt = start();
        assertThat(callback(attempt, code(sub, email), null, 200).path("outcome").asString()).isEqualTo("username_required");
        Map<String, Object> complete = new LinkedHashMap<>();
        complete.put("attemptToken", attempt.get("token"));
        complete.put("username", username);
        complete.put("termsAccepted", true);
        HttpResponse<String> created = post(SignInController.COMPLETE, complete);
        assertThat(created.statusCode()).as(created.body()).isEqualTo(200);
        secrets.add(JSON.readTree(created.body()).path("sessionToken").asString());
        return accounts.findByGoogleIdFingerprint(vault.fingerprint("account", "google_id", sub)).orElseThrow();
    }

    /** Another state, sealed the way accounts would seal it (a password account's seal appends its hash). */
    private AccountRow setState(AccountRow row, String state) {
        AccountRow changed = row.withState(state, row.confirmed(), row.sealVersion(), seal(row, state, row.sealVersion()));
        accounts.put(changed);
        return changed;
    }

    private byte[] seal(AccountRow row, String state, int sealVersion) {
        return seal(row, state, row.confirmed(), sealVersion);
    }

    private byte[] seal(AccountRow row, String state, boolean confirmed, int sealVersion) {
        HexFormat hex = HexFormat.of();
        return vault.seal("account", row.id(), row.tier(), state, "", hex.formatHex(row.usernameFingerprint()),
                hex.formatHex(row.emailFingerprint()), Boolean.toString(confirmed), Integer.toString(sealVersion),
                row.passwordHash());
    }

    private AccountRow onlyPasswordAccountOf(String email) {
        List<AccountRow> rows = accounts.findByEmailFingerprint(
                vault.fingerprint("account", "email", email.toLowerCase(Locale.ROOT))).stream()
                .filter(row -> row.googleIdFingerprint() == null).toList();
        assertThat(rows).hasSize(1);
        return rows.getFirst();
    }

    /** The actions of the account's entries, each naming the account as its actor (Story 9.1). */
    private List<String> actions(UUID accountId) {
        List<AuditRow> found = audit.rows.stream().filter(row -> accountId.equals(row.accountId())).toList();
        assertThat(found).allSatisfy(row -> assertThat(row.actorId()).as(row.action()).isEqualTo(accountId));
        return found.stream().map(AuditRow::action).toList();
    }

    private String detailsOf(UUID accountId, String action) {
        return audit.rows.stream().filter(row -> accountId.equals(row.accountId()) && action.equals(row.action()))
                .map(AuditRow::details).findFirst().orElseThrow();
    }

    private String sub() {
        String sub = "link-" + UUID.randomUUID();
        secrets.add(sub);
        return sub;
    }

    /** A Gmail address, which Google hosts. */
    private String address(String prefix) {
        String email = prefix + "-" + UUID.randomUUID().toString().substring(0, 8) + "@gmail.com";
        secrets.add(email);
        return email;
    }

    /** An address Google does not host (it is neither Gmail nor, without {@code .hd}, Workspace). */
    private String otherAddress(String prefix) {
        String email = prefix + "-" + UUID.randomUUID().toString().substring(0, 8) + "@example.test";
        secrets.add(email);
        return email;
    }

    /**
     * The refused callback took the attempt: the username step with the same attempt token is refused, and neither a
     * row nor the Google id is added.
     */
    private void attemptIsUsedUp(Map<String, String> attempt, String sub) throws Exception {
        int rowsBefore = accounts.rows.size();
        Map<String, Object> complete = new LinkedHashMap<>();
        complete.put("attemptToken", attempt.get("token"));
        complete.put("username", username("segunda"));
        complete.put("termsAccepted", true);
        HttpResponse<String> refused = post(SignInController.COMPLETE, complete);
        assertThat(refused.statusCode()).as(refused.body()).isEqualTo(400);
        assertThat(JSON.readTree(refused.body()).path("code").asString()).isEqualTo("request.sign_in_expired");
        assertThat(accounts.rows).hasSize(rowsBefore);
        assertThat(accounts.findByGoogleIdFingerprint(vault.fingerprint("account", "google_id", sub))).isEmpty();
    }

    private String username(String prefix) {
        String username = prefix + "_" + UUID.randomUUID().toString().substring(0, 8);
        secrets.add(username);
        return username;
    }

    private static String code(String sub, String email) {
        return "stand-in." + sub + "." + email;
    }

    private Map<String, String> start() throws Exception {
        JsonNode attempt = JSON.readTree(post(SignInController.START, null).body());
        String token = attempt.path("attemptToken").asString();
        secrets.add(token);
        Map<String, String> started = new LinkedHashMap<>();
        started.put("token", token);
        started.put("state", query(attempt.path("authorizationUrl").asString()).get("state"));
        return started;
    }

    /** A fresh attempt's callback with this code and language (none when null). */
    private JsonNode callback(String code, String language, int expectedStatus) throws Exception {
        return callback(start(), code, language, expectedStatus);
    }

    private JsonNode callback(Map<String, String> attempt, String code, String language, int expectedStatus)
            throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("attemptToken", attempt.get("token"));
        body.put("state", attempt.get("state"));
        body.put("code", code);
        if (language != null) {
            body.put("language", language);
        }
        HttpResponse<String> response = post(SignInController.CALLBACK, body);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(expectedStatus);
        assertThat(response.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        return JSON.readTree(response.body());
    }

    private String sessionOf(JsonNode answer) {
        String session = answer.path("session").path("sessionToken").asString();
        assertThat(session).isNotEmpty();
        secrets.add(session);
        return session;
    }

    private HttpResponse<String> signUp(String username, String email) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("username", username);
        body.put("email", email);
        body.put("password", PHRASE);
        body.put("termsAccepted", true);
        body.put("language", "pt-BR");
        HttpResponse<String> answer = post(SignUpController.SIGN_UP, body);
        JsonNode json = JSON.readTree(answer.body());
        if (json.has("pending")) {
            secrets.add(json.path("pending").asString());
        }
        return answer;
    }

    private HttpResponse<String> signIn(String login, String password) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("login", login);
        body.put("password", password);
        return post(SignInController.PASSWORD, body);
    }

    private HttpResponse<String> confirm(String token) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("token", token);
        body.put("password", PHRASE);
        return post(SignUpController.CONFIRM, body);
    }

    private JsonNode latestMail(String email) throws Exception {
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                        + TestModeMailController.LATEST + "?to=" + URLEncoder.encode(email, StandardCharsets.UTF_8)))
                .header("Authorization", "Bearer " + SignInFlowTest.CREDENTIAL).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return JSON.readTree(response.body());
    }

    private static String token(JsonNode mail) {
        String link = mail.path("link").asString();
        assertThat(link).matches("/confirm\\?token=[A-Za-z0-9_-]{43}");
        return link.substring("/confirm?token=".length());
    }

    private JsonNode me(String session) throws Exception {
        HttpResponse<String> response = meRaw(session);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return JSON.readTree(response.body());
    }

    private HttpResponse<String> meRaw(String session) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + SessionController.ME))
                .header("Authorization", "Bearer " + SignInFlowTest.CREDENTIAL).header("X-Session-Token", session)
                .GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, Map<String, Object> body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Authorization", "Bearer " + SignInFlowTest.CREDENTIAL);
        if (body == null) {
            request.POST(HttpRequest.BodyPublishers.noBody());
        } else {
            request.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static Map<String, String> query(String url) {
        Map<String, String> values = new LinkedHashMap<>();
        for (String pair : URI.create(url).getRawQuery().split("&")) {
            String[] parts = pair.split("=", 2);
            values.put(parts[0], URLDecoder.decode(parts[1], StandardCharsets.UTF_8));
        }
        return values;
    }
}
