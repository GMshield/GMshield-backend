package io.github.gmshield.accounts.web;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.gmshield.accounts.data.AccountRow;
import io.github.gmshield.accounts.data.InMemoryAccountStore;
import io.github.gmshield.accounts.data.InMemorySessionStore;
import io.github.gmshield.accounts.data.InMemorySignUpPendingStore;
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
 * Sign-in with a password (Story 8.2 part A), as the frontend calls it in test mode: every row of the story's I/O
 * matrix but the closed switch ({@link SignUpClosedTest}), the pending of an unconfirmed account sent again, the blocked
 * Google account, and what the log and the bodies never hold.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "GMSHIELD_MODE=test")
@ActiveProfiles({"test-mode", "unit"})
@Import(SignUpFlowTest.Stores.class)
class PasswordSignInFlowTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** Low-entropy phrases of at least 12 characters, not on the breached list, so Gitleaks reads no secret. */
    private static final String PHRASE = "Aaaa bbbb ccc1";
    private static final String OTHER_PHRASE = "Aaaa bbbb ddd1";
    /** A password set before the composition rules (2026-12-11): no uppercase letter and no digit. */
    private static final String LEGACY_PHRASE = "aaaa bbbb cccc";

    @Value("${local.server.port}")
    private int port;

    @Autowired
    private InMemoryAccountStore accounts;

    @Autowired
    private InMemorySessionStore sessions;

    @Autowired
    private InMemorySignUpPendingStore pendings;

    @Autowired
    private InMemoryAuditStore audit;

    @Autowired
    private Vault vault;

    private final HttpClient client = HttpClient.newHttpClient();
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
    private final Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
    /** What must never reach any answer, the log or an audit entry: passwords, logins and addresses. */
    private final List<String> credentials = new ArrayList<>(List.of(PHRASE, OTHER_PHRASE, LEGACY_PHRASE));
    /** What must never reach the log or an audit entry, though its own answer carries it: tokens and pendings. */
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
        root.detachAppender(logged);
        logged.stop();
        JsonLineLogFormatter formatter = new JsonLineLogFormatter();
        String lines = String.join("", logged.list.stream().map(formatter::format).toList());
        for (String credential : credentials) {
            assertThat(String.join("", bodies)).as("the answers").doesNotContainIgnoringCase(credential);
        }
        List<String> hidden = new ArrayList<>(credentials);
        hidden.addAll(secrets);
        for (String secret : hidden) {
            assertThat(lines).as("the log").doesNotContainIgnoringCase(secret);
            for (AuditRow row : audit.rows) {
                assertThat(row.details()).doesNotContainIgnoringCase(secret);
            }
        }
        assertThat(lines).as("the log").doesNotContain("@example.test");
    }

    @Test
    void anActiveAccountSignsInWithItsUsernameWhateverItsCase() throws Exception {
        String username = username("Ativa");
        String email = address("ativa");
        UUID id = activeAccount(username, email);
        int sessionsBefore = sessions.values.size();

        for (String login : new String[] {username, username.toLowerCase(Locale.ROOT), username.toUpperCase(Locale.ROOT)}) {
            HttpResponse<String> answer = signIn(login, PHRASE);

            assertThat(answer.statusCode()).as(answer.body()).isEqualTo(200);
            JsonNode body = json(answer);
            assertThat(body.path("outcome").asString()).isEqualTo("signed_in");
            assertThat(body.has("pending")).isFalse();
            // The Epic 1 session: 7 days in all, renewed after 15 minutes.
            assertThat(body.path("session").path("expiresInSeconds").asLong()).isEqualTo(604800);
            assertThat(body.path("session").path("renewAfterSeconds").asLong()).isEqualTo(900);
            String session = body.path("session").path("sessionToken").asString();
            secrets.add(session);
            assertThat(me(session).path("id").asString()).isEqualTo(id.toString());
        }
        assertThat(sessions.values.size()).isGreaterThan(sessionsBefore);
    }

    @Test
    void anActiveAccountSignsInWithItsAddressInCapitalsAndSpaces() throws Exception {
        String email = address("caps");
        UUID id = activeAccount(username("caps"), email);

        HttpResponse<String> answer = signIn("  " + email.toUpperCase(Locale.ROOT) + " ", PHRASE);

        assertThat(answer.statusCode()).as(answer.body()).isEqualTo(200);
        String session = json(answer).path("session").path("sessionToken").asString();
        secrets.add(session);
        assertThat(me(session).path("id").asString()).isEqualTo(id.toString());
    }

    @Test
    void everyWrongCaseGetsTheSameAnswer() throws Exception {
        String username = username("errada");
        String email = address("errada");
        activeAccount(username, email);
        String googleUsername = username("goog");
        String googleEmail = address("goog");
        String sub = "google-" + UUID.randomUUID();
        secrets.add(sub);
        googleAccount(sub, googleEmail, googleUsername);
        String deletingUsername = username("saindo");
        UUID deleting = activeAccount(deletingUsername, address("saindo"));
        setState(deleting, "deleting");
        String unconfirmedUsername = username("pendente");
        String unconfirmedEmail = address("pendente");
        assertThat(signUp(unconfirmedUsername, unconfirmedEmail).statusCode()).isEqualTo(202);
        secrets.add(token(latestMail(unconfirmedEmail)));
        String blockedUsername = username("bloq");
        setState(activeAccount(blockedUsername, address("bloq")), "blocked");
        int sessionsBefore = sessions.values.size();
        int pendingsBefore = pendings.values.size();

        List<String> answers = new ArrayList<>();
        for (String[] attempt : new String[][] {
                {username, OTHER_PHRASE}, {email, OTHER_PHRASE}, {username, ""}, {username, null},
                {username("ninguem"), PHRASE}, {address("ninguem"), PHRASE}, {"", PHRASE}, {null, PHRASE},
                {googleUsername, PHRASE}, {googleEmail, PHRASE},
                {deletingUsername, PHRASE},
                {unconfirmedUsername, OTHER_PHRASE}, {unconfirmedEmail, OTHER_PHRASE}, {blockedUsername, OTHER_PHRASE},
                {username, "x".repeat(4 * 128 + 1)}}) {
            HttpResponse<String> answer = signIn(attempt[0], attempt[1]);
            assertProblem(answer, 400, "request.credentials_wrong");
            assertThat(json(answer).path("params").isEmpty()).isTrue();
            // The same body but the trace id, which every answer has its own of.
            answers.add(answer.body().replaceAll("\"traceId\":\"[0-9a-f]{32}\"", ""));
        }

        assertThat(answers).as("one answer for every wrong case").containsOnly(answers.getFirst());
        assertThat(sessions.values).hasSize(sessionsBefore);
        assertThat(pendings.values).hasSize(pendingsBefore);
    }

    @Test
    void aPasswordSetBeforeTheCompositionRulesStillSignsIn() throws Exception {
        String email = address("antiga");
        UUID id = activeAccount(username("antiga"), email);
        AccountRow row = accounts.findById(id).orElseThrow();
        String legacyHash = vault.hashPassword(LEGACY_PHRASE);
        HexFormat hex = HexFormat.of();
        accounts.put(row.withPassword(legacyHash, row.state(), row.confirmed(), row.sealVersion(), vault.seal("account",
                id, row.tier(), row.state(), "", hex.formatHex(row.usernameFingerprint()),
                hex.formatHex(row.emailFingerprint()), Boolean.toString(row.confirmed()),
                Integer.toString(row.sealVersion()), legacyHash)));

        HttpResponse<String> answer = signIn(email, LEGACY_PHRASE);

        assertThat(answer.statusCode()).as(answer.body()).isEqualTo(200);
        assertThat(json(answer).path("outcome").asString()).isEqualTo("signed_in");
        String session = json(answer).path("session").path("sessionToken").asString();
        secrets.add(session);
        assertThat(me(session).path("id").asString()).isEqualTo(id.toString());
    }

    @Test
    void aPasswordTypedInAnotherUnicodeFormSignsInAsTheSamePassword() throws Exception {
        String composed = "Caf\u00e9 aaaa bbb1";
        String decomposed = "Cafe\u0301 aaaa bbb1";
        credentials.addAll(List.of(composed, decomposed));
        String username = username("nfc");
        String email = address("nfc");
        assertThat(signUp(username, email, composed).statusCode()).isEqualTo(202);
        String token = token(latestMail(email));
        secrets.add(token);
        HttpResponse<String> confirmed = confirm(token, composed);
        assertThat(confirmed.statusCode()).as(confirmed.body()).isEqualTo(200);
        secrets.add(json(confirmed).path("sessionToken").asString());

        HttpResponse<String> answer = signIn(username, decomposed);

        assertThat(answer.statusCode()).as(answer.body()).isEqualTo(200);
        assertThat(json(answer).path("outcome").asString()).isEqualTo("signed_in");
        secrets.add(json(answer).path("session").path("sessionToken").asString());
    }

    @Test
    void anUnconfirmedAccountWithTheRightPasswordGetsAPendingThatSendsTheLinkAgain() throws Exception {
        String username = username("pendente");
        String email = address("pendente");
        assertThat(signUp(username, email).statusCode()).isEqualTo(202);
        AccountRow row = onlyPasswordAccountOf(email);
        secrets.add(token(latestMail(email)));
        int sessionsBefore = sessions.values.size();

        HttpResponse<String> answer = signIn(email.toUpperCase(Locale.ROOT), PHRASE);

        assertThat(answer.statusCode()).as(answer.body()).isEqualTo(200);
        JsonNode body = json(answer);
        assertThat(body.size()).isEqualTo(2);
        assertThat(body.path("outcome").asString()).isEqualTo("unconfirmed");
        assertThat(body.has("session")).isFalse();
        String pending = body.path("pending").asString();
        assertThat(pending).matches("[A-Za-z0-9_-]{43}");
        String key = InMemorySignUpPendingStore.key(vault.tokenHash("sign-up-pending", pending));
        assertThat(pendings.values.get(key)).isEqualTo("{\"accountId\":\"" + row.id() + "\",\"sealVersion\":1}");
        assertThat(sessions.values).hasSize(sessionsBefore);
        assertThat(accounts.findById(row.id()).orElseThrow()).isEqualTo(row);

        // The pending works with "Enviar de novo": a fresh link that confirms the account.
        Map<String, Object> resend = new LinkedHashMap<>();
        resend.put("pending", pending);
        resend.put("language", "en");
        HttpResponse<String> resent = post(SignUpController.RESEND, resend);
        assertThat(resent.statusCode()).as(resent.body()).isEqualTo(202);
        JsonNode mail = latestMail(email);
        assertThat(mail.path("kind").asString()).isEqualTo("confirmation");
        assertThat(mail.path("subject").asString()).isEqualTo("Confirm your address on GMshield");
        String fresh = token(mail);
        secrets.add(fresh);
        HttpResponse<String> confirmed = confirm(fresh);
        assertThat(confirmed.statusCode()).as(confirmed.body()).isEqualTo(200);
        secrets.add(json(confirmed).path("sessionToken").asString());

        // Now active, the same sign-in starts a session.
        HttpResponse<String> signedIn = signIn(username, PHRASE);
        assertThat(json(signedIn).path("outcome").asString()).isEqualTo("signed_in");
        secrets.add(json(signedIn).path("session").path("sessionToken").asString());
        // Its pending names the sign-in's answer only: the token never reached the log (checked after each test).
        secrets.add(pending);
    }

    @Test
    void anUnconfirmedAccountWithAWrongPasswordGetsTheSameAnswerAsAnyOther() throws Exception {
        String username = username("pendwrong");
        String email = address("pendwrong");
        assertThat(signUp(username, email).statusCode()).isEqualTo(202);
        secrets.add(token(latestMail(email)));
        int pendingsBefore = pendings.values.size();

        assertProblem(signIn(username, OTHER_PHRASE), 400, "request.credentials_wrong");
        assertProblem(signIn(email, OTHER_PHRASE), 400, "request.credentials_wrong");
        assertThat(pendings.values).hasSize(pendingsBefore);
    }

    @Test
    void aBlockedAccountIsToldSoOnlyAfterTheRightPassword() throws Exception {
        String username = username("bloq");
        String email = address("bloq");
        UUID id = activeAccount(username, email);
        AccountRow blocked = setState(id, "blocked");
        int sessionsBefore = sessions.values.size();

        HttpResponse<String> refused = signIn(email, PHRASE);
        assertProblem(refused, 403, "request.account_blocked");
        assertThat(refused.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        assertProblem(signIn(username, OTHER_PHRASE), 400, "request.credentials_wrong");

        assertThat(sessions.values).hasSize(sessionsBefore);
        assertThat(accounts.findById(id).orElseThrow()).isEqualTo(blocked);
    }

    @Test
    void aLanguageThatIsNotOfferedIsRefused() throws Exception {
        String username = username("lang");
        activeAccount(username, address("lang"));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("login", username);
        body.put("password", PHRASE);
        body.put("language", "fr");

        assertThat(post(SignInController.PASSWORD, body).statusCode()).isEqualTo(400);
        body.put("language", "en");
        HttpResponse<String> answer = post(SignInController.PASSWORD, body);
        assertThat(answer.statusCode()).as(answer.body()).isEqualTo(200);
        secrets.add(json(answer).path("session").path("sessionToken").asString());
    }

    // --- helpers ---

    /** A confirmed password account with {@link #PHRASE}, as sign-up and its link make it. */
    private UUID activeAccount(String username, String email) throws Exception {
        assertThat(signUp(username, email).statusCode()).isEqualTo(202);
        String token = token(latestMail(email));
        secrets.add(token);
        HttpResponse<String> confirmed = confirm(token);
        assertThat(confirmed.statusCode()).as(confirmed.body()).isEqualTo(200);
        secrets.add(json(confirmed).path("sessionToken").asString());
        return onlyPasswordAccountOf(email).id();
    }

    /** Another state, sealed the way accounts would seal it (a password account's seal appends its hash). */
    private AccountRow setState(UUID id, String state) {
        AccountRow row = accounts.findById(id).orElseThrow();
        HexFormat hex = HexFormat.of();
        AccountRow changed = row.withState(state, row.confirmed(), row.sealVersion(), vault.seal("account", id,
                row.tier(), state, "", hex.formatHex(row.usernameFingerprint()), hex.formatHex(row.emailFingerprint()),
                Boolean.toString(row.confirmed()), Integer.toString(row.sealVersion()), row.passwordHash()));
        accounts.put(changed);
        return changed;
    }

    /** A Google account made through the stand-in, as a first sign-in makes it. */
    private void googleAccount(String sub, String email, String username) throws Exception {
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
        secrets.add(json(created).path("sessionToken").asString());
    }

    private AccountRow onlyPasswordAccountOf(String email) {
        List<AccountRow> rows = accounts.findByEmailFingerprint(
                vault.fingerprint("account", "email", email.toLowerCase(Locale.ROOT))).stream()
                .filter(row -> row.googleIdFingerprint() == null).toList();
        assertThat(rows).hasSize(1);
        return rows.getFirst();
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

    private HttpResponse<String> signUp(String username, String email) throws Exception {
        return signUp(username, email, PHRASE);
    }

    private HttpResponse<String> signUp(String username, String email, String phrase) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("username", username);
        body.put("email", email);
        body.put("password", phrase);
        body.put("termsAccepted", true);
        body.put("language", "pt-BR");
        HttpResponse<String> answer = post(SignUpController.SIGN_UP, body);
        if (json(answer).has("pending")) {
            secrets.add(json(answer).path("pending").asString());
        }
        return answer;
    }

    private HttpResponse<String> signIn(String login, String password) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("login", login);
        body.put("password", password);
        HttpResponse<String> response = post(SignInController.PASSWORD, body);
        assertThat(response.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        return response;
    }

    private HttpResponse<String> confirm(String token) throws Exception {
        return confirm(token, PHRASE);
    }

    private HttpResponse<String> confirm(String token, String phrase) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("token", token);
        body.put("password", phrase);
        return post(SignUpController.CONFIRM, body);
    }

    private JsonNode latestMail(String email) throws Exception {
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                        + TestModeMailController.LATEST + "?to=" + URLEncoder.encode(email, StandardCharsets.UTF_8)))
                .header("Authorization", "Bearer " + SignInFlowTest.CREDENTIAL).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return json(response);
    }

    private static String token(JsonNode mail) {
        String link = mail.path("link").asString();
        assertThat(link).matches("/confirm\\?token=[A-Za-z0-9_-]{43}");
        return link.substring("/confirm?token=".length());
    }

    private JsonNode me(String session) throws Exception {
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                        + SessionController.ME)).header("Authorization", "Bearer " + SignInFlowTest.CREDENTIAL)
                .header("X-Session-Token", session).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return json(response);
    }

    private static void assertProblem(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(json(response).path("code").asString()).isEqualTo(code);
    }

    /** A POST with the frontend's credential; every answer is kept for the check that no credential is in one. */
    private HttpResponse<String> post(String path, Map<String, Object> body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Authorization", "Bearer " + SignInFlowTest.CREDENTIAL);
        if (body == null) {
            request.POST(HttpRequest.BodyPublishers.noBody());
        } else {
            request.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        }
        HttpResponse<String> response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        bodies.add(response.body());
        return response;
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
