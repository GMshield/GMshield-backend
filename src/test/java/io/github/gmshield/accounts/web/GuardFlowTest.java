package io.github.gmshield.accounts.web;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.gmshield.accounts.data.InMemoryGuardStore;
import io.github.gmshield.audit.data.AuditRow;
import io.github.gmshield.audit.data.InMemoryAuditStore;
import io.github.gmshield.shared.service.JsonLineLogFormatter;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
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
 * Story 8.5 as the frontend calls it in test mode: every row of the story's I/O matrix with a moved clock, the 429
 * answer with {@code Retry-After}, and what the guard's keys and the log never hold (an address, a login, an IP).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "GMSHIELD_MODE=test")
@ActiveProfiles({"test-mode", "unit"})
@Import(SignUpFlowTest.Stores.class)
class GuardFlowTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** Low-entropy phrases of at least 12 characters, not on the breached list, so Gitleaks reads no secret. */
    private static final String PHRASE = "Aaaa bbbb ccc1";
    private static final String NEW_PHRASE = "Aaaa bbbb ggg1";
    private static final String WRONG_PHRASE = "Aaaa bbbb hhh1";
    /** Documentation addresses (RFC 5737 and RFC 3849). */
    private static final String CLIENT = "198.51.100.23";
    private static final String CLIENT_V6 = "2001:db8:5:6::17";

    @Value("${local.server.port}")
    private int port;

    @Autowired
    private InMemoryGuardStore guard;

    @Autowired
    private InMemoryAuditStore audit;

    @Autowired
    private SignInFlowTest.MovableClock clock;

    private final HttpClient client = HttpClient.newHttpClient();
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
    private final Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
    /** What must never reach the log, an audit entry or a key of the guard: logins, addresses and IPs. */
    private final List<String> hidden = new ArrayList<>(List.of(PHRASE, NEW_PHRASE, WRONG_PHRASE, CLIENT, "2001:db8"));

    @BeforeEach
    void freshCountersAndLog() {
        guard.reset();
        logged.list = new java.util.concurrent.CopyOnWriteArrayList<>();
        logged.start();
        root.addAppender(logged);
    }

    @AfterEach
    void nothingIdentifyingWasLoggedOrKept() {
        root.detachAppender(logged);
        logged.stop();
        String lines = String.join("", logged.list.stream().map(new JsonLineLogFormatter()::format).toList());
        String keys = String.join(" ", guard.keys());
        for (String secret : hidden) {
            assertThat(lines).as("the log").doesNotContainIgnoringCase(secret);
            assertThat(keys).as("the guard's keys").doesNotContainIgnoringCase(secret);
            for (AuditRow row : audit.rows) {
                assertThat(row.details()).doesNotContainIgnoringCase(secret);
            }
        }
        assertThat(lines).as("the log").doesNotContain("example.test");
        assertThat(keys).as("the guard's keys").doesNotContain("example.test");
        guard.reset();
    }

    @Test
    void fiveWrongPasswordsRefuseTheSixthEvenRightForAMinuteWithRetryAfterAndThenItSignsIn() throws Exception {
        String username = username("cinco");
        activeAccount(username, address("cinco"));
        for (int i = 1; i <= 5; i++) {
            assertProblem(signIn(username, WRONG_PHRASE, null), 400, "request.credentials_wrong");
        }

        HttpResponse<String> refused = signIn(username, PHRASE, null);
        long wait = assertTooMany(refused, "request.too_many_attempts");
        assertThat(wait).isBetween(1L, 60L);
        assertThat(guard.failures.values()).singleElement()
                .satisfies(failures -> assertThat(failures.count()).as("a refused attempt does not count").isEqualTo(5));

        clock.advance(Duration.ofSeconds(wait));
        HttpResponse<String> signedIn = signIn(username, PHRASE, null);
        assertThat(signedIn.statusCode()).as(signedIn.body()).isEqualTo(200);
        assertThat(json(signedIn).path("outcome").asString()).isEqualTo("signed_in");
        assertThat(guard.failures).as("a success clears the account's counter").isEmpty();
    }

    @Test
    void aFailureRightAfterTheFirstWaitDoublesTheNextOne() throws Exception {
        String email = address("dobra");
        activeAccount(username("dobra"), email);
        for (int i = 1; i <= 5; i++) {
            assertProblem(signIn(email, WRONG_PHRASE, null), 400, "request.credentials_wrong");
        }
        clock.advance(Duration.ofMinutes(1));
        assertProblem(signIn(email, WRONG_PHRASE, null), 400, "request.credentials_wrong");
        assertThat(assertTooMany(signIn(email, PHRASE, null), "request.too_many_attempts")).isEqualTo(120);
    }

    @Test
    void aLoginNobodyHasGetsTheSameAnswersAndWaits() throws Exception {
        String nobody = username("ninguem");
        for (int i = 1; i <= 5; i++) {
            assertProblem(signIn(nobody, WRONG_PHRASE, null), 400, "request.credentials_wrong");
        }
        assertThat(assertTooMany(signIn(nobody, PHRASE, null), "request.too_many_attempts")).isBetween(1L, 60L);
        String nobodyAddress = address("ninguem");
        for (int i = 1; i <= 5; i++) {
            assertProblem(signIn(nobodyAddress, WRONG_PHRASE, null), 400, "request.credentials_wrong");
        }
        assertThat(assertTooMany(signIn(nobodyAddress, PHRASE, null), "request.too_many_attempts")).isBetween(1L, 60L);
    }

    @Test
    void fiveFailuresFromOneAddressAcrossLoginsLockThatAddressForEveryLogin() throws Exception {
        String username = username("vizinho");
        activeAccount(username, address("vizinho"));
        for (int i = 1; i <= 5; i++) {
            assertProblem(signIn(username("outro"), WRONG_PHRASE, CLIENT), 400, "request.credentials_wrong");
        }
        assertTooMany(signIn(username, PHRASE, CLIENT), "request.too_many_attempts");
        // The IPv6 /64 is one address; another one, or none, still signs in.
        for (int i = 1; i <= 5; i++) {
            assertProblem(signIn(username("outro"), WRONG_PHRASE, "2001:db8:5:6::" + i), 400, "request.credentials_wrong");
        }
        assertTooMany(signIn(username, PHRASE, CLIENT_V6), "request.too_many_attempts");
        assertThat(signIn(username, PHRASE, "198.51.100.24").statusCode()).isEqualTo(200);
        assertThat(signIn(username, PHRASE, null).statusCode()).isEqualTo(200);
    }

    @Test
    void theRightPasswordAfterThreeFailuresSignsInAndClearsTheLoginCounter() throws Exception {
        String username = username("tres");
        activeAccount(username, address("tres"));
        for (int i = 1; i <= 3; i++) {
            assertProblem(signIn(username, WRONG_PHRASE, CLIENT), 400, "request.credentials_wrong");
        }
        HttpResponse<String> signedIn = signIn(username, PHRASE, CLIENT);
        assertThat(signedIn.statusCode()).as(signedIn.body()).isEqualTo(200);
        // Only the address's counter is left: one owned account cannot reset an address.
        assertThat(guard.failures.keySet()).singleElement().asString().startsWith("gmshield:guard:sign-in:address:");
    }

    @Test
    void theSixthSignUpFromOneAddressIsRefusedBeforeAnythingIsRead() throws Exception {
        for (int i = 1; i <= 5; i++) {
            HttpResponse<String> accepted = signUp(username("seis"), address("seis"), CLIENT);
            assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(202);
        }
        // The guard comes first: even a sign-up its input would refuse (here an invalid username) is refused for the wait.
        String email = address("seis");
        assertTooMany(signUp("ab", email, CLIENT), "request.too_many_attempts");
        assertThat(mailCount(email)).isEqualTo(404);
        // Without an address, nothing is counted.
        assertThat(signUp(username("seis"), address("seis"), null).statusCode()).isEqualTo(202);
        clock.advance(Duration.ofMinutes(1));
        assertThat(signUp(username("seis"), address("seis"), CLIENT).statusCode()).isEqualTo(202);
        assertTooMany(signUp(username("seis"), address("seis"), CLIENT), "request.too_many_attempts");
    }

    @Test
    void theSixthRecoveryRequestFromOneAddressIsRefused() throws Exception {
        for (int i = 1; i <= 5; i++) {
            assertThat(recovery(address("rec"), CLIENT).statusCode()).isEqualTo(202);
        }
        assertTooMany(recovery(address("rec"), CLIENT), "request.too_many_attempts");
        // An address the request refuses is not counted.
        assertProblem(recovery("not an address", "198.51.100.99"), 400, "request.email_invalid");
        assertThat(guard.failures).hasSize(1);
    }

    @Test
    void fourRecoveryRequestsForOneAddressInAnHourAnswer202AndSendThreeMails() throws Exception {
        String email = address("quatro");
        activeAccount(username("quatro"), email);
        guard.mails.clear();
        List<String> links = new ArrayList<>();
        for (int i = 1; i <= 4; i++) {
            assertThat(recovery(email, null).statusCode()).isEqualTo(202);
            links.add(latestMail(email).path("link").asString());
        }
        hidden.addAll(links);
        assertThat(links.get(3)).as("the fourth was not sent").isEqualTo(links.get(2));
        assertThat(links.subList(0, 3)).doesNotHaveDuplicates();
        assertThat(logged.list).filteredOn(event -> "mail.limited".equals(event.getFormattedMessage())).singleElement()
                .satisfies(event -> assertThat(event.getKeyValuePairs()).anySatisfy(pair -> {
                    assertThat(pair.key).isEqualTo("kind");
                    assertThat(pair.value).isEqualTo("recovery");
                }));

        clock.advance(Duration.ofHours(1));
        assertThat(recovery(email, null).statusCode()).isEqualTo(202);
        assertThat(latestMail(email).path("link").asString()).isNotEqualTo(links.get(2));
    }

    @Test
    void atTheDayTotalTheRequestsThatMailAreRefusedBeforeAnyLookupButANoticeIsSent() throws Exception {
        String username = username("cheio");
        String email = address("cheio");
        String session = activeAccount(username, email);
        String pending = json(signUp(username("cheio"), address("cheio"), null)).path("pending").asString();
        hidden.add(pending);
        Instant oldest = clock.instant().minus(Duration.ofHours(23));
        guard.day.clear();
        for (int i = 0; i < 400; i++) {
            guard.day.add(oldest.plusSeconds(i));
        }
        logged.list.clear();

        long wait = assertTooMany(recovery(email, CLIENT), "request.mail_limit");
        assertThat(wait).isEqualTo(Duration.ofHours(1).toSeconds());
        assertTooMany(signUp(username("cheio"), address("cheio"), CLIENT), "request.mail_limit");
        assertTooMany(post(SignUpController.RESEND, Map.of("pending", pending), null), "request.mail_limit");
        Map<String, Object> change = new LinkedHashMap<>();
        change.put("email", address("novo"));
        change.put("currentPassword", PHRASE);
        assertTooMany(call("POST", AccountController.EMAIL, session, change, null), "request.mail_limit");
        assertThat(logged.list).as("no lookup answered anything").noneSatisfy(event -> assertThat(
                event.getFormattedMessage()).isIn("password_recovery.answered", "sign_up.answered", "sign_up.resent",
                "email_change.requested", "email_change.request_refused"));
        assertThat(guard.failures).as("a refused request does not count").isEmpty();

        // The notice of a change made goes out at the cap, and counts toward it.
        Map<String, Object> password = new LinkedHashMap<>();
        password.put("currentPassword", PHRASE);
        password.put("newPassword", NEW_PHRASE);
        HttpResponse<String> changed = call("POST", AccountController.PASSWORD, session, password, null);
        assertThat(changed.statusCode()).as(changed.body()).isEqualTo(200);
        hide(json(changed).path("sessionToken").asString());
        assertThat(latestMail(email).path("kind").asString()).isEqualTo("password_changed");
        assertThat(guard.day).hasSize(401);

        clock.advance(Duration.ofHours(1).plusSeconds(2));
        assertThat(recovery(email, CLIENT).statusCode()).isEqualTo(202);
    }

    @Test
    void wrongCurrentPasswordsOnTheAccountPageCountOnTheAccountsOwnKeyAndWaitTheSame() throws Exception {
        String username = username("conta");
        String session = activeAccount(username, address("conta"));
        Map<String, Object> password = new LinkedHashMap<>();
        password.put("currentPassword", WRONG_PHRASE);
        password.put("newPassword", NEW_PHRASE);
        for (int i = 1; i <= 3; i++) {
            assertProblem(call("POST", AccountController.PASSWORD, session, password, null), 400,
                    "request.current_password_wrong");
        }
        Map<String, Object> change = new LinkedHashMap<>();
        change.put("email", address("conta-nova"));
        change.put("currentPassword", WRONG_PHRASE);
        assertProblem(call("POST", AccountController.EMAIL, session, change, null), 400, "request.current_password_wrong");
        // An over-long current password counts as wrong.
        password.put("currentPassword", "a".repeat(600));
        assertProblem(call("POST", AccountController.PASSWORD, session, password, null), 400,
                "request.current_password_wrong");

        password.put("currentPassword", PHRASE);
        assertTooMany(call("POST", AccountController.PASSWORD, session, password, null), "request.too_many_attempts");
        change.put("currentPassword", PHRASE);
        assertTooMany(call("POST", AccountController.EMAIL, session, change, null), "request.too_many_attempts");
        // Sign-in counts on the login, not on the account: it is not held back.
        assertThat(signIn(username, PHRASE, null).statusCode()).isEqualTo(200);
    }

    @Test
    void theRightCurrentPasswordClearsTheAccountKey() throws Exception {
        String session = activeAccount(username("certa"), address("certa"));
        Map<String, Object> password = new LinkedHashMap<>();
        password.put("currentPassword", WRONG_PHRASE);
        password.put("newPassword", NEW_PHRASE);
        for (int i = 1; i <= 4; i++) {
            assertProblem(call("POST", AccountController.PASSWORD, session, password, null), 400,
                    "request.current_password_wrong");
        }
        password.put("currentPassword", PHRASE);
        HttpResponse<String> changed = call("POST", AccountController.PASSWORD, session, password, null);
        assertThat(changed.statusCode()).as(changed.body()).isEqualTo(200);
        String renewed = json(changed).path("sessionToken").asString();
        hide(renewed);
        Map<String, Object> change = new LinkedHashMap<>();
        change.put("email", address("certa-nova"));
        change.put("currentPassword", NEW_PHRASE);
        HttpResponse<String> requested = call("POST", AccountController.EMAIL, renewed, change, null);
        assertThat(requested.statusCode()).as(requested.body()).isEqualTo(202);
        assertThat(guard.failures.keySet()).noneSatisfy(key -> assertThat(key).startsWith("gmshield:guard:sign-in:account:"));
    }

    @Test
    void theFourthEmailChangeToOneAddressInTheHourSendsNothingAndTheThirdLinkStillConfirms() throws Exception {
        String session = activeAccount(username("troca"), address("troca"));
        String target = address("troca-nova");
        Map<String, Object> change = new LinkedHashMap<>();
        change.put("email", target);
        change.put("currentPassword", PHRASE);
        List<String> links = new ArrayList<>();
        for (int i = 1; i <= 4; i++) {
            HttpResponse<String> requested = call("POST", AccountController.EMAIL, session, change, null);
            assertThat(requested.statusCode()).as(requested.body()).isEqualTo(202);
            String token = latestMail(target).path("link").asString().substring("/confirm-email?token=".length());
            hide(token);
            links.add(token);
        }
        assertThat(links.subList(0, 3)).doesNotHaveDuplicates();
        assertThat(links.get(3)).as("the fourth was not sent").isEqualTo(links.get(2));
        HttpResponse<String> confirmed = post(AccountController.EMAIL_CONFIRM, Map.of("token", links.get(2)), null);
        assertThat(confirmed.statusCode()).as(confirmed.body()).isEqualTo(204);
    }

    @Test
    void aRepeatSignUpPastTheLimitSendsNothingRetakesNothingAndTheEarlierLinkStillConfirms() throws Exception {
        String email = address("repete");
        assertThat(signUp(username("repete"), email, WRONG_PHRASE, null).statusCode()).isEqualTo(202);
        assertThat(signUp(username("repete"), email, NEW_PHRASE, null).statusCode()).isEqualTo(202);
        assertThat(signUp(username("repete"), email, PHRASE, null).statusCode()).isEqualTo(202);
        String third = latestMail(email).path("link").asString().substring("/confirm?token=".length());
        hide(third);
        assertThat(signUp(username("repete"), email, NEW_PHRASE, null).statusCode()).isEqualTo(202);
        assertThat(latestMail(email).path("link").asString()).endsWith(third);
        // The fourth's password did not replace the third's: the account was not retaken.
        assertProblem(post(SignUpController.CONFIRM, Map.of("token", third, "password", NEW_PHRASE), null), 400,
                "request.password_wrong");
        HttpResponse<String> confirmed = post(SignUpController.CONFIRM, Map.of("token", third, "password", PHRASE), null);
        assertThat(confirmed.statusCode()).as(confirmed.body()).isEqualTo(200);
        hide(json(confirmed).path("sessionToken").asString());
    }

    @Test
    void signUpsRefusedForTheirInputGiveBackTheirUnit() throws Exception {
        assertProblem(signUp("ab", address("entrada"), CLIENT), 400, "request.username_invalid");
        assertProblem(signUp(username("entrada"), "not an address", CLIENT), 400, "request.email_invalid");
        assertProblem(signUp(username("entrada"), address("entrada"), "short", CLIENT), 400, "request.password_too_short");
        assertProblem(signUp(username("entrada"), address("entrada"), "dragaoverdeazul", CLIENT), 400,
                "request.password_too_simple");
        assertProblem(signUp(username("entrada"), address("entrada"), "G00dpa$$w0rd", CLIENT), 400,
                "request.password_breached");
        for (int i = 1; i <= 5; i++) {
            HttpResponse<String> accepted = signUp(username("entrada"), address("entrada"), CLIENT);
            assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(202);
        }
        assertThat(guard.failures.values()).singleElement()
                .satisfies(counted -> assertThat(counted.count()).as("the accepted sign-ups").isEqualTo(5));
    }

    @Test
    void anotherLoginOfTheSameAccountAnswersNormallyWhileTheFirstWaits() throws Exception {
        String username = username("outra");
        String email = address("outra");
        activeAccount(username, email);
        for (int i = 1; i <= 5; i++) {
            assertProblem(signIn(username, WRONG_PHRASE, null), 400, "request.credentials_wrong");
        }
        assertTooMany(signIn(username, PHRASE, null), "request.too_many_attempts");
        assertProblem(signIn(email, WRONG_PHRASE, null), 400, "request.credentials_wrong");
        assertThat(signIn(email, PHRASE, null).statusCode()).isEqualTo(200);
    }

    @Test
    void twentyWrongAttemptsAtOnceOnOneLoginCheckAtMostFive() throws Exception {
        String username = username("rajada");
        activeAccount(username, address("rajada"));
        List<java.util.concurrent.CompletableFuture<HttpResponse<String>>> sent = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("login", username);
            body.put("password", WRONG_PHRASE);
            sent.add(client.sendAsync(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + SignInController.PASSWORD))
                    .header("Authorization", "Bearer " + SignInFlowTest.CREDENTIAL).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))).build(),
                    HttpResponse.BodyHandlers.ofString()));
        }
        List<Integer> statuses = new ArrayList<>();
        for (var answer : sent) {
            statuses.add(answer.get(60, java.util.concurrent.TimeUnit.SECONDS).statusCode());
        }
        assertThat(statuses).filteredOn(status -> status == 400).hasSize(5);
        assertThat(statuses).filteredOn(status -> status == 429).hasSize(15);
    }

    @Test
    void anOverLongPasswordCountsOnTheLoginAndTheAddress() throws Exception {
        assertProblem(signIn(username("longa"), "a".repeat(600), CLIENT), 400, "request.credentials_wrong");
        assertThat(guard.failures.keySet()).hasSize(2)
                .anySatisfy(key -> assertThat(key).startsWith("gmshield:guard:sign-in:login:"))
                .anySatisfy(key -> assertThat(key).startsWith("gmshield:guard:sign-in:address:"));
    }

    @Test
    void theFourthResendOfTheHourSendsNothingAndTheThirdLinkStillConfirms() throws Exception {
        String email = address("reenvio");
        HttpResponse<String> answered = signUp(username("reenvio"), email, null);
        String pending = json(answered).path("pending").asString();
        hide(pending);
        for (int i = 2; i <= 3; i++) {
            assertThat(post(SignUpController.RESEND, Map.of("pending", pending), null).statusCode()).isEqualTo(202);
        }
        String third = latestMail(email).path("link").asString().substring("/confirm?token=".length());
        hide(third);
        assertThat(post(SignUpController.RESEND, Map.of("pending", pending), null).statusCode()).isEqualTo(202);
        assertThat(latestMail(email).path("link").asString()).endsWith(third);
        HttpResponse<String> confirmed = post(SignUpController.CONFIRM, Map.of("token", third, "password", PHRASE), null);
        assertThat(confirmed.statusCode()).as(confirmed.body()).isEqualTo(200);
        hide(json(confirmed).path("sessionToken").asString());
    }

    @Test
    void aRecoveryResetLiftsTheLockOfTheAccountAndItsLogins() throws Exception {
        String username = username("solta");
        String email = address("solta");
        activeAccount(username, email);
        for (int i = 1; i <= 5; i++) {
            assertProblem(signIn(username, WRONG_PHRASE, null), 400, "request.credentials_wrong");
            assertProblem(signIn(email, WRONG_PHRASE, null), 400, "request.credentials_wrong");
        }
        assertTooMany(signIn(username, PHRASE, null), "request.too_many_attempts");
        assertThat(recovery(email, null).statusCode()).isEqualTo(202);
        String token = latestMail(email).path("link").asString().substring("/reset-password?token=".length());
        hide(token);
        HttpResponse<String> reset = post(PasswordRecoveryController.RESET, Map.of("token", token, "password", NEW_PHRASE), null);
        assertThat(reset.statusCode()).as(reset.body()).isEqualTo(200);
        hide(json(reset).path("sessionToken").asString());
        assertThat(signIn(username, NEW_PHRASE, null).statusCode()).isEqualTo(200);
        assertThat(signIn(email, NEW_PHRASE, null).statusCode()).isEqualTo(200);
    }

    @Test
    void aHeaderThatIsNotAnIpCountsNoAddress() throws Exception {
        for (String header : new String[] {"not-an-ip", "198.51.100", "localhost", "198.51.100.23, 10.0.0.1", ""}) {
            assertProblem(signIn(username("sem"), WRONG_PHRASE, header), 400, "request.credentials_wrong");
            assertThat(recovery(address("sem"), header).statusCode()).isEqualTo(202);
        }
        assertThat(guard.failures.keySet()).allSatisfy(key -> assertThat(key).startsWith("gmshield:guard:sign-in:login:"));
        assertThat(guard.failures).hasSize(5);
    }

    // --- helpers ---

    /** A 429 with {@code code}, its {@code Retry-After} the same as {@code params.retryAfterSeconds}; answers it. */
    private static long assertTooMany(HttpResponse<String> response, String code) {
        assertProblem(response, 429, code);
        long wait = json(response).path("params").path("retryAfterSeconds").asLong();
        assertThat(wait).isPositive();
        assertThat(response.headers().firstValue("Retry-After")).contains(Long.toString(wait));
        assertThat(response.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        return wait;
    }

    /** A confirmed password account with {@link #PHRASE}; answers its session. */
    private String activeAccount(String username, String email) throws Exception {
        HttpResponse<String> answered = signUp(username, email, null);
        assertThat(answered.statusCode()).as(answered.body()).isEqualTo(202);
        hide(json(answered).path("pending").asString());
        String link = latestMail(email).path("link").asString();
        String token = link.substring("/confirm?token=".length());
        hidden.add(token);
        HttpResponse<String> confirmed = post(SignUpController.CONFIRM, Map.of("token", token, "password", PHRASE), null);
        assertThat(confirmed.statusCode()).as(confirmed.body()).isEqualTo(200);
        String session = json(confirmed).path("sessionToken").asString();
        hidden.add(session);
        return session;
    }

    private HttpResponse<String> signUp(String username, String email, String clientAddress) throws Exception {
        return signUp(username, email, PHRASE, clientAddress);
    }

    private HttpResponse<String> signUp(String username, String email, String password, String clientAddress)
            throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("username", username);
        body.put("email", email);
        body.put("password", password);
        body.put("termsAccepted", true);
        body.put("language", "pt-BR");
        return post(SignUpController.SIGN_UP, body, clientAddress);
    }

    private HttpResponse<String> signIn(String login, String password, String clientAddress) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("login", login);
        body.put("password", password);
        HttpResponse<String> answer = post(SignInController.PASSWORD, body, clientAddress);
        if (answer.statusCode() == 200) {
            hide(json(answer).path("session").path("sessionToken").asString());
        }
        return answer;
    }

    private HttpResponse<String> recovery(String email, String clientAddress) throws Exception {
        return post(PasswordRecoveryController.REQUEST, Map.of("email", email), clientAddress);
    }

    /** Adds a value that must never be logged or kept; an empty one (a field the answer lacks) is no value. */
    private void hide(String value) {
        assertThat(value).isNotBlank();
        hidden.add(value);
    }

    private String address(String prefix) {
        String email = prefix + "-" + UUID.randomUUID().toString().substring(0, 8) + "@example.test";
        hidden.add(email);
        return email;
    }

    private String username(String prefix) {
        String username = prefix + "_" + UUID.randomUUID().toString().substring(0, 8);
        hidden.add(username);
        return username;
    }

    /** The status of the outbox's answer for {@code email}: 404 when nothing was ever mailed to it. */
    private int mailCount(String email) throws Exception {
        return outbox(email).statusCode();
    }

    private JsonNode latestMail(String email) throws Exception {
        HttpResponse<String> response = outbox(email);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return json(response);
    }

    private HttpResponse<String> outbox(String email) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                        + TestModeMailController.LATEST + "?to=" + URLEncoder.encode(email, StandardCharsets.UTF_8)))
                .header("Authorization", "Bearer " + SignInFlowTest.CREDENTIAL).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static void assertProblem(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(json(response).path("code").asString()).isEqualTo(code);
    }

    /** A call with the frontend's credential and, when given, a session token and a client address. */
    private HttpResponse<String> call(String method, String path, String session, Map<String, Object> body,
                                      String clientAddress) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Authorization", "Bearer " + SignInFlowTest.CREDENTIAL);
        if (session != null) {
            request.header("X-Session-Token", session);
        }
        if (clientAddress != null) {
            request.header("X-Client-Address", clientAddress);
        }
        request.header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, Map<String, Object> body, String clientAddress) throws Exception {
        return call("POST", path, null, body, clientAddress);
    }

    private static JsonNode json(HttpResponse<String> response) {
        return JSON.readTree(response.body());
    }
}
