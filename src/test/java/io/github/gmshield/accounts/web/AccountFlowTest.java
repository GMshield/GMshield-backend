package io.github.gmshield.accounts.web;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.gmshield.accounts.data.AccountRow;
import io.github.gmshield.accounts.data.InMemoryAccountStore;
import io.github.gmshield.accounts.data.InMemoryEmailChangeStore;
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
import java.time.Duration;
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
 * The Account page (Story 8.4 parts A and B), as the frontend calls it in test mode: every row of the stories' I/O matrices, and
 * what the log, the audit entries and the answers never hold (the account read answers the username and the address by
 * design, so only passwords are checked there).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "GMSHIELD_MODE=test")
@ActiveProfiles({"test-mode", "unit"})
@Import(SignUpFlowTest.Stores.class)
class AccountFlowTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** Low-entropy phrases of at least 12 characters, not on the breached list, so Gitleaks reads no secret. */
    private static final String PHRASE = "Aaaa bbbb ccc1";
    private static final String NEW_PHRASE = "Aaaa bbbb ggg1";
    private static final String WRONG_PHRASE = "Aaaa bbbb hhh1";
    /** A password set before the composition rules (2026-12-11): no uppercase letter and no digit. */
    private static final String LEGACY_PHRASE = "aaaa bbbb cccc";
    /** On the list of passwords known from breaches. */
    private static final String BREACHED = "G00dpa$$w0rd";
    /** The address whose mails the test mailer refuses while it is refusing (see {@link SignUpFlowTest}). */
    private static final String UNDELIVERABLE = "@refused.example.test";

    @Value("${local.server.port}")
    private int port;

    @Autowired
    private InMemoryAccountStore accounts;

    @Autowired
    private InMemoryAuditStore audit;

    @Autowired
    private MailTransport transport;

    @Autowired
    private Vault vault;

    @Autowired
    private InMemoryEmailChangeStore emailChanges;

    @Autowired
    private SignInFlowTest.MovableClock clock;

    private final HttpClient client = HttpClient.newHttpClient();
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
    private final Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
    /** What must never reach the log or an audit entry: usernames and addresses (the account read answers them). */
    private final List<String> credentials = new ArrayList<>();
    /** What must never reach the log, an audit entry or any answer: passwords. */
    private final List<String> passwords = new ArrayList<>(List.of(PHRASE, NEW_PHRASE, WRONG_PHRASE, LEGACY_PHRASE));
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
        ((SignUpFlowTest.RefusingTransport) transport).refusing = true;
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
        assertProblem(call("POST", AccountController.TERMS, null, terms("2026-12-11", true)), 401, "session.required");
        assertProblem(call("POST", AccountController.PASSWORD, null,
                Map.of("currentPassword", PHRASE, "newPassword", NEW_PHRASE)), 401, "session.required");
        assertProblem(call("GET", AccountController.ACCOUNT, "A".repeat(43), null), 401, "session.required");
    }

    @Test
    void theTermsAreAskedAgainAndAcceptingRecordsTheVersionAndTheTimeOnceAndAuditsIt() throws Exception {
        Active active = activeAccount(username("termos"), address("termos"));
        // The sign-up above named no version, as a frontend from before contract 1.87.0: the draft.
        AccountRow before = accounts.findById(active.id()).orElseThrow();
        assertThat(before.termsVersion()).isEqualTo(SignIn.DRAFT_TERMS_VERSION);
        assertThat(me(active.session()).path("termsAccepted").asBoolean(true)).isFalse();
        clock.advance(Duration.ofMinutes(2));

        HttpResponse<String> accepted = call("POST", AccountController.TERMS, active.session(), terms("2026-12-11", true));

        assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(204);
        assertThat(accepted.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        AccountRow after = accounts.findById(active.id()).orElseThrow();
        assertThat(after.termsVersion()).isEqualTo("2026-12-11");
        assertThat(after.termsAcceptedAt()).isEqualTo(clock.instant());
        assertThat(after.sealVersion()).isEqualTo(before.sealVersion());
        assertThat(after.seal()).isEqualTo(before.seal());
        assertThat(audited("account.terms_accepted", active.id())).containsExactly("{\"termsVersion\":\"2026-12-11\"}");
        assertThat(me(active.session()).path("termsAccepted").asBoolean()).isTrue();

        // Accepted again: the first time stays, and no second entry.
        clock.advance(Duration.ofMinutes(2));
        assertThat(call("POST", AccountController.TERMS, active.session(), terms("2026-12-11", true)).statusCode())
                .isEqualTo(204);
        assertThat(accounts.findById(active.id()).orElseThrow()).isEqualTo(after);
        assertThat(audited("account.terms_accepted", active.id())).hasSize(1);
    }

    @Test
    void anAcceptanceThatCannotBeAuditedIsNotRecordedAndATryAgainIs() throws Exception {
        Active active = activeAccount(username("auditoria"), address("auditoria"));
        AccountRow before = accounts.findById(active.id()).orElseThrow();
        audit.failing = true;
        try {
            assertProblem(call("POST", AccountController.TERMS, active.session(), terms("2026-12-11", true)), 500,
                    "server.unexpected");
        } finally {
            audit.failing = false;
        }
        assertThat(accounts.findById(active.id()).orElseThrow()).isEqualTo(before);
        assertThat(audited("account.terms_accepted", active.id())).isEmpty();

        assertThat(call("POST", AccountController.TERMS, active.session(), terms("2026-12-11", true)).statusCode())
                .isEqualTo(204);
        assertThat(accounts.findById(active.id()).orElseThrow().termsVersion()).isEqualTo("2026-12-11");
        assertThat(audited("account.terms_accepted", active.id())).hasSize(1);
    }

    @Test
    void untickedOrOutdatedTermsRecordNothing() throws Exception {
        Active active = activeAccount(username("recusa"), address("recusa"));
        AccountRow before = accounts.findById(active.id()).orElseThrow();

        assertProblem(call("POST", AccountController.TERMS, active.session(), terms("2026-12-11", false)), 400,
                "request.terms_required");
        assertProblem(call("POST", AccountController.TERMS, active.session(), Map.of("termsVersion", "2026-12-11")), 400,
                "request.terms_required");
        assertProblem(call("POST", AccountController.TERMS, active.session(), Map.of()), 400, "request.terms_required");
        for (String other : new String[] {SignIn.DRAFT_TERMS_VERSION, "2999-01-01", ""}) {
            assertProblem(call("POST", AccountController.TERMS, active.session(), terms(other, true)), 409,
                    "request.terms_outdated");
        }
        assertProblem(call("POST", AccountController.TERMS, active.session(), Map.of("termsAccepted", true)), 409,
                "request.terms_outdated");

        assertThat(accounts.findById(active.id()).orElseThrow()).isEqualTo(before);
        assertThat(audited("account.terms_accepted", active.id())).isEmpty();
    }

    private static Map<String, Object> terms(String version, boolean accepted) {
        return Map.of("termsVersion", version, "termsAccepted", accepted);
    }

    private JsonNode me(String session) throws Exception {
        return json(call("GET", SessionController.ME, session, null));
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
        neither.put("firstRun", null);

        for (Map<String, Object> body : List.<Map<String, Object>>of(Map.of("theme", "pink"), Map.of("language", "fr"),
                Map.of("language", "en", "theme", "pink"), Map.of(), neither, Map.of("theme", "Dark"),
                Map.of("firstRun", "x"), Map.of("firstRun", "Open"), Map.of("firstRun", ""),
                Map.of("firstRun", "skipped", "theme", "pink"))) {
            assertProblem(call("PATCH", AccountController.PREFERENCES, active.session(), body), 400,
                    "request.preference_invalid");
        }

        AccountRow row = accounts.findById(active.id()).orElseThrow();
        assertThat(row.language()).isNull();
        assertThat(row.theme()).isNull();
        assertThat(row.firstRun()).isEqualTo(AccountRow.FIRST_RUN_OPEN);
    }

    // --- Story 10.5: the first-run guidance

    @Test
    void aNewAccountOfEitherSignInHasItsFirstRunOpenAndNoLibraryAndASecondSignInKeepsIt() throws Exception {
        String username = username("novo");
        String email = address("novo");
        Active password = activeAccount(username, email);
        String google = googleAccount("first-" + UUID.randomUUID(), address("novog"), username("novog"));

        for (String session : List.of(password.session(), google)) {
            JsonNode me = me(session);
            assertThat(me.path("firstRun").asString()).isEqualTo("open");
            assertProblem(call("GET", "/api/v1/campaigns/current", session, null), 404, "request.not_found");
            JsonNode systems = json(call("GET", "/api/v1/systems", session, null));
            assertThat(systems.path("items")).isEmpty();
            assertThat(systems.path("total").asLong()).isZero();
        }
        // Signing in again changes nothing of it.
        JsonNode again = json(signIn(username, PHRASE)).path("session");
        secrets.add(again.path("sessionToken").asString());
        assertThat(me(again.path("sessionToken").asString()).path("firstRun").asString()).isEqualTo("open");
    }

    @Test
    void eachFirstRunStateIsStoredUnsealedUnauditedAndKeepsTheOtherPreferences() throws Exception {
        String username = username("guia");
        Active active = activeAccount(username, address("guia"));
        assertThat(call("PATCH", AccountController.PREFERENCES, active.session(), Map.of("theme", "dark")).statusCode())
                .isEqualTo(204);
        AccountRow before = accounts.findById(active.id()).orElseThrow();
        int auditRows = audit.rows.size();

        for (String state : List.of("skipped", "done", "open", "done")) {
            HttpResponse<String> stored = call("PATCH", AccountController.PREFERENCES, active.session(),
                    Map.of("firstRun", state));

            assertThat(stored.statusCode()).as(stored.body()).isEqualTo(204);
            assertThat(stored.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
            assertThat(me(active.session()).path("firstRun").asString()).isEqualTo(state);
            AccountRow after = accounts.findById(active.id()).orElseThrow();
            assertThat(after.firstRun()).isEqualTo(state);
            assertThat(after.theme()).isEqualTo("dark");
            assertThat(after.language()).isNull();
            assertThat(after.sealVersion()).isEqualTo(before.sealVersion());
            assertThat(after.seal()).isEqualTo(before.seal());
        }
        assertThat(audit.rows).hasSize(auditRows);
        // A finished guidance stays finished at the next sign-in.
        JsonNode again = json(signIn(username, PHRASE)).path("session");
        secrets.add(again.path("sessionToken").asString());
        assertThat(me(again.path("sessionToken").asString()).path("firstRun").asString()).isEqualTo("done");
        // A theme change keeps it.
        assertThat(call("PATCH", AccountController.PREFERENCES, active.session(), Map.of("theme", "light")).statusCode())
                .isEqualTo(204);
        assertThat(accounts.findById(active.id()).orElseThrow().firstRun()).isEqualTo("done");
    }

    @Test
    void anAccountFromBeforeTheGuidanceReadsAsDone() throws Exception {
        Active active = activeAccount(username("antigo"), address("antigo"));
        AccountRow row = accounts.findById(active.id()).orElseThrow();
        // As V72 stores every account that existed before it.
        accounts.put(row.withFirstRun(AccountRow.FIRST_RUN_DONE));

        assertThat(me(active.session()).path("firstRun").asString()).isEqualTo("done");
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
    void aNoticeThatFailsIsLoggedByItsKindAndTheChangeStands() throws Exception {
        String email = "falha-" + UUID.randomUUID().toString().substring(0, 8) + UNDELIVERABLE;
        credentials.add(email);
        ((SignUpFlowTest.RefusingTransport) transport).refusing = false;
        Active active = activeAccount(username("falha"), email);
        ((SignUpFlowTest.RefusingTransport) transport).refusing = true;
        AccountRow before = accounts.findById(active.id()).orElseThrow();

        HttpResponse<String> changed = changePassword(active.session(), PHRASE, NEW_PHRASE, "pt-BR");

        assertThat(changed.statusCode()).as(changed.body()).isEqualTo(200);
        secrets.add(json(changed).path("sessionToken").asString());
        assertThat(accounts.findById(active.id()).orElseThrow().sealVersion()).isEqualTo(before.sealVersion() + 1);
        assertMailFailed("password_changed");
    }

    @Test
    void aCurrentPasswordSetBeforeTheCompositionRulesIsAccepted() throws Exception {
        Active active = activeAccount(username("antiga"), address("antiga"));
        AccountRow row = accounts.findById(active.id()).orElseThrow();
        String legacyHash = vault.hashPassword(LEGACY_PHRASE);
        HexFormat hex = HexFormat.of();
        accounts.put(row.withPassword(legacyHash, row.state(), row.confirmed(), row.sealVersion(), vault.seal("account",
                active.id(), row.tier(), row.state(), "", hex.formatHex(row.usernameFingerprint()),
                hex.formatHex(row.emailFingerprint()), Boolean.toString(row.confirmed()),
                Integer.toString(row.sealVersion()), legacyHash)));

        HttpResponse<String> changed = changePassword(active.session(), LEGACY_PHRASE, NEW_PHRASE, "pt-BR");

        assertThat(changed.statusCode()).as(changed.body()).isEqualTo(200);
        secrets.add(json(changed).path("sessionToken").asString());
        assertThat(accounts.findById(active.id()).orElseThrow().sealVersion()).isEqualTo(row.sealVersion() + 1);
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
        HttpResponse<String> tooSimple = changePassword(active.session(), PHRASE, "DragaoVerde42x", "pt-BR");
        assertProblem(tooSimple, 400, "request.password_too_simple");
        assertThat(json(tooSimple).path("params").toString()).isEqualTo("{\"missing\":[\"special\"]}");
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

    // --- Story 8.4 part B: the email change ---

    @Test
    void aFreeAddressGetsALinkTheChangeWaitsForItAndAnotherBrowserConfirmsIt() throws Exception {
        String username = username("muda");
        String email = address("muda");
        Active active = activeAccount(username, email);
        // Browser B: another session of the same account.
        String other = json(signIn(username, PHRASE)).path("session").path("sessionToken").asString();
        secrets.add(other);
        String newEmail = address("muda-novo");
        AccountRow before = accounts.findById(active.id()).orElseThrow();

        HttpResponse<String> requested = requestEmailChange(active.session(), "  " + newEmail + " ", PHRASE, "en");

        assertThat(requested.statusCode()).as(requested.body()).isEqualTo(202);
        assertThat(requested.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        assertThat(requested.body()).isEmpty();
        // Nothing changes before the link is confirmed.
        assertThat(accounts.findById(active.id()).orElseThrow()).isEqualTo(before);
        JsonNode mail = latestMail(newEmail);
        assertThat(mail.path("kind").asString()).isEqualTo("email_change");
        assertThat(mail.path("subject").asString()).isEqualTo("Confirm your new email address on GMshield");
        assertThat(mail.path("text").asString()).contains(username).contains("24 hours");
        String link = mail.path("link").asString();
        assertThat(link).matches("/confirm-email\\?token=[A-Za-z0-9_-]{43}");
        String token = link.substring("/confirm-email?token=".length());
        secrets.add(token);
        String key = InMemoryEmailChangeStore.key(vault.tokenHash("email-change", token));
        assertThat(emailChanges.timesToLive.get(key)).isEqualTo(Duration.ofHours(24));
        assertThat(emailChanges.values.get(key)).contains(active.id().toString())
                .doesNotContainIgnoringCase(newEmail).doesNotContain(token);
        assertThat(lines()).contains("email_change.requested").contains("link_sent");

        // Checking changes nothing, and the link still works after it (a mail scanner opens links).
        HttpResponse<String> checked = call("POST", AccountController.EMAIL_CHECK, null, Map.of("token", token));
        assertThat(checked.statusCode()).as(checked.body()).isEqualTo(204);
        assertThat(checked.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        assertThat(accounts.findById(active.id()).orElseThrow()).isEqualTo(before);

        // Another browser, signed out, confirms it.
        HttpResponse<String> confirmed = confirmEmailChange(token, "en");

        assertThat(confirmed.statusCode()).as(confirmed.body()).isEqualTo(204);
        assertThat(confirmed.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        AccountRow after = accounts.findById(active.id()).orElseThrow();
        assertThat(after.sealVersion()).isEqualTo(before.sealVersion() + 1);
        assertThat(after.emailFingerprint()).isEqualTo(vault.fingerprint("account", "email",
                newEmail.toLowerCase(Locale.ROOT))).isNotEqualTo(before.emailFingerprint());
        assertThat(after.email()).isNotEqualTo(before.email());
        assertThat(after.passwordHash()).isEqualTo(before.passwordHash());
        assertThat(after.state()).isEqualTo("active");
        assertThat(audited("account.email_changed", active.id()))
                .containsExactly("{\"sealVersion\":" + after.sealVersion() + "}");
        assertThat(lines()).contains("email_change.confirmed").contains("account.email_changed");
        JsonNode notice = latestMail(email);
        assertThat(notice.path("kind").asString()).isEqualTo("email_changed");
        assertThat(notice.path("subject").asString()).isEqualTo("The email address of your GMshield account was changed");
        assertThat(notice.path("text").asString()).contains(username).doesNotContain(newEmail);
        assertThat(notice.path("link").isNull()).isTrue();
        // The account reads the new address; the sessions were not ended: each renews under the new seal version.
        for (String session : new String[] {active.session(), other}) {
            assertProblem(call("GET", AccountController.ACCOUNT, session, null), 401, "session.renewal_required");
            HttpResponse<String> renewed = call("POST", SessionController.RENEWAL, session, null);
            assertThat(renewed.statusCode()).as(renewed.body()).isEqualTo(200);
            String next = json(renewed).path("sessionToken").asString();
            secrets.add(next);
            assertThat(json(call("GET", AccountController.ACCOUNT, next, null)).path("email").asString())
                    .isEqualTo(newEmail);
        }
        // The new address signs in, the old one is refused.
        HttpResponse<String> signedIn = signIn(newEmail.toUpperCase(Locale.ROOT), PHRASE);
        assertThat(signedIn.statusCode()).as(signedIn.body()).isEqualTo(200);
        secrets.add(json(signedIn).path("session").path("sessionToken").asString());
        assertProblem(signIn(email, PHRASE), 400, "request.credentials_wrong");
        // The link works once.
        assertProblem(call("POST", AccountController.EMAIL_CHECK, null, Map.of("token", token)), 400,
                "request.email_change_invalid");
        assertProblem(confirmEmailChange(token, "en"), 400, "request.email_change_invalid");
        assertThat(accounts.findById(active.id()).orElseThrow().sealVersion()).isEqualTo(after.sealVersion());
    }

    @Test
    void anAddressAnotherAccountHoldsGetsATakenMailWithNoLinkAndTheSameAnswer() throws Exception {
        Active active = activeAccount(username("dono"), address("dono"));
        String held = address("ocupado");
        activeAccount(username("ocupado"), held);
        String sub = "google-" + UUID.randomUUID();
        secrets.add(sub);
        String googleHeld = address("ocupado-g");
        googleAccount(sub, googleHeld, username("ocupado-g"));
        AccountRow before = accounts.findById(active.id()).orElseThrow();
        int links = emailChanges.values.size();

        HttpResponse<String> toPassword = requestEmailChange(active.session(), held.toUpperCase(Locale.ROOT), PHRASE,
                "pt-BR");
        HttpResponse<String> toGoogle = requestEmailChange(active.session(), googleHeld, PHRASE, "pt-BR");

        for (HttpResponse<String> answered : List.of(toPassword, toGoogle)) {
            assertThat(answered.statusCode()).as(answered.body()).isEqualTo(202);
            assertThat(answered.body()).isEmpty();
        }
        JsonNode taken = latestMail(held);
        assertThat(taken.path("kind").asString()).isEqualTo("email_change_taken");
        assertThat(taken.path("subject").asString()).isEqualTo("Pedido de troca de e-mail no GMshield");
        assertThat(taken.path("text").asString()).contains("Nada mudou").doesNotContain("criar");
        assertThat(taken.path("link").isNull()).isTrue();
        JsonNode googleTaken = latestMail(googleHeld);
        assertThat(googleTaken.path("kind").asString()).isEqualTo("email_change_taken");
        assertThat(googleTaken.path("link").isNull()).isTrue();
        assertThat(emailChanges.values).hasSize(links);
        assertThat(accounts.findById(active.id()).orElseThrow()).isEqualTo(before);
        assertThat(lines()).contains("address_held");
    }

    @Test
    void theSameAddressInAnotherCaseIsRefusedAndNothingIsSent() throws Exception {
        String email = address("igual");
        Active active = activeAccount(username("igual"), email);
        String latest = latestMail(email).path("kind").asString();

        assertProblem(requestEmailChange(active.session(), email.toUpperCase(Locale.ROOT), PHRASE, "pt-BR"), 400,
                "request.email_unchanged");

        assertThat(latestMail(email).path("kind").asString()).isEqualTo(latest);
    }

    @Test
    void aWrongCurrentPasswordIsRefusedAndNothingIsSent() throws Exception {
        Active active = activeAccount(username("senha"), address("senha"));
        String newEmail = address("senha-novo");
        int links = emailChanges.values.size();

        assertProblem(requestEmailChange(active.session(), newEmail, WRONG_PHRASE, "pt-BR"), 400,
                "request.current_password_wrong");
        assertProblem(requestEmailChange(active.session(), newEmail, null, "pt-BR"), 400,
                "request.current_password_wrong");
        assertProblem(requestEmailChange(active.session(), newEmail, "x".repeat(513), "pt-BR"), 400,
                "request.current_password_wrong");

        assertThat(mailCount(newEmail)).isEqualTo(404);
        assertThat(emailChanges.values).hasSize(links);
    }

    @Test
    void aBadAddressIsRefusedUnderItsField() throws Exception {
        Active active = activeAccount(username("ruim-mail"), address("ruim-mail"));

        for (String bad : new String[] {"a@b", "", "  ", "sem-arroba.example.test", "x".repeat(250) + "@e.test"}) {
            assertProblem(requestEmailChange(active.session(), bad, PHRASE, "pt-BR"), 400, "request.email_invalid");
        }
        assertProblem(requestEmailChange(active.session(), null, PHRASE, "pt-BR"), 400, "request.email_invalid");
        assertProblem(call("POST", AccountController.EMAIL, active.session(), Map.of()), 400, "request.email_invalid");
    }

    @Test
    void aGoogleLinkedAccountKeepsGooglesAddressBeforeAnyOtherCheck() throws Exception {
        String sub = "google-" + UUID.randomUUID();
        secrets.add(sub);
        String session = googleAccount(sub, address("gmail"), username("gmail"));

        assertProblem(requestEmailChange(session, "a@b", null, "fr"), 400, "request.email_managed_by_google");
        assertProblem(requestEmailChange(session, address("gmail-novo"), PHRASE, "pt-BR"), 400,
                "request.email_managed_by_google");
    }

    @Test
    void withoutASessionARequestIsRefusedAndALanguageNotOfferedIsInvalid() throws Exception {
        assertProblem(requestEmailChange(null, address("sem"), PHRASE, "pt-BR"), 401, "session.required");
        Active active = activeAccount(username("lng"), address("lng"));
        assertProblem(requestEmailChange(active.session(), address("lng-novo"), PHRASE, "fr"), 400, "request.invalid");
        assertProblem(confirmEmailChange("A".repeat(43), "fr"), 400, "request.invalid");
    }

    @Test
    void anAddressTakenBeforeTheConfirmationChangesNothing() throws Exception {
        Active active = activeAccount(username("corre"), address("corre"));
        String newEmail = address("corre-novo");
        assertThat(requestEmailChange(active.session(), newEmail, PHRASE, "pt-BR").statusCode()).isEqualTo(202);
        String token = linkToken(newEmail);
        // Someone signs up with the address and confirms it meanwhile.
        activeAccount(username("corre-outro"), newEmail);
        AccountRow before = accounts.findById(active.id()).orElseThrow();
        int auditRows = audit.rows.size();

        assertProblem(confirmEmailChange(token, "pt-BR"), 400, "request.email_change_invalid");

        assertThat(accounts.findById(active.id()).orElseThrow()).isEqualTo(before);
        assertThat(audit.rows).hasSize(auditRows);
        assertThat(lines()).contains("email_change.refused").contains("address_held");
    }

    @Test
    void aLinkIsDeadOnceExpiredReplacedMalformedOrOlderThanTheAccountsLastChange() throws Exception {
        Active active = activeAccount(username("morto"), address("morto"));
        String newEmail = address("morto-novo");

        // Replaced by a newer request.
        assertThat(requestEmailChange(active.session(), newEmail, PHRASE, "pt-BR").statusCode()).isEqualTo(202);
        String older = linkToken(newEmail);
        assertThat(requestEmailChange(active.session(), newEmail, PHRASE, "pt-BR").statusCode()).isEqualTo(202);
        String newer = linkToken(newEmail);
        assertThat(newer).isNotEqualTo(older);
        assertDead(older);
        assertThat(call("POST", AccountController.EMAIL_CHECK, null, Map.of("token", newer)).statusCode())
                .isEqualTo(204);

        // Older than the account's last change: a password change raises the seal version.
        HttpResponse<String> changed = changePassword(active.session(), PHRASE, NEW_PHRASE, "pt-BR");
        assertThat(changed.statusCode()).as(changed.body()).isEqualTo(200);
        String session = json(changed).path("sessionToken").asString();
        secrets.add(session);
        assertDead(newer);

        // Expired: 24 hours.
        assertThat(requestEmailChange(session, newEmail, NEW_PHRASE, "pt-BR").statusCode()).isEqualTo(202);
        String expiring = linkToken(newEmail);
        clock.advance(Duration.ofHours(24).minusMinutes(1));
        assertThat(call("POST", AccountController.EMAIL_CHECK, null, Map.of("token", expiring)).statusCode())
                .isEqualTo(204);
        clock.advance(Duration.ofMinutes(1));
        assertDead(expiring);

        // Malformed or unknown.
        for (String bad : new String[] {"abc", "A".repeat(43), "", "A".repeat(42) + "!"}) {
            assertDead(bad);
        }
        assertProblem(call("POST", AccountController.EMAIL_CONFIRM, null, Map.of()), 400, "request.email_change_invalid");
        AccountRow row = accounts.findById(active.id()).orElseThrow();
        assertThat(audited("account.email_changed", active.id())).isEmpty();
        assertThat(row.emailFingerprint()).isNotEqualTo(vault.fingerprint("account", "email",
                newEmail.toLowerCase(Locale.ROOT)));
    }

    @Test
    void aNoticeThatFailsIsLoggedAndTheChangeStandsAndALinkMailThatFailsGetsTheSameAnswer() throws Exception {
        String email = "aviso-" + UUID.randomUUID().toString().substring(0, 8) + UNDELIVERABLE;
        credentials.add(email);
        ((SignUpFlowTest.RefusingTransport) transport).refusing = false;
        Active active = activeAccount(username("aviso"), email);
        ((SignUpFlowTest.RefusingTransport) transport).refusing = true;
        String unreachable = "nada-" + UUID.randomUUID().toString().substring(0, 8) + UNDELIVERABLE;
        credentials.add(unreachable);

        HttpResponse<String> notSent = requestEmailChange(active.session(), unreachable, PHRASE, "pt-BR");

        assertThat(notSent.statusCode()).as(notSent.body()).isEqualTo(202);
        assertMailFailed("email_change");

        String newEmail = address("aviso-novo");
        assertThat(requestEmailChange(active.session(), newEmail, PHRASE, "pt-BR").statusCode()).isEqualTo(202);
        AccountRow before = accounts.findById(active.id()).orElseThrow();

        HttpResponse<String> confirmed = confirmEmailChange(linkToken(newEmail), "pt-BR");

        assertThat(confirmed.statusCode()).as(confirmed.body()).isEqualTo(204);
        assertThat(accounts.findById(active.id()).orElseThrow().sealVersion()).isEqualTo(before.sealVersion() + 1);
        assertMailFailed("email_changed");
    }

    @Test
    void theNoticeIsInTheStoredLanguageElseTheConfirmations() throws Exception {
        String email = address("idioma");
        Active active = activeAccount(username("idioma"), email);
        String first = address("idioma-1");
        assertThat(requestEmailChange(active.session(), first, PHRASE, null).statusCode()).isEqualTo(202);
        assertThat(latestMail(first).path("subject").asString()).isEqualTo("Confirme seu novo e-mail no GMshield");
        assertThat(confirmEmailChange(linkToken(first), "en").statusCode()).isEqualTo(204);
        assertThat(latestMail(email).path("subject").asString())
                .isEqualTo("The email address of your GMshield account was changed");

        String session = renewedSession(active.session());
        assertThat(call("PATCH", AccountController.PREFERENCES, session, Map.of("language", "pt-BR")).statusCode())
                .isEqualTo(204);
        String second = address("idioma-2");
        assertThat(requestEmailChange(session, second, PHRASE, "en").statusCode()).isEqualTo(202);
        assertThat(confirmEmailChange(linkToken(second), "en").statusCode()).isEqualTo(204);
        assertThat(latestMail(first).path("subject").asString()).isEqualTo("O e-mail da sua conta no GMshield foi alterado");
    }

    @Test
    void aChangeOfTheAccountBetweenTheLinkCheckAndTheWriteIsRefusedAndChangesNothing() throws Exception {
        Active active = activeAccount(username("entre"), address("entre"));
        String newEmail = address("entre-novo");
        assertThat(requestEmailChange(active.session(), newEmail, PHRASE, "pt-BR").statusCode()).isEqualTo(202);
        String token = linkToken(newEmail);
        AccountRow before = accounts.findById(active.id()).orElseThrow();
        int auditRows = audit.rows.size();
        // The link check reads the account first; another change raises its seal version right after that read.
        accounts.afterNextFindById = () -> reseal(active.id(), before.sealVersion() + 1);

        assertProblem(confirmEmailChange(token, "pt-BR"), 400, "request.email_change_invalid");

        assertThat(accounts.afterNextFindById).isNull();
        assertThat(accounts.findById(active.id()).orElseThrow().emailFingerprint()).isEqualTo(before.emailFingerprint());
        assertThat(audit.rows).hasSize(auditRows);
        assertThat(lines()).contains("account_changed");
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

    /** The details of the account's entries of this action, each naming the account as its actor (Story 9.1). */
    private List<String> audited(String action, UUID accountId) {
        List<AuditRow> found = audit.rows.stream()
                .filter(row -> row.action().equals(action) && accountId.equals(row.accountId())).toList();
        assertThat(found).allSatisfy(row -> assertThat(row.actorId()).as(action).isEqualTo(accountId));
        return found.stream()
                .map(row -> row.details().replace(" ", "")).toList();
    }

    /** A {@code mail.failed} event of this kind was logged, by the failure class only. */
    private void assertMailFailed(String kind) {
        assertThat(logged.list).anySatisfy(event -> {
            assertThat(event.getFormattedMessage()).isEqualTo("mail.failed");
            assertThat(event.getKeyValuePairs()).anySatisfy(pair -> {
                assertThat(pair.key).isEqualTo("kind");
                assertThat(pair.value).isEqualTo(kind);
            });
            assertThat(event.getKeyValuePairs()).anySatisfy(pair -> {
                assertThat(pair.key).isEqualTo("failure");
                assertThat(pair.value).isEqualTo("MailSendException");
            });
        });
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

    private HttpResponse<String> requestEmailChange(String session, String email, String current, String language)
            throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("email", email);
        body.put("currentPassword", current);
        body.put("language", language);
        return call("POST", AccountController.EMAIL, session, body);
    }

    private HttpResponse<String> confirmEmailChange(String token, String language) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("token", token);
        body.put("language", language);
        return call("POST", AccountController.EMAIL_CONFIRM, null, body);
    }

    /** The token of the newest email-change link mailed to {@code email}. */
    private String linkToken(String email) throws Exception {
        String link = latestMail(email).path("link").asString();
        assertThat(link).startsWith("/confirm-email?token=");
        String token = link.substring("/confirm-email?token=".length());
        secrets.add(token);
        return token;
    }

    private void assertDead(String token) throws Exception {
        assertProblem(call("POST", AccountController.EMAIL_CHECK, null, Map.of("token", token)), 400,
                "request.email_change_invalid");
        assertProblem(confirmEmailChange(token, "pt-BR"), 400, "request.email_change_invalid");
    }

    /** A session renewed once, as the frontend renews it after a seal-version rise or a long wait. */
    private String renewedSession(String session) throws Exception {
        HttpResponse<String> renewed = call("POST", SessionController.RENEWAL, session, null);
        assertThat(renewed.statusCode()).as(renewed.body()).isEqualTo(200);
        String next = json(renewed).path("sessionToken").asString();
        secrets.add(next);
        return next;
    }

    /** The status of the outbox's answer for {@code email}: 404 when nothing was ever mailed to it. */
    private int mailCount(String email) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                        + TestModeMailController.LATEST + "?to=" + URLEncoder.encode(email, StandardCharsets.UTF_8)))
                .header("Authorization", "Bearer " + SignInFlowTest.CREDENTIAL).GET().build(),
                HttpResponse.BodyHandlers.ofString()).statusCode();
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
