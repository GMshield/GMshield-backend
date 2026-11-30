package io.github.gmshield.accounts.web;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.gmshield.accounts.data.AccountRow;
import io.github.gmshield.accounts.data.InMemoryAccountStore;
import io.github.gmshield.accounts.service.Mailer;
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
 * The Account page (Story 8.4 part A), as the frontend calls it in test mode: every row of the story's I/O matrix, and
 * what the log, the audit entries and the answers never hold (the account read answers the username and the address by
 * design, so only passwords are checked there).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "GMSHIELD_MODE=test")
@ActiveProfiles({"test-mode", "unit"})
@Import(SignUpFlowTest.Stores.class)
class AccountFlowTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** Low-entropy phrases of at least 12 characters, not on the breached list, so Gitleaks reads no secret. */
    private static final String PHRASE = "aaaa bbbb cccc";
    private static final String NEW_PHRASE = "aaaa bbbb gggg";
    private static final String WRONG_PHRASE = "aaaa bbbb hhhh";
    /** On the list of passwords known from breaches. */
    private static final String BREACHED = "qwerty123456";
    /** The address whose mails the test mailer refuses while it is refusing (see {@link SignUpFlowTest}). */
    private static final String UNDELIVERABLE = "@refused.example.test";

    @Value("${local.server.port}")
    private int port;

    @Autowired
    private InMemoryAccountStore accounts;

    @Autowired
    private InMemoryAuditStore audit;

    @Autowired
    private Mailer mailer;

    @Autowired
    private Vault vault;

    private final HttpClient client = HttpClient.newHttpClient();
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
    private final Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
    /** What must never reach the log or an audit entry: usernames and addresses (the account read answers them). */
    private final List<String> credentials = new ArrayList<>();
    /** What must never reach the log, an audit entry or any answer: passwords. */
    private final List<String> passwords = new ArrayList<>(List.of(PHRASE, NEW_PHRASE, WRONG_PHRASE));
    /** What must never reach the log or an audit entry, though its own answer carries it: links and session tokens. */
    private final List<String> secrets = new ArrayList<>();
    private final List<String> bodies = new ArrayList<>();

    @BeforeEach
    void captureLog() {
        logged.list = new java.util.concurrent.CopyOnWriteArrayList<>();
        logged.start();
        root.addAppender(logged);
    }

    @AfterEach
    void nothingSecretWasLoggedOrAnswered() {
        ((SignUpFlowTest.RefusingMailer) mailer).refusing = true;
        root.detachAppender(logged);
        logged.stop();
        String lines = lines();
        for (String password : passwords) {
            assertThat(String.join("", bodies)).as("the answers").doesNotContain(password);
        }
        List<String> hidden = new ArrayList<>(credentials);
        hidden.addAll(passwords);
        hidden.addAll(secrets);
        for (String secret : hidden) {
            assertThat(lines).as("the log").doesNotContainIgnoringCase(secret);
            for (AuditRow row : audit.rows) {
                assertThat(row.details()).doesNotContainIgnoringCase(secret);
            }
        }
        assertThat(lines).as("the log").doesNotContain("example.test");
    }

    @Test
    void theSignedInAccountIsReadWithNothingChosenYet() throws Exception {
        String username = username("ler");
        String email = address("ler");
        Active active = activeAccount(username, email);

        HttpResponse<String> read = call("GET", AccountController.ACCOUNT, active.session(), null);

        assertThat(read.statusCode()).as(read.body()).isEqualTo(200);
        assertThat(read.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        JsonNode body = json(read);
        assertThat(body.path("username").asString()).isEqualTo(username);
        assertThat(body.path("email").asString()).isEqualTo(email);
        assertThat(body.path("hasPassword").asBoolean()).isTrue();
        assertThat(body.path("hasGoogle").asBoolean()).isFalse();
        assertThat(body.path("tier").asString()).isEqualTo("ordinary");
        assertThat(body.has("language")).isTrue();
        assertThat(body.path("language").isNull()).isTrue();
        assertThat(body.path("theme").isNull()).isTrue();
    }

    @Test
    void withoutASessionEveryRouteIsRefused() throws Exception {
        assertProblem(call("GET", AccountController.ACCOUNT, null, null), 401, "session.required");
        assertProblem(call("PATCH", AccountController.PREFERENCES, null, Map.of("theme", "dark")), 401,
                "session.required");
        assertProblem(call("POST", AccountController.PASSWORD, null,
                Map.of("currentPassword", PHRASE, "newPassword", NEW_PHRASE)), 401, "session.required");
        assertProblem(call("GET", AccountController.ACCOUNT, "A".repeat(43), null), 401, "session.required");
    }

    @Test
    void aChosenThemeIsStoredUnsealedAndTheNextSignInCarriesIt() throws Exception {
        String username = username("tema");
        String email = address("tema");
        Active active = activeAccount(username, email);
        // A sign-in with nothing stored carries neither value, so the frontend leaves its cookies alone.
        JsonNode first = json(signIn(username, PHRASE)).path("session");
        secrets.add(first.path("sessionToken").asString());
        assertThat(first.has("language")).isFalse();
        assertThat(first.has("theme")).isFalse();
        AccountRow before = accounts.findById(active.id()).orElseThrow();
        int auditRows = audit.rows.size();

        HttpResponse<String> stored = call("PATCH", AccountController.PREFERENCES, active.session(),
                Map.of("theme", "dark"));

        assertThat(stored.statusCode()).as(stored.body()).isEqualTo(204);
        assertThat(stored.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        AccountRow after = accounts.findById(active.id()).orElseThrow();
        assertThat(after.theme()).isEqualTo("dark");
        assertThat(after.language()).isNull();
        assertThat(after.sealVersion()).isEqualTo(before.sealVersion());
        assertThat(after.seal()).isEqualTo(before.seal());
        assertThat(audit.rows).hasSize(auditRows);
        // The session goes on: no renewal is needed for a preference.
        JsonNode read = json(call("GET", AccountController.ACCOUNT, active.session(), null));
        assertThat(read.path("theme").asString()).isEqualTo("dark");
        assertThat(read.path("language").isNull()).isTrue();

        assertThat(call("PATCH", AccountController.PREFERENCES, active.session(), Map.of("language", "en"))
                .statusCode()).isEqualTo(204);
        AccountRow both = accounts.findById(active.id()).orElseThrow();
        assertThat(both.language()).isEqualTo("en");
        assertThat(both.theme()).isEqualTo("dark");

        JsonNode next = json(signIn(email, PHRASE)).path("session");
        secrets.add(next.path("sessionToken").asString());
        assertThat(next.path("theme").asString()).isEqualTo("dark");
        assertThat(next.path("language").asString()).isEqualTo("en");
        // A renewal carries neither: only a sign-in replaces the cookies.
        HttpResponse<String> renewed = call("POST", SessionController.RENEWAL, next.path("sessionToken").asString(), null);
        assertThat(renewed.statusCode()).as(renewed.body()).isEqualTo(200);
        secrets.add(json(renewed).path("sessionToken").asString());
        assertThat(json(renewed).has("theme")).isFalse();
        assertThat(json(renewed).has("language")).isFalse();
    }

    @Test
    void aValueNotOfferedOrNeitherIsRefusedAndNothingIsStored() throws Exception {
        Active active = activeAccount(username("ruim"), address("ruim"));
        Map<String, Object> neither = new LinkedHashMap<>();
        neither.put("theme", null);

        for (Map<String, Object> body : List.<Map<String, Object>>of(Map.of("theme", "pink"), Map.of("language", "fr"),
                Map.of("language", "en", "theme", "pink"), Map.of(), neither, Map.of("theme", "Dark"))) {
            assertProblem(call("PATCH", AccountController.PREFERENCES, active.session(), body), 400,
                    "request.preference_invalid");
        }

        AccountRow row = accounts.findById(active.id()).orElseThrow();
        assertThat(row.language()).isNull();
        assertThat(row.theme()).isNull();
    }

    @Test
    void aChangedPasswordEndsTheOtherSessionsKeepsThisBrowserSignedInAuditsAndMailsANotice() throws Exception {
        String username = username("troca");
        String email = address("troca");
        Active active = activeAccount(username, email);
        // Browser B: another session of the same account.
        String other = json(signIn(username, PHRASE)).path("session").path("sessionToken").asString();
        secrets.add(other);
        assertThat(call("PATCH", AccountController.PREFERENCES, active.session(), Map.of("theme", "dark")).statusCode())
                .isEqualTo(204);
        AccountRow before = accounts.findById(active.id()).orElseThrow();

        HttpResponse<String> changed = changePassword(active.session(), PHRASE, NEW_PHRASE, "pt-BR");

        assertThat(changed.statusCode()).as(changed.body()).isEqualTo(200);
        assertThat(changed.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        JsonNode grant = json(changed);
        String session = grant.path("sessionToken").asString();
        secrets.add(session);
        assertThat(grant.path("theme").asString()).isEqualTo("dark");
        assertThat(grant.path("expiresInSeconds").asLong()).isPositive();
        // This browser's new session works; both old sessions are over and cannot even renew.
        assertThat(call("GET", AccountController.ACCOUNT, session, null).statusCode()).isEqualTo(200);
        for (String old : new String[] {active.session(), other}) {
            assertThat(call("GET", SessionController.ME, old, null).statusCode()).isEqualTo(401);
            assertThat(call("POST", SessionController.RENEWAL, old, null).statusCode()).isEqualTo(401);
        }
        AccountRow after = accounts.findById(active.id()).orElseThrow();
        assertThat(after.sealVersion()).isEqualTo(before.sealVersion() + 1);
        assertThat(after.passwordHash()).isNotEqualTo(before.passwordHash()).startsWith("$argon2id$");
        assertThat(after.state()).isEqualTo("active");
        assertThat(after.confirmed()).isTrue();
        assertThat(after.theme()).isEqualTo("dark");
        assertThat(audited("account.password_changed", active.id()))
                .containsExactly("{\"sealVersion\":" + after.sealVersion() + "}");
        assertThat(lines()).contains("account_settings.password_changed").contains("password_changed");
        JsonNode mail = latestMail(email);
        assertThat(mail.path("kind").asString()).isEqualTo("password_changed");
        assertThat(mail.path("subject").asString()).isEqualTo("Sua senha do GMshield foi alterada");
        assertThat(mail.path("text").asString()).contains(username).contains("/forgot-password")
                .contains("recupere a senha");
        assertThat(mail.path("link").isNull()).isTrue();
        // The old password is refused, the new one signs in.
        assertProblem(signIn(username, PHRASE), 400, "request.credentials_wrong");
        HttpResponse<String> signedIn = signIn(email, NEW_PHRASE);
        assertThat(signedIn.statusCode()).as(signedIn.body()).isEqualTo(200);
        secrets.add(json(signedIn).path("session").path("sessionToken").asString());
    }

    @Test
    void theNoticeIsInTheStoredLanguageElseTheRequests() throws Exception {
        String email = address("lingua");
        Active active = activeAccount(username("lingua"), email);
        HttpResponse<String> first = changePassword(active.session(), PHRASE, NEW_PHRASE, "en");
        assertThat(first.statusCode()).as(first.body()).isEqualTo(200);
        assertThat(latestMail(email).path("subject").asString()).isEqualTo("Your GMshield password was changed");
        String session = json(first).path("sessionToken").asString();
        secrets.add(session);
        assertThat(call("PATCH", AccountController.PREFERENCES, session, Map.of("language", "pt-BR")).statusCode())
                .isEqualTo(204);

        HttpResponse<String> second = changePassword(session, NEW_PHRASE, PHRASE, "en");

        assertThat(second.statusCode()).as(second.body()).isEqualTo(200);
        String latest = json(second).path("sessionToken").asString();
        secrets.add(latest);
        assertThat(latestMail(email).path("subject").asString()).isEqualTo("Sua senha do GMshield foi alterada");
        assertProblem(changePassword(latest, PHRASE, NEW_PHRASE, "fr"), 400, "request.invalid");
    }

    @Test
    void aNoticeThatFailsIsLoggedByItsCodeAndTheChangeStands() throws Exception {
        String email = "falha-" + UUID.randomUUID().toString().substring(0, 8) + UNDELIVERABLE;
        credentials.add(email);
        ((SignUpFlowTest.RefusingMailer) mailer).refusing = false;
        Active active = activeAccount(username("falha"), email);
        ((SignUpFlowTest.RefusingMailer) mailer).refusing = true;
        AccountRow before = accounts.findById(active.id()).orElseThrow();

        HttpResponse<String> changed = changePassword(active.session(), PHRASE, NEW_PHRASE, "pt-BR");

        assertThat(changed.statusCode()).as(changed.body()).isEqualTo(200);
        secrets.add(json(changed).path("sessionToken").asString());
        assertThat(accounts.findById(active.id()).orElseThrow().sealVersion()).isEqualTo(before.sealVersion() + 1);
        assertThat(lines()).contains("account_settings.notice_failed").contains("server.unavailable")
                .contains(active.id().toString());
    }

    @Test
    void aWrongCurrentPasswordIsRefusedUnderItsFieldAndChangesNothing() throws Exception {
        String email = address("errada");
        Active active = activeAccount(username("errada"), email);
        AccountRow before = accounts.findById(active.id()).orElseThrow();
        int auditRows = audit.rows.size();
        String latest = latestMail(email).path("kind").asString();

        assertProblem(changePassword(active.session(), WRONG_PHRASE, NEW_PHRASE, "pt-BR"), 400,
                "request.current_password_wrong");
        assertProblem(changePassword(active.session(), null, NEW_PHRASE, "pt-BR"), 400, "request.current_password_wrong");
        assertProblem(changePassword(active.session(), "x".repeat(513), NEW_PHRASE, "pt-BR"), 400,
                "request.current_password_wrong");

        assertThat(accounts.findById(active.id()).orElseThrow()).isEqualTo(before);
        assertThat(audit.rows).hasSize(auditRows);
        assertThat(latestMail(email).path("kind").asString()).isEqualTo(latest);
        assertThat(call("GET", AccountController.ACCOUNT, active.session(), null).statusCode()).isEqualTo(200);
    }

    @Test
    void aWeakNewPasswordIsRefusedUnderItsFieldBeforeTheCurrentOneIsChecked() throws Exception {
        Active active = activeAccount(username("fraca"), address("fraca"));
        AccountRow before = accounts.findById(active.id()).orElseThrow();

        HttpResponse<String> tooShort = changePassword(active.session(), WRONG_PHRASE, "aaaa bbbb c", "pt-BR");
        assertProblem(tooShort, 400, "request.password_too_short");
        assertThat(json(tooShort).path("params").path("min").asInt()).isEqualTo(12);
        assertProblem(changePassword(active.session(), PHRASE, BREACHED, "pt-BR"), 400,
                "request.password_breached");
        assertProblem(changePassword(active.session(), PHRASE, "x".repeat(129), "pt-BR"), 400,
                "request.password_too_long");
        assertProblem(changePassword(active.session(), PHRASE, null, "pt-BR"), 400, "request.password_too_short");

        assertThat(accounts.findById(active.id()).orElseThrow()).isEqualTo(before);
    }

    @Test
    void aGoogleOnlyAccountIsReadAsGoogleAndHasNoPasswordToChange() throws Exception {
        String sub = "google-" + UUID.randomUUID();
        secrets.add(sub);
        String session = googleAccount(sub, address("goog"), username("goog"));

        JsonNode read = json(call("GET", AccountController.ACCOUNT, session, null));
        assertThat(read.path("hasPassword").asBoolean()).isFalse();
        assertThat(read.path("hasGoogle").asBoolean()).isTrue();

        assertProblem(changePassword(session, PHRASE, NEW_PHRASE, "pt-BR"), 400, "request.password_not_set");
    }

    @Test
    void aChangeOfTheAccountBetweenTheSessionCheckAndTheWriteIsRefusedAndChangesNothing() throws Exception {
        Active active = activeAccount(username("corrida"), address("corrida"));
        AccountRow before = accounts.findById(active.id()).orElseThrow();
        int auditRows = audit.rows.size();
        // The session check reads the account first; another change raises its seal version right after that read.
        accounts.afterNextFindById = () -> reseal(active.id(), before.sealVersion() + 1);

        HttpResponse<String> changed = changePassword(active.session(), PHRASE, NEW_PHRASE, "pt-BR");

        assertProblem(changed, 401, "session.renewal_required");
        assertThat(accounts.afterNextFindById).isNull();
        AccountRow after = accounts.findById(active.id()).orElseThrow();
        assertThat(after.passwordHash()).isEqualTo(before.passwordHash());
        assertThat(audit.rows).hasSize(auditRows);
        assertThat(lines()).contains("account_changed");
    }

    @Test
    void aGoogleSignInCarriesTheStoredPreferencesWhetherTheAddressStaysOrChanges() throws Exception {
        String sub = "google-" + UUID.randomUUID();
        secrets.add(sub);
        String email = address("gpref");
        String session = googleAccount(sub, email, username("gpref"));
        assertThat(call("PATCH", AccountController.PREFERENCES, session, Map.of("theme", "light", "language", "en"))
                .statusCode()).isEqualTo(204);

        JsonNode same = googleSignIn(sub, email);
        assertThat(same.path("theme").asString()).isEqualTo("light");
        assertThat(same.path("language").asString()).isEqualTo("en");

        JsonNode moved = googleSignIn(sub, address("gpref-novo"));
        assertThat(moved.path("theme").asString()).isEqualTo("light");
        assertThat(moved.path("language").asString()).isEqualTo("en");
    }

    @Test
    void aGoogleSignInThatLinksAPasswordAccountCarriesItsStoredPreferences() throws Exception {
        String email = "gelo-" + UUID.randomUUID().toString().substring(0, 8) + "@gmail.com";
        credentials.add(email);
        Active active = activeAccount(username("gelo"), email);
        assertThat(call("PATCH", AccountController.PREFERENCES, active.session(), Map.of("theme", "dark", "language", "en"))
                .statusCode()).isEqualTo(204);
        String sub = "google-" + UUID.randomUUID();
        secrets.add(sub);

        JsonNode linked = googleSignIn(sub, email);

        assertThat(accounts.findById(active.id()).orElseThrow().googleIdFingerprint()).isNotNull();
        assertThat(linked.path("theme").asString()).isEqualTo("dark");
        assertThat(linked.path("language").asString()).isEqualTo("en");
    }

    @Test
    void aPasswordChangeWithoutALanguageMailsTheNoticeInPortuguese() throws Exception {
        String email = address("semlingua");
        Active active = activeAccount(username("semlingua"), email);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("currentPassword", PHRASE);
        body.put("newPassword", NEW_PHRASE);

        HttpResponse<String> changed = call("POST", AccountController.PASSWORD, active.session(), body);

        assertThat(changed.statusCode()).as(changed.body()).isEqualTo(200);
        secrets.add(json(changed).path("sessionToken").asString());
        assertThat(latestMail(email).path("subject").asString()).isEqualTo("Sua senha do GMshield foi alterada");
    }

    @Test
    void aPasswordChangeWithABlankLanguageMailsTheNoticeInPortuguese() throws Exception {
        String email = address("branca");
        Active active = activeAccount(username("branca"), email);

        HttpResponse<String> changed = changePassword(active.session(), PHRASE, NEW_PHRASE, " ");

        assertThat(changed.statusCode()).as(changed.body()).isEqualTo(200);
        secrets.add(json(changed).path("sessionToken").asString());
        assertThat(latestMail(email).path("subject").asString()).isEqualTo("Sua senha do GMshield foi alterada");
    }

    // --- helpers ---

    /** Another seal version, sealed the way accounts would seal it, as another change of the account would leave it. */
    private void reseal(UUID id, int sealVersion) {
        AccountRow row = accounts.findById(id).orElseThrow();
        HexFormat hex = HexFormat.of();
        accounts.put(row.withState(row.state(), row.confirmed(), sealVersion, vault.seal("account", id, row.tier(),
                row.state(), row.googleIdFingerprint() == null ? "" : hex.formatHex(row.googleIdFingerprint()),
                hex.formatHex(row.usernameFingerprint()), hex.formatHex(row.emailFingerprint()),
                Boolean.toString(row.confirmed()), Integer.toString(sealVersion), row.passwordHash())));
    }

    /** An active password account and the session its confirmation started. */
    private record Active(UUID id, String session) {
    }

    /** A confirmed password account with {@link #PHRASE}, as sign-up and its link make it. */
    private Active activeAccount(String username, String email) throws Exception {
        Map<String, Object> signUp = new LinkedHashMap<>();
        signUp.put("username", username);
        signUp.put("email", email);
        signUp.put("password", PHRASE);
        signUp.put("termsAccepted", true);
        signUp.put("language", "pt-BR");
        HttpResponse<String> answered = post(SignUpController.SIGN_UP, signUp);
        assertThat(answered.statusCode()).as(answered.body()).isEqualTo(202);
        secrets.add(json(answered).path("pending").asString());
        String link = latestMail(email).path("link").asString();
        assertThat(link).matches("/confirm\\?token=[A-Za-z0-9_-]{43}");
        String token = link.substring("/confirm?token=".length());
        secrets.add(token);
        Map<String, Object> confirm = new LinkedHashMap<>();
        confirm.put("token", token);
        confirm.put("password", PHRASE);
        HttpResponse<String> confirmed = post(SignUpController.CONFIRM, confirm);
        assertThat(confirmed.statusCode()).as(confirmed.body()).isEqualTo(200);
        String session = json(confirmed).path("sessionToken").asString();
        secrets.add(session);
        List<AccountRow> rows = accounts.findByEmailFingerprint(vault.fingerprint("account", "email",
                email.toLowerCase(Locale.ROOT))).stream().filter(row -> row.googleIdFingerprint() == null).toList();
        assertThat(rows).hasSize(1);
        return new Active(rows.getFirst().id(), session);
    }

    /** A Google account made through the stand-in, as a first sign-in makes it; answers its session. */
    private String googleAccount(String sub, String email, String username) throws Exception {
        JsonNode attempt = json(post(SignInController.START, null));
        String attemptToken = attempt.path("attemptToken").asString();
        secrets.add(attemptToken);
        Map<String, Object> callback = new LinkedHashMap<>();
        callback.put("attemptToken", attemptToken);
        callback.put("state", query(attempt.path("authorizationUrl").asString()).get("state"));
        callback.put("code", "stand-in." + sub + "." + email);
        assertThat(json(post(SignInController.CALLBACK, callback)).path("outcome").asString()).isEqualTo("username_required");
        Map<String, Object> complete = new LinkedHashMap<>();
        complete.put("attemptToken", attemptToken);
        complete.put("username", username);
        complete.put("termsAccepted", true);
        HttpResponse<String> created = post(SignInController.COMPLETE, complete);
        assertThat(created.statusCode()).as(created.body()).isEqualTo(200);
        String session = json(created).path("sessionToken").asString();
        secrets.add(session);
        return session;
    }

    /** A Google sign-in through the stand-in of an identity that reaches an account: its session grant. */
    private JsonNode googleSignIn(String sub, String email) throws Exception {
        JsonNode attempt = json(post(SignInController.START, null));
        String attemptToken = attempt.path("attemptToken").asString();
        secrets.add(attemptToken);
        Map<String, Object> callback = new LinkedHashMap<>();
        callback.put("attemptToken", attemptToken);
        callback.put("state", query(attempt.path("authorizationUrl").asString()).get("state"));
        callback.put("code", "stand-in." + sub + "." + email);
        HttpResponse<String> answered = post(SignInController.CALLBACK, callback);
        assertThat(answered.statusCode()).as(answered.body()).isEqualTo(200);
        assertThat(json(answered).path("outcome").asString()).isEqualTo("signed_in");
        JsonNode session = json(answered).path("session");
        secrets.add(session.path("sessionToken").asString());
        return session;
    }

    private List<String> audited(String action, UUID accountId) {
        return audit.rows.stream().filter(row -> row.action().equals(action) && accountId.equals(row.accountId()))
                .map(row -> row.details().replace(" ", "")).toList();
    }

    private String lines() {
        JsonLineLogFormatter formatter = new JsonLineLogFormatter();
        return String.join("", logged.list.stream().map(formatter::format).toList());
    }

    private String address(String prefix) {
        String email = prefix + "-" + UUID.randomUUID().toString().substring(0, 8) + "@example.test";
        credentials.add(email);
        return email;
    }

    private String username(String prefix) {
        String username = prefix + "_" + UUID.randomUUID().toString().substring(0, 8);
        credentials.add(username);
        return username;
    }

    private HttpResponse<String> signIn(String login, String password) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("login", login);
        body.put("password", password);
        return post(SignInController.PASSWORD, body);
    }

    private HttpResponse<String> changePassword(String session, String current, String newPassword, String language)
            throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("currentPassword", current);
        body.put("newPassword", newPassword);
        body.put("language", language);
        return call("POST", AccountController.PASSWORD, session, body);
    }

    private JsonNode latestMail(String email) throws Exception {
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                        + TestModeMailController.LATEST + "?to=" + URLEncoder.encode(email, StandardCharsets.UTF_8)))
                .header("Authorization", "Bearer " + SignInFlowTest.CREDENTIAL).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return json(response);
    }

    private static void assertProblem(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(json(response).path("code").asString()).isEqualTo(code);
    }

    /** A call with the frontend's credential and, when given, a session token; every answer is kept for the check. */
    private HttpResponse<String> call(String method, String path, String session, Map<String, Object> body)
            throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Authorization", "Bearer " + SignInFlowTest.CREDENTIAL);
        if (session != null) {
            request.header("X-Session-Token", session);
        }
        if (body == null) {
            request.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            request.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        }
        HttpResponse<String> response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        bodies.add(response.body());
        return response;
    }

    private HttpResponse<String> post(String path, Map<String, Object> body) throws Exception {
        return call("POST", path, null, body);
    }

    private static JsonNode json(HttpResponse<String> response) {
        return JSON.readTree(response.body());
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
