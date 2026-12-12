package io.github.gmshield.accounts.web;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.gmshield.accounts.data.AccountConfirmationStore;
import io.github.gmshield.accounts.data.AccountRow;
import io.github.gmshield.accounts.data.InMemoryAccountStore;
import io.github.gmshield.accounts.data.InMemoryRecoveryStore;
import io.github.gmshield.accounts.data.InMemorySessionStore;
import io.github.gmshield.accounts.service.MailTransport;
import io.github.gmshield.accounts.service.OutgoingMail;
import io.github.gmshield.accounts.service.ReservedAccount;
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
 * Recovery of a forgotten password (Story 8.3), as the frontend calls it in test mode: every row of the story's I/O
 * matrix but the closed switch ({@link SignUpClosedTest}), and what the log, the audit entries and the bodies never
 * hold.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "GMSHIELD_MODE=test")
@ActiveProfiles({"test-mode", "unit"})
@Import(SignUpFlowTest.Stores.class)
class PasswordRecoveryFlowTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** Low-entropy phrases of at least 12 characters, not on the breached list, so Gitleaks reads no secret. */
    private static final String PHRASE = "Aaaa bbbb ccc1";
    private static final String NEW_PHRASE = "Aaaa bbbb eee1";
    private static final String LINK_PREFIX = "/reset-password?token=";
    /** The address whose mails the test mailer refuses while it is refusing (see {@link SignUpFlowTest}). */
    private static final String UNDELIVERABLE = "@refused.example.test";

    @Value("${local.server.port}")
    private int port;

    @Autowired
    private InMemoryAccountStore accounts;

    @Autowired
    private InMemorySessionStore sessions;

    @Autowired
    private InMemoryRecoveryStore recoveries;

    @Autowired
    private AccountConfirmationStore confirmations;

    @Autowired
    private InMemoryAuditStore audit;

    @Autowired
    private SignInFlowTest.MovableClock clock;

    @Autowired
    private MailTransport transport;

    @Autowired
    private Vault vault;

    @Autowired
    private ReservedAccount reservedAccount;

    private final HttpClient client = HttpClient.newHttpClient();
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
    private final Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
    /** What must never reach any answer, the log or an audit entry: passwords, usernames and addresses. */
    private final List<String> credentials = new ArrayList<>(List.of(PHRASE, NEW_PHRASE));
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
        assertThat(lines).as("the log").doesNotContain("example.test");
        // Redis keeps only the account id and the seal version of a link.
        for (String value : recoveries.values.values()) {
            assertThat(JSON.readTree(value).propertyNames()).containsExactlyInAnyOrder("accountId", "sealVersion");
        }
    }

    @Test
    void anActiveAccountSetsANewPasswordThatEndsItsSessionsAndSignsIn() throws Exception {
        String username = username("ativa");
        String email = address("ativa");
        Active active = activeAccount(username, email);
        AccountRow before = accounts.findById(active.id()).orElseThrow();

        HttpResponse<String> asked = request(email.toUpperCase(Locale.ROOT), "pt-BR");

        assertThat(asked.statusCode()).as(asked.body()).isEqualTo(202);
        assertThat(asked.body()).isEmpty();
        assertThat(asked.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        JsonNode mail = latestMail(email);
        assertThat(mail.path("kind").asString()).isEqualTo("recovery");
        assertThat(mail.path("subject").asString()).isEqualTo("Defina uma nova senha no GMshield");
        assertThat(mail.path("text").asString()).contains(username).contains("30 minutos");
        String token = token(mail);
        byte[] linkHash = vault.tokenHash("password-recovery", token);
        assertThat(recoveries.timesToLive.get(InMemoryRecoveryStore.key(linkHash))).isEqualTo(Duration.ofMinutes(30));
        HttpResponse<String> checked = check(token);
        assertThat(checked.statusCode()).as(checked.body()).isEqualTo(204);
        assertThat(checked.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        // Checking does not use the link.
        assertThat(check(token).statusCode()).isEqualTo(204);

        HttpResponse<String> reset = reset(token, NEW_PHRASE);

        assertThat(reset.statusCode()).as(reset.body()).isEqualTo(200);
        assertThat(reset.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        String session = json(reset).path("sessionToken").asString();
        secrets.add(session);
        assertThat(me(session).path("id").asString()).isEqualTo(active.id().toString());
        AccountRow after = accounts.findById(active.id()).orElseThrow();
        assertThat(after.sealVersion()).isEqualTo(before.sealVersion() + 1);
        assertThat(after.state()).isEqualTo("active");
        assertThat(after.termsVersion()).isEqualTo(before.termsVersion());
        assertThat(after.termsAcceptedAt()).isEqualTo(before.termsAcceptedAt());
        assertThat(after.passwordHash()).isNotEqualTo(before.passwordHash()).startsWith("$argon2id$");
        // The session the confirmation started is over: it cannot even renew.
        assertThat(meStatus(active.session())).isEqualTo(401);
        assertThat(renewStatus(active.session())).isEqualTo(401);
        assertThat(audited("account.password_reset", active.id()))
                .containsExactly("{\"sealVersion\":" + after.sealVersion() + "}");
        assertThat(audited("account.confirmed", active.id())).hasSize(1);
        assertThat(lines()).contains("password_reset").contains("session.ended");
        // The old password is refused, the new one signs in.
        assertProblem(signIn(username, PHRASE), 400, "request.credentials_wrong");
        HttpResponse<String> signedIn = signIn(email, NEW_PHRASE);
        assertThat(signedIn.statusCode()).as(signedIn.body()).isEqualTo(200);
        secrets.add(json(signedIn).path("session").path("sessionToken").asString());
        // The link works once.
        assertProblem(check(token), 400, "request.recovery_invalid");
        assertProblem(reset(token, "Aaaa bbbb fff1"), 400, "request.recovery_invalid");
        assertThat(recoveries.values).doesNotContainKey(InMemoryRecoveryStore.key(linkHash));
    }

    @Test
    void theMailIsInTheRequestsLanguage() throws Exception {
        String username = username("en");
        String email = address("en");
        activeAccount(username, email);

        assertThat(request(email, "en").statusCode()).isEqualTo(202);

        JsonNode mail = latestMail(email);
        assertThat(mail.path("subject").asString()).isEqualTo("Set a new password on GMshield");
        assertThat(mail.path("text").asString()).contains("30 minutes");
        secrets.add(token(mail));
        assertProblem(request(email, "fr"), 400, "request.invalid");
    }

    @Test
    void aGoogleOnlyAccountIsToldItUsesGoogleAndGetsNoLink() throws Exception {
        String sub = "google-" + UUID.randomUUID();
        secrets.add(sub);
        String email = address("goog");
        String username = username("goog");
        googleAccount(sub, email, username);
        int links = recoveries.values.size();

        HttpResponse<String> asked = request(email, "pt-BR");

        assertThat(asked.statusCode()).isEqualTo(202);
        assertThat(asked.body()).isEmpty();
        JsonNode mail = latestMail(email);
        assertThat(mail.path("kind").asString()).isEqualTo("recovery_google");
        assertThat(mail.path("text").asString()).contains("Continuar com Google").doesNotContain("token=");
        assertThat(mail.path("link").isNull()).isTrue();
        assertThat(recoveries.values).hasSize(links);
        AccountRow row = accounts.findByEmailFingerprint(emailFingerprint(email)).getFirst();
        assertThat(row.passwordHash()).isNull();
    }

    @Test
    void anUnconfirmedAccountGetsALinkThatAlsoConfirmsItAndKillsItsConfirmationLink() throws Exception {
        String username = username("pend");
        String email = address("pend");
        assertThat(signUp(username, email).statusCode()).isEqualTo(202);
        String confirmation = confirmationToken(latestMail(email));
        secrets.add(confirmation);
        UUID id = onlyPasswordAccountOf(email).id();

        assertThat(request(email, "pt-BR").statusCode()).isEqualTo(202);
        String token = token(latestMail(email));
        HttpResponse<String> reset = reset(token, NEW_PHRASE);

        assertThat(reset.statusCode()).as(reset.body()).isEqualTo(200);
        String session = json(reset).path("sessionToken").asString();
        secrets.add(session);
        assertThat(me(session).path("id").asString()).isEqualTo(id.toString());
        // Story 10.2: whoever signed up accepted the terms, not the owner, so the owner is asked.
        assertThat(me(session).path("termsAccepted").asBoolean(true)).isFalse();
        AccountRow row = accounts.findById(id).orElseThrow();
        assertThat(row.termsVersion()).isEqualTo(SignIn.NO_TERMS_VERSION);
        assertThat(row.state()).isEqualTo("active");
        assertThat(row.confirmed()).isTrue();
        assertThat(row.sealVersion()).isEqualTo(2);
        assertThat(confirmations.find(vault.tokenHash("account-confirmation", confirmation))).isEmpty();
        assertProblem(confirm(confirmation, PHRASE), 400, "request.confirmation_invalid");
        assertThat(audited("account.confirmed", id)).containsExactly("{\"sealVersion\":2}");
        assertThat(audited("account.password_reset", id)).containsExactly("{\"sealVersion\":2}");
        HttpResponse<String> signedIn = signIn(username, NEW_PHRASE);
        assertThat(json(signedIn).path("outcome").asString()).isEqualTo("signed_in");
        secrets.add(json(signedIn).path("session").path("sessionToken").asString());
    }

    @Test
    void anUnknownABlockedAndADeletingAddressGetTheSameAnswerAndNoMail() throws Exception {
        String unknown = address("ninguem");
        String blocked = address("bloq");
        setState(activeAccount(username("bloq"), blocked).id(), "blocked");
        String deleting = address("saindo");
        setState(activeAccount(username("saindo"), deleting).id(), "deleting");
        int links = recoveries.values.size();
        List<String> answers = new ArrayList<>();
        for (String email : new String[] {unknown, blocked, deleting}) {
            // A mail in between, so the newest mail can only be one the request sent.
            transport.deliver(new OutgoingMail("marker", email, "marker", "marker", "marker"));

            HttpResponse<String> asked = request(email, "pt-BR");

            assertThat(asked.statusCode()).isEqualTo(202);
            answers.add(asked.statusCode() + asked.body());
            assertThat(latestMail(email).path("kind").asString()).isEqualTo("marker");
        }
        assertThat(answers).containsOnly("202");
        assertThat(recoveries.values).hasSize(links);
    }

    @Test
    void theSampleLibrarysReservedAccountIsNeitherSignedInAsNorRecoveredAnswersAsAnUnknownOne() throws Exception {
        // Story 10.4: the reserved account has no credential, and every look-up by username or address leaves it out.
        String reservedName = "gmshield-exemplo";
        String reservedAddress = "biblioteca-exemplo@gmshield.invalid";
        credentials.add(reservedName);
        credentials.add(reservedAddress);
        UUID reserved = reservedAccount.ensure();
        AccountRow row = accounts.findById(reserved).orElseThrow();
        assertThat(row.passwordHash()).isNull();
        assertThat(row.googleId()).isNull();
        String unknownName = username("ninguem");
        String unknownAddress = address("ninguem");

        // A password sign-in with its username, or its address, answers as for an account that does not exist.
        String unknown = refusal(signIn(unknownName, PHRASE));
        assertThat(refusal(signIn(reservedName, PHRASE))).isEqualTo(unknown);
        assertThat(refusal(signIn(reservedAddress, PHRASE))).isEqualTo(refusal(signIn(unknownAddress, PHRASE)))
                .isEqualTo(unknown);
        assertThat(refusal(signIn(reservedName.toUpperCase(Locale.ROOT), PHRASE))).isEqualTo(unknown);

        // A recovery request for its address answers as for an unknown address, and nothing is mailed or kept.
        int links = recoveries.values.size();
        HttpResponse<String> forUnknown = request(unknownAddress, "pt-BR");
        HttpResponse<String> forReserved = request(reservedAddress, "pt-BR");
        assertThat(forReserved.statusCode()).isEqualTo(forUnknown.statusCode()).isEqualTo(202);
        assertThat(forReserved.body()).isEqualTo(forUnknown.body()).isEmpty();
        assertThat(outboxStatus(reservedAddress)).isEqualTo(404);
        assertThat(outboxStatus(unknownAddress)).isEqualTo(404);
        assertThat(recoveries.values).hasSize(links);
        assertThat(sessions.accountSets.keySet()).noneMatch(key -> key.contains(reserved.toString()));
    }

    /** A refusal as the frontend reads it: its status, code and params (the trace id differs from call to call). */
    private static String refusal(HttpResponse<String> response) {
        JsonNode body = json(response);
        return response.statusCode() + " " + body.path("code").asString() + " " + body.path("params");
    }

    /** The status of the test outbox's answer for {@code email}: 404 when nothing was ever mailed to it. */
    private int outboxStatus(String email) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + TestModeMailController.LATEST
                        + "?to=" + URLEncoder.encode(email, StandardCharsets.UTF_8)))
                .header("Authorization", "Bearer " + SignInFlowTest.CREDENTIAL).GET().build(),
                HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    @Test
    void aMailThatFailsIsLoggedByItsKindAndAnsweredTheSame() throws Exception {
        String email = "falha-" + UUID.randomUUID().toString().substring(0, 8) + UNDELIVERABLE;
        credentials.add(email);
        ((SignUpFlowTest.RefusingTransport) transport).refusing = false;
        activeAccount(username("falha"), email);
        ((SignUpFlowTest.RefusingTransport) transport).refusing = true;

        HttpResponse<String> asked = request(email, "pt-BR");

        assertThat(asked.statusCode()).as(asked.body()).isEqualTo(202);
        assertThat(asked.body()).isEmpty();
        assertThat(lines()).contains("mail.failed").contains("\"kind\":\"recovery\"")
                .contains("\"failure\":\"MailSendException\"");
    }

    @Test
    void anAddressSignUpWouldRefuseIsRefusedUnderTheField() throws Exception {
        for (String email : new String[] {"a@b", "", "sem arroba", "x".repeat(65) + "@example.test"}) {
            HttpResponse<String> asked = request(email, "pt-BR");
            assertProblem(asked, 400, "request.email_invalid");
        }
        Map<String, Object> noEmail = new LinkedHashMap<>();
        noEmail.put("language", "pt-BR");
        assertProblem(post(PasswordRecoveryController.REQUEST, noEmail), 400, "request.email_invalid");
    }

    @Test
    void aWeakPasswordIsRefusedUnderTheFieldAndTheLinkStillWorks() throws Exception {
        String email = address("fraca");
        UUID id = activeAccount(username("fraca"), email).id();
        assertThat(request(email, "pt-BR").statusCode()).isEqualTo(202);
        String token = token(latestMail(email));
        int sealVersion = accounts.findById(id).orElseThrow().sealVersion();

        HttpResponse<String> tooShort = reset(token, "aaaa bbbb c");
        assertProblem(tooShort, 400, "request.password_too_short");
        assertThat(json(tooShort).path("params").path("min").asInt()).isEqualTo(12);
        assertProblem(reset(token, "G00dpa$$w0rd"), 400, "request.password_breached");
        HttpResponse<String> tooSimple = reset(token, "DragaoVerde-xx");
        assertProblem(tooSimple, 400, "request.password_too_simple");
        assertThat(json(tooSimple).path("params").toString()).isEqualTo("{\"missing\":[\"digit\"]}");
        assertProblem(reset(token, "x".repeat(129)), 400, "request.password_too_long");
        assertProblem(reset(token, null), 400, "request.password_too_short");

        assertThat(accounts.findById(id).orElseThrow().sealVersion()).isEqualTo(sealVersion);
        assertThat(check(token).statusCode()).isEqualTo(204);
        HttpResponse<String> reset = reset(token, NEW_PHRASE);
        assertThat(reset.statusCode()).as(reset.body()).isEqualTo(200);
        secrets.add(json(reset).path("sessionToken").asString());
    }

    @Test
    void anExpiredMalformedOrUnknownLinkIsInvalid() throws Exception {
        String email = address("expira");
        activeAccount(username("expira"), email);
        assertThat(request(email, "pt-BR").statusCode()).isEqualTo(202);
        String token = token(latestMail(email));

        clock.advance(Duration.ofMinutes(29));
        assertThat(check(token).statusCode()).isEqualTo(204);
        clock.advance(Duration.ofMinutes(1));

        assertProblem(check(token), 400, "request.recovery_invalid");
        assertProblem(reset(token, NEW_PHRASE), 400, "request.recovery_invalid");
        for (String bad : new String[] {"", "curto", "A".repeat(43), "A".repeat(44)}) {
            assertProblem(check(bad), 400, "request.recovery_invalid");
            assertProblem(reset(bad, NEW_PHRASE), 400, "request.recovery_invalid");
        }
        assertProblem(check(null), 400, "request.recovery_invalid");
    }

    @Test
    void twoLinksBothWorkUntilOneIsUsedThenTheOtherIsOlderThanTheReset() throws Exception {
        String username = username("dois");
        String email = address("dois");
        activeAccount(username, email);
        assertThat(request(email, "pt-BR").statusCode()).isEqualTo(202);
        String first = token(latestMail(email));
        assertThat(request(email, "pt-BR").statusCode()).isEqualTo(202);
        String second = token(latestMail(email));
        assertThat(second).isNotEqualTo(first);
        assertThat(check(first).statusCode()).isEqualTo(204);
        assertThat(check(second).statusCode()).isEqualTo(204);

        HttpResponse<String> reset = reset(second, NEW_PHRASE);
        assertThat(reset.statusCode()).as(reset.body()).isEqualTo(200);
        secrets.add(json(reset).path("sessionToken").asString());

        // The first link is still stored, but older than the reset's seal version.
        assertThat(recoveries.values).containsKey(InMemoryRecoveryStore.key(vault.tokenHash("password-recovery", first)));
        assertProblem(check(first), 400, "request.recovery_invalid");
        assertProblem(reset(first, "Aaaa bbbb fff1"), 400, "request.recovery_invalid");
        HttpResponse<String> signedIn = signIn(username, NEW_PHRASE);
        assertThat(signedIn.statusCode()).isEqualTo(200);
        secrets.add(json(signedIn).path("session").path("sessionToken").asString());
    }

    @Test
    void aLinkOfAnAccountBlockedSinceIsInvalid() throws Exception {
        String email = address("depois");
        UUID id = activeAccount(username("depois"), email).id();
        assertThat(request(email, "pt-BR").statusCode()).isEqualTo(202);
        String token = token(latestMail(email));

        setState(id, "blocked");

        assertProblem(check(token), 400, "request.recovery_invalid");
        assertProblem(reset(token, NEW_PHRASE), 400, "request.recovery_invalid");
        assertThat(accounts.findById(id).orElseThrow().state()).isEqualTo("blocked");
    }

    @Test
    void aChangeOfTheAccountBetweenTheLinkCheckAndTheResetIsRefusedInsideTheTransactionAndChangesNothing() throws Exception {
        String email = address("corrida");
        UUID id = activeAccount(username("corrida"), email).id();
        assertThat(request(email, "pt-BR").statusCode()).isEqualTo(202);
        String token = token(latestMail(email));
        AccountRow before = accounts.findById(id).orElseThrow();
        long resets = audit.rows.stream().filter(row -> row.action().equals("account.password_reset")).count();
        int auditRows = audit.rows.size();
        // The link check reads the account first; another change raises its seal version right after that read, so the
        // link passes the check and only the compare-and-set in the transaction can refuse it.
        accounts.afterNextFindById = () -> reseal(id, before.sealVersion() + 1);

        HttpResponse<String> reset = reset(token, NEW_PHRASE);

        assertProblem(reset, 400, "request.recovery_invalid");
        assertThat(accounts.afterNextFindById).isNull();
        AccountRow after = accounts.findById(id).orElseThrow();
        assertThat(after.passwordHash()).isEqualTo(before.passwordHash());
        assertThat(after.sealVersion()).isEqualTo(before.sealVersion() + 1);
        assertThat(audit.rows).hasSize(auditRows);
        assertThat(audit.rows.stream().filter(row -> row.action().equals("account.password_reset")).count()).isEqualTo(resets);
        assertThat(lines()).contains("account_changed");
        // Redis is not part of the transaction: the link is used up, and the visitor asks for a new one.
        assertProblem(check(token), 400, "request.recovery_invalid");
        HttpResponse<String> signedIn = signIn(email, PHRASE);
        assertThat(signedIn.statusCode()).as(signedIn.body()).isEqualTo(200);
        secrets.add(json(signedIn).path("session").path("sessionToken").asString());
    }

    @Test
    void anActiveAccountWithBothGoogleAndAPasswordGetsTheLinkAndResets() throws Exception {
        String username = username("ambos");
        String email = "ambos-" + UUID.randomUUID().toString().substring(0, 8) + "@gmail.com";
        credentials.add(email);
        UUID id = activeAccount(username, email).id();
        String sub = "google-" + UUID.randomUUID();
        secrets.add(sub);
        googleLink(sub, email);
        AccountRow linked = accounts.findById(id).orElseThrow();
        assertThat(linked.googleIdFingerprint()).isNotNull();
        assertThat(linked.passwordHash()).isNotNull();

        assertThat(request(email, "pt-BR").statusCode()).isEqualTo(202);

        JsonNode mail = latestMail(email);
        assertThat(mail.path("kind").asString()).isEqualTo("recovery");
        HttpResponse<String> reset = reset(token(mail), NEW_PHRASE);
        assertThat(reset.statusCode()).as(reset.body()).isEqualTo(200);
        secrets.add(json(reset).path("sessionToken").asString());
        AccountRow after = accounts.findById(id).orElseThrow();
        assertThat(after.googleIdFingerprint()).isEqualTo(linked.googleIdFingerprint());
        assertThat(after.sealVersion()).isEqualTo(linked.sealVersion() + 1);
        HttpResponse<String> signedIn = signIn(username, NEW_PHRASE);
        assertThat(signedIn.statusCode()).as(signedIn.body()).isEqualTo(200);
        secrets.add(json(signedIn).path("session").path("sessionToken").asString());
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

    /** A Google sign-in through the stand-in at a password account's (Gmail) address, which links it. */
    private void googleLink(String sub, String email) throws Exception {
        JsonNode attempt = json(post(SignInController.START, null));
        String attemptToken = attempt.path("attemptToken").asString();
        secrets.add(attemptToken);
        Map<String, Object> callback = new LinkedHashMap<>();
        callback.put("attemptToken", attemptToken);
        callback.put("state", query(attempt.path("authorizationUrl").asString()).get("state"));
        callback.put("code", "stand-in." + sub + "." + email);
        HttpResponse<String> linked = post(SignInController.CALLBACK, callback);
        assertThat(linked.statusCode()).as(linked.body()).isEqualTo(200);
        assertThat(json(linked).path("outcome").asString()).isEqualTo("signed_in");
        secrets.add(json(linked).path("session").path("sessionToken").asString());
    }

    /** An active password account and the session its confirmation started. */
    private record Active(UUID id, String session) {
    }

    /** A confirmed password account with {@link #PHRASE}, as sign-up and its link make it. */
    private Active activeAccount(String username, String email) throws Exception {
        assertThat(signUp(username, email).statusCode()).isEqualTo(202);
        String token = confirmationToken(latestMail(email));
        secrets.add(token);
        HttpResponse<String> confirmed = confirm(token, PHRASE);
        assertThat(confirmed.statusCode()).as(confirmed.body()).isEqualTo(200);
        String session = json(confirmed).path("sessionToken").asString();
        secrets.add(session);
        return new Active(onlyPasswordAccountOf(email).id(), session);
    }

    /** Another state, sealed the way accounts would seal it (a password account's seal appends its hash). */
    private void setState(UUID id, String state) {
        AccountRow row = accounts.findById(id).orElseThrow();
        HexFormat hex = HexFormat.of();
        accounts.put(row.withState(state, row.confirmed(), row.sealVersion(), vault.seal("account", id,
                row.tier(), state, "", hex.formatHex(row.usernameFingerprint()), hex.formatHex(row.emailFingerprint()),
                Boolean.toString(row.confirmed()), Integer.toString(row.sealVersion()), row.passwordHash())));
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
        List<AccountRow> rows = accounts.findByEmailFingerprint(emailFingerprint(email)).stream()
                .filter(row -> row.googleIdFingerprint() == null).toList();
        assertThat(rows).hasSize(1);
        return rows.getFirst();
    }

    private byte[] emailFingerprint(String email) {
        return vault.fingerprint("account", "email", email.toLowerCase(Locale.ROOT));
    }

    /** The details of the account's entries of this action, each naming the account as its actor (Story 9.1). */
    private List<String> audited(String action, UUID accountId) {
        List<AuditRow> found = audit.rows.stream()
                .filter(row -> row.action().equals(action) && accountId.equals(row.accountId())).toList();
        assertThat(found).allSatisfy(row -> assertThat(row.actorId()).as(action).isEqualTo(accountId));
        return found.stream()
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

    private HttpResponse<String> signUp(String username, String email) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("username", username);
        body.put("email", email);
        body.put("password", PHRASE);
        body.put("termsAccepted", true);
        body.put("language", "pt-BR");
        HttpResponse<String> answer = post(SignUpController.SIGN_UP, body);
        if (json(answer).has("pending")) {
            secrets.add(json(answer).path("pending").asString());
        }
        return answer;
    }

    private HttpResponse<String> confirm(String token, String phrase) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("token", token);
        body.put("password", phrase);
        return post(SignUpController.CONFIRM, body);
    }

    private HttpResponse<String> signIn(String login, String password) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("login", login);
        body.put("password", password);
        return post(SignInController.PASSWORD, body);
    }

    private HttpResponse<String> request(String email, String language) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("email", email);
        body.put("language", language);
        return post(PasswordRecoveryController.REQUEST, body);
    }

    private HttpResponse<String> check(String token) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("token", token);
        return post(PasswordRecoveryController.CHECK, body);
    }

    private HttpResponse<String> reset(String token, String password) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("token", token);
        body.put("password", password);
        HttpResponse<String> response = post(PasswordRecoveryController.RESET, body);
        assertThat(response.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        return response;
    }

    private JsonNode latestMail(String email) throws Exception {
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                        + TestModeMailController.LATEST + "?to=" + URLEncoder.encode(email, StandardCharsets.UTF_8)))
                .header("Authorization", "Bearer " + SignInFlowTest.CREDENTIAL).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return json(response);
    }

    /** The token of a recovery mail's link, as the outbox finds it. */
    private String token(JsonNode mail) {
        String link = mail.path("link").asString();
        assertThat(link).matches("/reset-password\\?token=[A-Za-z0-9_-]{43}");
        String token = link.substring(LINK_PREFIX.length());
        secrets.add(token);
        return token;
    }

    private static String confirmationToken(JsonNode mail) {
        String link = mail.path("link").asString();
        assertThat(link).matches("/confirm\\?token=[A-Za-z0-9_-]{43}");
        return link.substring("/confirm?token=".length());
    }

    private JsonNode me(String session) throws Exception {
        HttpResponse<String> response = sessionCall(SessionController.ME, session, false);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return json(response);
    }

    private int meStatus(String session) throws Exception {
        return sessionCall(SessionController.ME, session, false).statusCode();
    }

    private int renewStatus(String session) throws Exception {
        return sessionCall(SessionController.RENEWAL, session, true).statusCode();
    }

    private HttpResponse<String> sessionCall(String path, String session, boolean post) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Authorization", "Bearer " + SignInFlowTest.CREDENTIAL).header("X-Session-Token", session);
        // Not kept for the check: GET /api/v1/me answers the username by design.
        return client.send(post ? request.POST(HttpRequest.BodyPublishers.noBody()).build() : request.GET().build(),
                HttpResponse.BodyHandlers.ofString());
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
