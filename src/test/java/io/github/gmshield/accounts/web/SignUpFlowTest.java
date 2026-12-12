package io.github.gmshield.accounts.web;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.gmshield.accounts.data.AccountConfirmation;
import io.github.gmshield.accounts.data.AccountConfirmationStore;
import io.github.gmshield.accounts.data.AccountRow;
import io.github.gmshield.accounts.data.AccountStore;
import io.github.gmshield.accounts.data.InMemoryAccountConfirmationStore;
import io.github.gmshield.accounts.data.InMemoryAccountStore;
import io.github.gmshield.accounts.data.GuardStore;
import io.github.gmshield.accounts.data.InMemoryGuardStore;
import io.github.gmshield.accounts.data.InMemoryRecoveryStore;
import io.github.gmshield.accounts.data.InMemoryEmailChangeStore;
import io.github.gmshield.accounts.data.EmailChangeStore;
import io.github.gmshield.accounts.data.InMemorySessionStore;
import io.github.gmshield.accounts.data.InMemorySignInAttemptStore;
import io.github.gmshield.accounts.data.InMemorySignUpPendingStore;
import io.github.gmshield.accounts.data.RecoveryStore;
import io.github.gmshield.accounts.data.SessionStore;
import io.github.gmshield.accounts.data.SignInAttemptStore;
import io.github.gmshield.accounts.data.SignUpPendingStore;
import io.github.gmshield.accounts.service.MailStandIn;
import io.github.gmshield.accounts.service.MailTransport;
import io.github.gmshield.accounts.service.SignIn;
import io.github.gmshield.audit.data.AuditRow;
import io.github.gmshield.audit.data.AuditStore;
import io.github.gmshield.audit.data.InMemoryAuditStore;
import io.github.gmshield.library.data.InMemoryLibraryStore;
import io.github.gmshield.library.data.LibraryTestStores;
import io.github.gmshield.shared.service.JsonLineLogFormatter;
import io.github.gmshield.vault.data.DataKeyStore;
import io.github.gmshield.vault.data.InMemoryDataKeyStore;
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
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.mail.MailSendException;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Sign-up with a password, its resend and the confirmation of its address (Story 8.1 parts A and B), as the frontend
 * calls them in test mode: every row of the stories' I/O matrices but the closed switch ({@link SignUpClosedTest}), the
 * seal of a password account, and what the log, the bodies and the stores never hold.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "GMSHIELD_MODE=test")
@ActiveProfiles({"test-mode", "unit"})
class SignUpFlowTest {

    /** The earlier signer's choice in the takeover tests; named without "password" so Gitleaks reads no secret. */
    private static final String INTRUDER_PHRASE = "Senha-Do-Intruso-9";

    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** A password of 16 characters that is not on the breached list. */
    private static final String PASSWORD = "Lanterna-Azul-77";
    /** The address whose mails the test mailer refuses, as Gmail might. */
    private static final String UNDELIVERABLE = "@refused.example.test";

    /**
     * The transport under test mode's mail queue: the outbox, except that mails to {@link #UNDELIVERABLE} fail while
     * {@link #refusing} is set, as Gmail might refuse them.
     */
    static final class RefusingTransport implements MailTransport {
        private final MailStandIn outbox;
        volatile boolean refusing = true;

        RefusingTransport(MailStandIn outbox) {
            this.outbox = outbox;
        }

        @Override
        public void deliver(io.github.gmshield.accounts.service.OutgoingMail mail) {
            if (refusing && mail.to().endsWith(UNDELIVERABLE)) {
                throw new MailSendException("550 refused " + mail.to());
            }
            outbox.deliver(mail);
        }
    }

    @TestConfiguration
    @Import(LibraryTestStores.class)
    static class Stores {
        @Bean
        @Primary
        DataKeyStore inMemoryDataKeys() {
            return new InMemoryDataKeyStore();
        }

        @Bean
        @Primary
        AccountStore inMemoryAccounts() {
            return new InMemoryAccountStore();
        }

        @Bean
        @Primary
        AccountConfirmationStore inMemoryConfirmations() {
            return new InMemoryAccountConfirmationStore();
        }

        @Bean
        @Primary
        SignInAttemptStore inMemoryAttempts() {
            return new InMemorySignInAttemptStore();
        }

        @Bean
        @Primary
        SignUpPendingStore inMemoryPendings(SignInFlowTest.MovableClock clock) {
            return new InMemorySignUpPendingStore(clock);
        }

        @Bean
        @Primary
        RecoveryStore inMemoryRecoveries(SignInFlowTest.MovableClock clock) {
            return new InMemoryRecoveryStore(clock);
        }

        @Bean
        @Primary
        EmailChangeStore inMemoryEmailChanges(SignInFlowTest.MovableClock clock) {
            return new InMemoryEmailChangeStore(clock);
        }

        @Bean
        @Primary
        GuardStore inMemoryGuard(SignInFlowTest.MovableClock clock) {
            return new InMemoryGuardStore(clock);
        }

        @Bean
        @Primary
        SessionStore inMemorySessions(SignInFlowTest.MovableClock clock) {
            return new InMemorySessionStore(clock);
        }

        @Bean
        @Primary
        AuditStore inMemoryAudit() {
            return new InMemoryAuditStore();
        }

        @Bean
        @Primary
        MailTransport refusingTransport(MailStandIn outbox) {
            return new RefusingTransport(outbox);
        }

        @Bean
        SignInFlowTest.MovableClock clock() {
            return new SignInFlowTest.MovableClock();
        }
    }

    @Value("${local.server.port}")
    private int port;

    @Autowired
    private InMemoryAccountStore accounts;

    @Autowired
    private InMemoryAccountConfirmationStore confirmations;

    @Autowired
    private InMemoryLibraryStore library;

    @Autowired
    private InMemorySignUpPendingStore pendings;

    @Autowired
    private InMemoryAuditStore audit;

    @Autowired
    private SignInFlowTest.MovableClock clock;

    @Autowired
    private InMemoryGuardStore guard;

    @Autowired
    private Vault vault;

    @Autowired
    private MailTransport transport;

    private final HttpClient client = HttpClient.newHttpClient();
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
    private final Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
    /** Everything that must never reach the log, a problem body or a stored column in the clear. */
    private final List<String> secrets = new ArrayList<>(List.of(PASSWORD));
    private final List<String> bodies = new ArrayList<>();
    /** The pending tokens answered: in a sign-up's own answer, but never in the log or an audit entry. */
    private final List<String> pendingTokens = new ArrayList<>();

    @BeforeEach
    void captureLog() {
        logged.list = new java.util.concurrent.CopyOnWriteArrayList<>();
        logged.start();
        root.addAppender(logged);
    }

    @AfterEach
    void nothingSecretWasLoggedOrAnswered() {
        ((RefusingTransport) transport).refusing = true;
        root.detachAppender(logged);
        logged.stop();
        JsonLineLogFormatter formatter = new JsonLineLogFormatter();
        String lines = String.join("", logged.list.stream().map(formatter::format).toList());
        for (String secret : secrets) {
            assertThat(lines).as("the log").doesNotContain(secret);
            assertThat(String.join("", bodies)).as("the answers").doesNotContain(secret);
        }
        assertThat(lines).as("the log").doesNotContain("@example.test");
        for (String pending : pendingTokens) {
            assertThat(lines).as("the log").doesNotContain(pending);
            assertThat(pendings.values.toString()).as("the pending store").doesNotContain(pending);
        }
        for (AuditRow row : audit.rows) {
            for (String secret : secrets) {
                assertThat(row.details()).doesNotContain(secret);
            }
            for (String pending : pendingTokens) {
                assertThat(row.details()).doesNotContain(pending);
            }
        }
    }

    @Test
    void signUpIsOpenInTestMode() throws Exception {
        HttpResponse<String> response = get(SignUpController.SIGN_UP, null);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        assertThat(json(response).path("open").asBoolean()).isTrue();
    }

    @Test
    void aNewAddressGetsAnUnconfirmedAccountWhoseLinkSignsInOnce() throws Exception {
        String email = address("nova");
        String username = username("nova");

        HttpResponse<String> answer = signUp(username, email, PASSWORD, "pt-BR");

        assertThat(answer.statusCode()).as(answer.body()).isEqualTo(202);
        assertThat(answer.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        AccountRow row = onlyPasswordAccountOf(email);
        assertPendingFor(answer, row.id());
        assertThat(row.state()).isEqualTo("unconfirmed");
        assertThat(row.confirmed()).isFalse();
        assertThat(row.tier()).isEqualTo("ordinary");
        assertThat(row.sealVersion()).isEqualTo(1);
        assertThat(row.googleId()).isNull();
        assertThat(row.googleIdFingerprint()).isNull();
        assertThat(row.termsVersion()).isEqualTo("2026-12-11");
        // Only an Argon2id hash of the password, never the password.
        assertThat(row.passwordHash()).startsWith("$argon2id$v=19$m=19456,t=2,p=1$").doesNotContain(PASSWORD);
        assertThat(vault.passwordMatches(PASSWORD, row.passwordHash())).isTrue();
        for (byte[] stored : new byte[][] {row.email(), row.username()}) {
            assertThat(new String(stored, StandardCharsets.ISO_8859_1)).doesNotContain(email).doesNotContain(username);
        }
        // Story 10.5: no starter library; its first-run guidance is open.
        assertThat(row.firstRun()).isEqualTo(AccountRow.FIRST_RUN_OPEN);
        assertThat(library.systems.values()).filteredOn(system -> system.ownerId().equals(row.id())).isEmpty();
        assertThat(library.campaigns.values()).filteredOn(campaign -> campaign.ownerId().equals(row.id())).isEmpty();

        JsonNode mail = latestMail(email);
        assertThat(mail.path("kind").asString()).isEqualTo("confirmation");
        assertThat(mail.path("subject").asString()).isEqualTo("Confirme seu endereço no GMshield");
        assertThat(mail.path("text").asString()).contains("Olá, " + username + "!").contains("24 horas")
                .contains("digite a senha");
        String token = token(mail);
        secrets.add(token);
        // Only the link's keyed hash, for 24 hours.
        AccountConfirmation link = confirmations.rows.get(row.id());
        assertThat(link.tokenHash()).isEqualTo(vault.tokenHash("account-confirmation", token));
        assertThat(link.expiresAt()).isEqualTo(clock.instant().plus(Duration.ofHours(24)));

        HttpResponse<String> confirmed = confirm(token);

        assertThat(confirmed.statusCode()).as(confirmed.body()).isEqualTo(200);
        assertThat(confirmed.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        String session = json(confirmed).path("sessionToken").asString();
        secrets.add(session);
        assertThat(json(confirmed).path("expiresInSeconds").asLong()).isEqualTo(604800);
        assertThat(me(session).path("username").asString()).isEqualTo(username);
        AccountRow active = accounts.findById(row.id()).orElseThrow();
        assertThat(active.state()).isEqualTo("active");
        assertThat(active.confirmed()).isTrue();
        assertThat(active.sealVersion()).isEqualTo(2);
        assertThat(active.passwordHash()).isEqualTo(row.passwordHash());
        assertThat(confirmations.rows).doesNotContainKey(row.id());
        assertThat(audit.rows).filteredOn(entry -> entry.action().equals("account.confirmed")
                && row.id().equals(entry.accountId())).singleElement()
                .satisfies(entry -> assertThat(entry.details()).isEqualTo("{\"sealVersion\":2}"));

        // The link works once.
        assertInvalid(confirm(token));
        assertThat(accounts.findById(row.id()).orElseThrow()).isEqualTo(active);
    }

    @Test
    void anAddressOfAnActiveGoogleAccountGetsTheSameAnswerAndAnAccountExistsMail() throws Exception {
        String sub = "google-" + UUID.randomUUID();
        String email = address("google");
        String googleUsername = username("goog");
        secrets.addAll(List.of(sub, googleUsername));
        googleAccount(sub, email, googleUsername);
        int before = accounts.rows.size();

        HttpResponse<String> answer = signUp(username("other"), email.toUpperCase(java.util.Locale.ROOT), PASSWORD, "en");

        assertThat(answer.statusCode()).as(answer.body()).isEqualTo(202);
        assertThat(accounts.rows).hasSize(before);
        assertPendingFor(answer, accounts.findByGoogleIdFingerprint(vault.fingerprint("account", "google_id", sub))
                .orElseThrow().id());
        JsonNode mail = latestMail(email);
        assertThat(mail.path("kind").asString()).isEqualTo("account_exists");
        assertThat(mail.path("subject").asString()).isEqualTo("You already have a GMshield account");
        assertThat(mail.path("text").asString()).contains("signs in with Google").doesNotContain("token");
        assertThat(mail.path("link").isNull()).isTrue();
    }

    @Test
    void anAddressOfAnActivePasswordAccountGetsAnAccountExistsMailThatNamesThePassword() throws Exception {
        String email = address("active");
        String session = signUpAndConfirm(username("act"), email);
        AccountRow row = onlyPasswordAccountOf(email);
        int before = accounts.rows.size();

        HttpResponse<String> answer = signUp(username("again"), email, "Outra-Senha-Longa-1", "pt-BR");

        assertThat(answer.statusCode()).isEqualTo(202);
        assertPendingFor(answer, row.id());
        assertThat(accounts.rows).hasSize(before);
        assertThat(accounts.findById(row.id()).orElseThrow()).isEqualTo(row);
        JsonNode mail = latestMail(email);
        assertThat(mail.path("kind").asString()).isEqualTo("account_exists");
        assertThat(mail.path("text").asString()).contains("entra com uma senha");
        assertThat(me(session).path("id").asString()).isEqualTo(row.id().toString());
    }

    @Test
    void anAddressOfAnUnconfirmedAccountTakesTheTypedUsernameAndPasswordAndOnlyTheOwnersPasswordConfirms()
            throws Exception {
        // Someone signs up first with an address that is not theirs.
        String email = address("pending");
        String attackerUsername = username("first");
        String attackerPassword = INTRUDER_PHRASE;
        secrets.add(attackerPassword);
        assertThat(signUp(attackerUsername, email, attackerPassword, "pt-BR").statusCode()).isEqualTo(202);
        AccountRow row = onlyPasswordAccountOf(email);
        String firstToken = token(latestMail(email));
        secrets.add(firstToken);

        // The owner of the address signs up with their own username and password.
        String ownerUsername = username("second");
        HttpResponse<String> answer = signUp(ownerUsername, email, PASSWORD, "en");

        assertThat(answer.statusCode()).as(answer.body()).isEqualTo(202);
        AccountRow retaken = onlyPasswordAccountOf(email);
        assertThat(retaken.id()).isEqualTo(row.id());
        assertPendingFor(answer, row.id());
        assertThat(retaken.state()).isEqualTo("unconfirmed");
        assertThat(retaken.sealVersion()).isEqualTo(2);
        assertThat(vault.passwordMatches(PASSWORD, retaken.passwordHash())).isTrue();
        assertThat(vault.passwordMatches(attackerPassword, retaken.passwordHash())).isFalse();
        // The first username is free again.
        assertThat(accounts.usernameTaken(vault.fingerprint("account", "username",
                attackerUsername.toLowerCase(java.util.Locale.ROOT)))).isFalse();
        JsonNode mail = latestMail(email);
        assertThat(mail.path("kind").asString()).isEqualTo("confirmation");
        assertThat(mail.path("text").asString()).contains("Hello, " + ownerUsername + "!");
        String freshToken = token(mail);
        secrets.add(freshToken);
        assertThat(freshToken).isNotEqualTo(firstToken);

        // The old link is dead, and the fresh one takes only the owner's password.
        assertInvalid(confirm(firstToken, attackerPassword));
        assertProblem(confirm(freshToken, attackerPassword), 400, "request.password_wrong");
        assertThat(accounts.findById(row.id()).orElseThrow()).isEqualTo(retaken);
        HttpResponse<String> confirmed = confirm(freshToken, PASSWORD);
        assertThat(confirmed.statusCode()).as(confirmed.body()).isEqualTo(200);
        String session = json(confirmed).path("sessionToken").asString();
        secrets.add(session);
        assertThat(me(session).path("username").asString()).isEqualTo(ownerUsername);
        assertThat(accounts.findById(row.id()).orElseThrow().sealVersion()).isEqualTo(3);
    }

    @Test
    void aWrongPasswordAtConfirmationIsRefusedUnderTheFieldAndTheLinkStillWorks() throws Exception {
        String email = address("wrong");
        assertThat(signUp(username("wrong"), email, PASSWORD, "pt-BR").statusCode()).isEqualTo(202);
        AccountRow row = onlyPasswordAccountOf(email);
        String token = token(latestMail(email));
        secrets.add(token);

        for (String wrong : new String[] {"Outra-Senha-Longa-3", "", null}) {
            HttpResponse<String> refused = confirm(token, wrong);
            assertProblem(refused, 400, "request.password_wrong");
            assertThat(json(refused).path("params").isEmpty()).isTrue();
        }

        assertThat(accounts.findById(row.id()).orElseThrow()).isEqualTo(row);
        assertThat(confirmations.rows).containsKey(row.id());
        assertThat(audit.rows).noneMatch(entry -> row.id().equals(entry.accountId()));
        HttpResponse<String> confirmed = confirm(token, PASSWORD);
        assertThat(confirmed.statusCode()).as(confirmed.body()).isEqualTo(200);
        secrets.add(json(confirmed).path("sessionToken").asString());
    }

    @Test
    void aBlankLanguageIsTheDefault() throws Exception {
        String email = address("blank");
        assertThat(signUp(username("blank"), email, PASSWORD, " ").statusCode()).isEqualTo(202);
        assertThat(latestMail(email).path("subject").asString()).isEqualTo("Confirme seu endereço no GMshield");
    }

    @Test
    void aPasswordTypedInAnotherUnicodeFormConfirmsAsTheSamePassword() throws Exception {
        String email = address("nfc");
        String composed = "Caf\u00e9-Lanterna-77";
        String decomposed = "Cafe\u0301-Lanterna-77";
        secrets.addAll(List.of(composed, decomposed));
        assertThat(signUp(username("nfc"), email, composed, "pt-BR").statusCode()).isEqualTo(202);
        String token = token(latestMail(email));
        secrets.add(token);

        HttpResponse<String> confirmed = confirm(token, decomposed);

        assertThat(confirmed.statusCode()).as(confirmed.body()).isEqualTo(200);
        String session = json(confirmed).path("sessionToken").asString();
        secrets.add(session);
        assertThat(me(session).path("id").asString()).isEqualTo(onlyPasswordAccountOf(email).id().toString());
    }

    @Test
    void aPasswordFarLongerThanAnySignUpAcceptsIsWrongAndTheLinkStillWorks() throws Exception {
        String email = address("long");
        assertThat(signUp(username("long"), email, PASSWORD, "pt-BR").statusCode()).isEqualTo(202);
        String token = token(latestMail(email));
        secrets.add(token);

        assertProblem(confirm(token, "x".repeat(513)), 400, "request.password_wrong");

        HttpResponse<String> confirmed = confirm(token, PASSWORD);
        assertThat(confirmed.statusCode()).as(confirmed.body()).isEqualTo(200);
        secrets.add(json(confirmed).path("sessionToken").asString());
    }

    @Test
    void aTakenUsernameWhateverItsCaseIsRefusedOpenlyUnlessItIsTheUnconfirmedAccountsOwnAtThatAddress()
            throws Exception {
        String username = username("taken");
        String email = address("taken");
        assertThat(signUp(username, email, PASSWORD, "pt-BR").statusCode()).isEqualTo(202);
        String otherEmail = address("taken2");
        assertThat(signUp(username("holder"), otherEmail, PASSWORD, "pt-BR").statusCode()).isEqualTo(202);
        String sub = "google-" + UUID.randomUUID();
        String googleUsername = username("goog");
        secrets.add(sub);
        googleAccount(sub, address("gtaken"), googleUsername);
        int before = accounts.rows.size();

        // Held by another account: refused whatever the address, the unconfirmed account's own address included.
        for (String other : new String[] {address("fresh"), otherEmail}) {
            HttpResponse<String> refused = signUp(username.toUpperCase(java.util.Locale.ROOT), other, PASSWORD, "pt-BR");
            assertThat(refused.statusCode()).isEqualTo(409);
            assertThat(json(refused).path("code").asString()).isEqualTo("request.username_taken");
            assertThat(json(refused).path("params").isEmpty()).isTrue();
        }
        assertProblem(signUp(googleUsername, email, PASSWORD, "pt-BR"), 409, "request.username_taken");
        assertThat(accounts.rows).hasSize(before);

        // Held by the unconfirmed account at the typed address: not taken.
        assertProblem(signUp(username.toUpperCase(java.util.Locale.ROOT), email, PASSWORD, "pt-BR"), 202, null);
        assertThat(accounts.rows).hasSize(before);
    }

    @Test
    void anotherSignUpOfTheAddressThatCommitsFirstIsAnsweredAsAKnownAddress() throws Exception {
        // The first sign-up of the address commits between the second one's lookup and its insert.
        String email = address("race");
        assertThat(signUp(username("racer"), email, "Senha-Do-Intruso-8", "pt-BR").statusCode()).isEqualTo(202);
        AccountRow row = onlyPasswordAccountOf(email);
        accounts.hideNextEmailLookup = vault.fingerprint("account", "email", email.toLowerCase(java.util.Locale.ROOT));
        String ownerUsername = username("owner");

        HttpResponse<String> answer = signUp(ownerUsername, email, PASSWORD, "pt-BR");

        assertThat(answer.statusCode()).as(answer.body()).isEqualTo(202);
        assertThat(accounts.hideNextEmailLookup).isNull();
        AccountRow retaken = onlyPasswordAccountOf(email);
        assertThat(retaken.id()).isEqualTo(row.id());
        assertPendingFor(answer, row.id());
        assertThat(vault.passwordMatches(PASSWORD, retaken.passwordHash())).isTrue();
        // The insert that lost created nothing, not even a starter library.
        assertThat(library.systems.values()).filteredOn(system -> !accounts.rows.containsKey(system.ownerId())).isEmpty();
        String token = token(latestMail(email));
        secrets.add(token);
        HttpResponse<String> confirmed = confirm(token, PASSWORD);
        assertThat(confirmed.statusCode()).as(confirmed.body()).isEqualTo(200);
        String session = json(confirmed).path("sessionToken").asString();
        secrets.add(session);
        assertThat(me(session).path("username").asString()).isEqualTo(ownerUsername);
    }

    @Test
    void aWeakPasswordIsRefusedWithItsReason() throws Exception {
        String email = address("weak");
        String username = username("weak");
        int before = accounts.rows.size();

        assertProblem(signUp(username, email, "Lanterna-Az1", "pt-BR"), 202, null);
        assertProblem(signUp(username("w2"), address("weak2"), "Lanterna-Az", "pt-BR"), 400, "request.password_too_short");
        JsonNode tooShort = json(signUp(username("w3"), address("weak3"), "", "pt-BR"));
        assertThat(tooShort.path("code").asString()).isEqualTo("request.password_too_short");
        assertThat(tooShort.path("params").path("min").asInt()).isEqualTo(12);
        // Code points, not UTF-16 units: eleven dice are too short, twelve are enough.
        assertProblem(signUp(username("w4"), address("weak4"), "🎲".repeat(11), "pt-BR"), 400, "request.password_too_short");
        assertProblem(signUp(username("w5"), address("weak5"), "x".repeat(129), "pt-BR"), 400, "request.password_too_long");
        // On the breach list (compared without case) while meeting every other rule.
        assertProblem(signUp(username("w6"), address("weak6"), "G00dpa$$w0rd", "pt-BR"), 400, "request.password_breached");
        assertProblem(signUp(username("w7"), address("weak7"), "g00dPA$$W0RD", "pt-BR"), 400, "request.password_breached");
        assertProblem(signUp(username("w8"), address("weak8"), "🎲".repeat(10) + "A1", "pt-BR"), 202, null);
        // One refusal names every kind lacking, in a fixed order; the length is checked first.
        JsonNode oneMissing = json(signUp(username("w9"), address("weak9"), "dragaoverde-42x", "pt-BR"));
        assertThat(oneMissing.path("code").asString()).isEqualTo("request.password_too_simple");
        assertThat(oneMissing.path("params").toString()).isEqualTo("{\"missing\":[\"uppercase\"]}");
        JsonNode allMissing = json(signUp(username("w10"), address("weak10"), "dragaoverdeazul", "pt-BR"));
        assertThat(allMissing.path("params").toString())
                .isEqualTo("{\"missing\":[\"uppercase\",\"digit\",\"special\"]}");
        assertProblem(signUp(username("w11"), address("weak11"), "Ab1!", "pt-BR"), 400, "request.password_too_short");
        assertProblem(signUp(username("w12"), address("weak12"), "🎲".repeat(12), "pt-BR"), 400,
                "request.password_too_simple");
        // Non-ASCII: É is uppercase, the spaces are special, 7 is a digit.
        assertProblem(signUp(username("w13"), address("weak13"), "Ébano escuro 7", "pt-BR"), 202, null);
        assertThat(accounts.rows).hasSize(before + 3);
    }

    @Test
    void anInvalidUsernameOrAddressOrUntickedTermsIsRefusedInline() throws Exception {
        int before = accounts.rows.size();
        assertProblem(signUp("ab", address("rules"), PASSWORD, "pt-BR"), 400, "request.username_invalid");
        for (String bad : new String[] {"", "no-at-sign", "two@@example.test", "with space@example.test", "@example.test",
                "local@", "a".repeat(250) + "@example.test", "<victim@example.test>", "Victim <victim@example.test>",
                "a,b@example.test", "a;b@example.test", "a:b@example.test", "\"a\"@example.test", "a(b)@example.test",
                "a@[127.0.0.1]", "a\\b@example.test", "a@localhost", "a@example.", "a@.test", "a@example..test",
                "a".repeat(65) + "@example.test"}) {
            assertProblem(signUp(username("rules"), bad, PASSWORD, "pt-BR"), 400, "request.email_invalid");
        }
        Map<String, Object> unticked = body(username("rules"), address("rules"), PASSWORD, "pt-BR");
        unticked.put("termsAccepted", false);
        assertProblem(post(SignUpController.SIGN_UP, unticked), 400, "request.terms_required");
        unticked.remove("termsAccepted");
        assertProblem(post(SignUpController.SIGN_UP, unticked), 400, "request.terms_required");
        assertProblem(signUp(username("rules"), address("rules"), PASSWORD, "fr"), 400, "request.invalid");
        assertThat(accounts.rows).hasSize(before);
    }

    @Test
    void anOlderTermsVersionCreatesNothingAndNoVersionIsTheDraft() throws Exception {
        String email = address("versao");
        int before = accounts.rows.size();
        Map<String, Object> body = body(username("versao"), email, PASSWORD, "pt-BR");
        for (String older : new String[] {SignIn.DRAFT_TERMS_VERSION, "2999-01-01", ""}) {
            body.put("termsVersion", older);
            assertProblem(post(SignUpController.SIGN_UP, body), 409, "request.terms_outdated");
        }
        assertThat(accounts.rows).hasSize(before);
        // Unticked comes first, whatever the version.
        body.put("termsAccepted", false);
        assertProblem(post(SignUpController.SIGN_UP, body), 400, "request.terms_required");
        body.put("termsAccepted", true);

        // A frontend from before contract 1.87.0: the draft, the text it showed.
        body.remove("termsVersion");
        assertThat(post(SignUpController.SIGN_UP, body).statusCode()).isEqualTo(202);
        assertThat(onlyPasswordAccountOf(email).termsVersion()).isEqualTo("2026-11-16-draft");
    }

    @Test
    void anUnconfirmedAccountThatSignsUpAgainRecordsTheTermsShownThen() throws Exception {
        String email = address("renova");
        Map<String, Object> body = body(username("renova"), email, PASSWORD, "pt-BR");
        body.remove("termsVersion");
        assertThat(post(SignUpController.SIGN_UP, body).statusCode()).isEqualTo(202);
        AccountRow first = onlyPasswordAccountOf(email);
        clock.advance(Duration.ofMinutes(5));

        body.put("termsVersion", SignIn.TERMS_VERSION);
        assertThat(post(SignUpController.SIGN_UP, body).statusCode()).isEqualTo(202);

        AccountRow renewed = onlyPasswordAccountOf(email);
        assertThat(renewed.id()).isEqualTo(first.id());
        assertThat(renewed.termsVersion()).isEqualTo("2026-12-11");
        assertThat(renewed.termsAcceptedAt()).isEqualTo(first.termsAcceptedAt().plus(Duration.ofMinutes(5)));
    }

    @Test
    void aMalformedUnknownOrExpiredLinkIsInvalidAndChangesNothing() throws Exception {
        assertInvalid(confirm(null));
        assertInvalid(confirm("short"));
        assertInvalid(confirm("A".repeat(43)));

        String email = address("late");
        assertThat(signUp(username("late"), email, PASSWORD, "pt-BR").statusCode()).isEqualTo(202);
        AccountRow row = onlyPasswordAccountOf(email);
        String token = token(latestMail(email));
        secrets.add(token);
        clock.advance(Duration.ofHours(24));

        assertInvalid(confirm(token));
        assertThat(accounts.findById(row.id()).orElseThrow()).isEqualTo(row);
        assertThat(confirmations.rows).doesNotContainKey(row.id());
        // A new sign-up of the address sends a fresh link, which works.
        assertThat(signUp(username("late2"), email, PASSWORD, "pt-BR").statusCode()).isEqualTo(202);
        String fresh = token(latestMail(email));
        secrets.add(fresh);
        HttpResponse<String> confirmed = confirm(fresh);
        assertThat(confirmed.statusCode()).isEqualTo(200);
        secrets.add(json(confirmed).path("sessionToken").asString());
    }

    @Test
    void aMailThatCannotBeSentGetsTheSameAnswerAndTheSameFormAgainSendsAWorkingLink() throws Exception {
        String email = "gm-" + UUID.randomUUID().toString().substring(0, 8) + UNDELIVERABLE;
        secrets.add(email);
        String username = username("mailfail");

        HttpResponse<String> failed = signUp(username, email, PASSWORD, "pt-BR");

        // Matrix row "Sign-up, mail fails": the answer of any address, and the failure logged by kind only.
        assertThat(failed.statusCode()).as(failed.body()).isEqualTo(202);
        String pending = pendingOf(failed);
        assertThat(pending).isNotBlank();
        assertThat(mailFailures()).containsExactly("confirmation");
        assertNoMailTo(email);
        AccountRow row = onlyPasswordAccountOf(email);
        assertThat(row.state()).isEqualTo("unconfirmed");
        assertThat(confirmations.rows).containsKey(row.id());

        // Gmail answers again, and the visitor sends the same form: not "username taken", a fresh link.
        ((RefusingTransport) transport).refusing = false;
        HttpResponse<String> retried = signUp(username, email, PASSWORD, "pt-BR");

        assertThat(retried.statusCode()).as(retried.body()).isEqualTo(202);
        assertThat(onlyPasswordAccountOf(email).id()).isEqualTo(row.id());
        String token = token(latestMail(email));
        secrets.add(token);
        HttpResponse<String> confirmed = confirm(token, PASSWORD);
        assertThat(confirmed.statusCode()).as(confirmed.body()).isEqualTo(200);
        String session = json(confirmed).path("sessionToken").asString();
        secrets.add(session);
        assertThat(me(session).path("username").asString()).isEqualTo(username);
    }

    @Test
    void aPasswordAccountsSealCoversItsPasswordHash() throws Exception {
        String email = address("seal");
        assertThat(signUp(username("seal"), email, PASSWORD, "pt-BR").statusCode()).isEqualTo(202);
        AccountRow row = onlyPasswordAccountOf(email);
        // Sealed as accounts seals it: the Google fingerprint empty, the password hash appended.
        HexFormat hex = HexFormat.of();
        vault.verifySeal("account", row.id(), row.seal(), "ordinary", "unconfirmed", "",
                hex.formatHex(row.usernameFingerprint()), hex.formatHex(row.emailFingerprint()), "false", "1",
                row.passwordHash());
        String token = token(latestMail(email));
        secrets.add(token);

        // Another password hash, written as a direct database edit would: the account no longer loads.
        accounts.put(new AccountRow(row.id(), row.tier(), row.state(), row.confirmed(), null, null, row.email(),
                row.emailFingerprint(), row.username(), row.usernameFingerprint(), vault.hashPassword("Mudada-Por-Fora-1"),
                row.termsVersion(), row.termsAcceptedAt(), row.sealVersion(), row.seal()));
        HttpResponse<String> tampered = confirm(token);
        assertThat(tampered.statusCode()).isEqualTo(500);
        assertThat(json(tampered).path("code").asString()).isEqualTo("integrity.failed");
        // Without its hash it fails as well, and the failed confirmation left the link (rolled back).
        accounts.put(new AccountRow(row.id(), row.tier(), row.state(), row.confirmed(), null, null, row.email(),
                row.emailFingerprint(), row.username(), row.usernameFingerprint(), null,
                row.termsVersion(), row.termsAcceptedAt(), row.sealVersion(), row.seal()));
        assertThat(confirm(token).statusCode()).isEqualTo(500);
        accounts.put(row);
        HttpResponse<String> confirmed = confirm(token);
        assertThat(confirmed.statusCode()).isEqualTo(200);
        secrets.add(json(confirmed).path("sessionToken").asString());
    }

    @Test
    void anUnconfirmedAccountIsRefusedAtGoogleSignInWithItsOwnCode() throws Exception {
        String sub = "unconfirmed-" + UUID.randomUUID();
        String email = address("unconf");
        String username = username("unconf");
        secrets.addAll(List.of(sub, username));
        googleAccount(sub, email, username);
        AccountRow row = accounts.findByGoogleIdFingerprint(vault.fingerprint("account", "google_id", sub)).orElseThrow();
        HexFormat hex = HexFormat.of();
        AccountRow unconfirmed = row.withState("unconfirmed", false, row.sealVersion(), vault.seal("account", row.id(),
                row.tier(), "unconfirmed", hex.formatHex(row.googleIdFingerprint()), hex.formatHex(row.usernameFingerprint()),
                hex.formatHex(row.emailFingerprint()), "false", Integer.toString(row.sealVersion())));
        accounts.put(unconfirmed);

        JsonNode attempt = json(post(SignInController.START, null));
        String attemptToken = attempt.path("attemptToken").asString();
        secrets.add(attemptToken);
        Map<String, Object> callback = new LinkedHashMap<>();
        callback.put("attemptToken", attemptToken);
        callback.put("state", query(attempt.path("authorizationUrl").asString()).get("state"));
        callback.put("code", "stand-in." + sub + "." + email);

        assertProblem(post(SignInController.CALLBACK, callback), 403, "request.account_unconfirmed");
        assertThat(accounts.findById(row.id()).orElseThrow()).isEqualTo(unconfirmed);
    }

    // --- Story 8.1 part B: "Enviar de novo" ---

    @Test
    void aResendOfAnUnconfirmedSignUpReplacesTheLinkAndKeepsThePendingsLifetime() throws Exception {
        String email = address("resend");
        String username = username("resend");
        HttpResponse<String> answer = signUp(username, email, PASSWORD, "pt-BR");
        AccountRow row = onlyPasswordAccountOf(email);
        String pending = assertPendingFor(answer, row.id());
        String firstToken = token(latestMail(email));
        secrets.add(firstToken);
        clock.advance(Duration.ofMinutes(59));

        HttpResponse<String> resent = resend(pending, "en");

        assertThat(resent.statusCode()).as(resent.body()).isEqualTo(202);
        assertThat(resent.body()).isEmpty();
        assertThat(resent.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        JsonNode mail = latestMail(email);
        assertThat(mail.path("kind").asString()).isEqualTo("confirmation");
        assertThat(mail.path("subject").asString()).isEqualTo("Confirm your address on GMshield");
        assertThat(mail.path("text").asString()).contains("Hello, " + username + "!");
        String freshToken = token(mail);
        secrets.add(freshToken);
        assertThat(freshToken).isNotEqualTo(firstToken);
        AccountConfirmation link = confirmations.rows.get(row.id());
        assertThat(link.tokenHash()).isEqualTo(vault.tokenHash("account-confirmation", freshToken));
        assertThat(link.expiresAt()).isEqualTo(clock.instant().plus(Duration.ofHours(24)));
        // Nothing of the account changed, and the pending still ends one hour after the sign-up: a resend that saved it
        // again at minute 59 would keep it until minute 119.
        assertThat(accounts.findById(row.id()).orElseThrow()).isEqualTo(row);
        clock.advance(Duration.ofMinutes(1));
        assertProblem(resend(pending, "pt-BR"), 400, "request.pending_invalid");

        // The first link is dead, the fresh one confirms.
        assertInvalid(confirm(firstToken));
        HttpResponse<String> confirmed = confirm(freshToken);
        assertThat(confirmed.statusCode()).as(confirmed.body()).isEqualTo(200);
        String session = json(confirmed).path("sessionToken").asString();
        secrets.add(session);
        assertThat(me(session).path("username").asString()).isEqualTo(username);
    }

    @Test
    void aResendWithoutALanguageIsInPortuguese() throws Exception {
        String email = address("resendpt");
        String pending = pendingOf(signUp(username("resendpt"), email, PASSWORD, "en"));
        secrets.add(token(latestMail(email)));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("pending", pending);
        assertThat(post(SignUpController.RESEND, body).statusCode()).isEqualTo(202);
        assertThat(latestMail(email).path("subject").asString()).isEqualTo("Confirme seu endereço no GMshield");
        secrets.add(token(latestMail(email)));
        assertProblem(resend(pending, "fr"), 400, "request.invalid");
    }

    @Test
    void aResendOfAnAccountExistsAnswerSendsThatMailAgain() throws Exception {
        String sub = "google-" + UUID.randomUUID();
        String email = address("resendg");
        String googleUsername = username("rgoog");
        secrets.addAll(List.of(sub, googleUsername));
        googleAccount(sub, email, googleUsername);
        int before = accounts.rows.size();
        String pending = pendingOf(signUp(username("rother"), email, PASSWORD, "pt-BR"));
        // A mail in between, so the newest mail can only be the resend's.
        transport.deliver(new io.github.gmshield.accounts.service.OutgoingMail("marker", email, "marker", "marker", "marker"));
        assertThat(latestMail(email).path("kind").asString()).isEqualTo("marker");

        HttpResponse<String> resent = resend(pending, "en");

        assertThat(resent.statusCode()).as(resent.body()).isEqualTo(202);
        assertThat(resent.body()).isEmpty();
        JsonNode mail = latestMail(email);
        assertThat(mail.path("kind").asString()).isEqualTo("account_exists");
        assertThat(mail.path("subject").asString()).isEqualTo("You already have a GMshield account");
        assertThat(mail.path("text").asString()).contains("signs in with Google");
        assertThat(accounts.rows).hasSize(before);
    }

    @Test
    void aResendAfterTheConfirmationSendsTheAccountExistsMail() throws Exception {
        String email = address("resendc");
        HttpResponse<String> answer = signUp(username("resendc"), email, PASSWORD, "pt-BR");
        String pending = pendingOf(answer);
        String token = token(latestMail(email));
        secrets.add(token);
        HttpResponse<String> confirmed = confirm(token);
        assertThat(confirmed.statusCode()).isEqualTo(200);
        secrets.add(json(confirmed).path("sessionToken").asString());
        AccountRow active = onlyPasswordAccountOf(email);

        HttpResponse<String> resent = resend(pending, "pt-BR");

        assertThat(resent.statusCode()).as(resent.body()).isEqualTo(202);
        JsonNode mail = latestMail(email);
        assertThat(mail.path("kind").asString()).isEqualTo("account_exists");
        assertThat(mail.path("text").asString()).contains("entra com uma senha");
        assertThat(accounts.findById(active.id()).orElseThrow()).isEqualTo(active);
        assertThat(confirmations.rows).doesNotContainKey(active.id());
    }

    @Test
    void aMalformedUnknownOrExpiredPendingOrOneWhoseAccountIsGoneIsInvalid() throws Exception {
        Map<String, Object> missing = new LinkedHashMap<>();
        assertProblem(post(SignUpController.RESEND, missing), 400, "request.pending_invalid");
        for (String bad : new String[] {"", "short", "A".repeat(43), "A".repeat(44)}) {
            HttpResponse<String> refused = resend(bad, "pt-BR");
            assertProblem(refused, 400, "request.pending_invalid");
            assertThat(refused.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
            assertThat(json(refused).path("params").isEmpty()).isTrue();
        }

        String email = address("expired");
        String pending = pendingOf(signUp(username("expired"), email, PASSWORD, "pt-BR"));
        String token = token(latestMail(email));
        secrets.add(token);
        clock.advance(Duration.ofHours(1));
        assertProblem(resend(pending, "pt-BR"), 400, "request.pending_invalid");
        assertThat(latestMail(email).path("link").asString()).endsWith(token);

        String goneEmail = address("gone");
        String gonePending = pendingOf(signUp(username("gone"), goneEmail, PASSWORD, "pt-BR"));
        secrets.add(token(latestMail(goneEmail)));
        accounts.rows.remove(onlyPasswordAccountOf(goneEmail).id());
        assertProblem(resend(gonePending, "pt-BR"), 400, "request.pending_invalid");
    }

    @Test
    void aResendWhoseMailCannotBeSentGetsTheSameAnswer() throws Exception {
        String email = "gm-" + UUID.randomUUID().toString().substring(0, 8) + UNDELIVERABLE;
        secrets.add(email);
        ((RefusingTransport) transport).refusing = false;
        String pending = pendingOf(signUp(username("resendfail"), email, PASSWORD, "pt-BR"));
        secrets.add(token(latestMail(email)));
        ((RefusingTransport) transport).refusing = true;

        HttpResponse<String> refused = resend(pending, "pt-BR");
        assertThat(refused.statusCode()).as(refused.body()).isEqualTo(202);
        assertThat(mailFailures()).containsExactly("confirmation");

        ((RefusingTransport) transport).refusing = false;
        assertThat(resend(pending, "pt-BR").statusCode()).isEqualTo(202);
        String token = token(latestMail(email));
        secrets.add(token);
        HttpResponse<String> confirmed = confirm(token);
        assertThat(confirmed.statusCode()).as(confirmed.body()).isEqualTo(200);
        secrets.add(json(confirmed).path("sessionToken").asString());
    }

    @Test
    void aConfirmationBetweenTheResendsReadAndItsWriteGetsTheAccountExistsMailAndNoLink() throws Exception {
        String email = address("raceconf");
        String pending = pendingOf(signUp(username("raceconf"), email, PASSWORD, "pt-BR"));
        String token = token(latestMail(email));
        secrets.add(token);
        AccountRow row = onlyPasswordAccountOf(email);
        accounts.afterNextFindById = () -> {
            HttpResponse<String> confirmed = unchecked(() -> confirm(token));
            assertThat(confirmed.statusCode()).as(confirmed.body()).isEqualTo(200);
            secrets.add(json(confirmed).path("sessionToken").asString());
        };

        HttpResponse<String> resent = resend(pending, "pt-BR");

        assertThat(resent.statusCode()).as(resent.body()).isEqualTo(202);
        assertThat(accounts.afterNextFindById).isNull();
        assertThat(accounts.findById(row.id()).orElseThrow().state()).isEqualTo("active");
        assertThat(latestMail(email).path("kind").asString()).isEqualTo("account_exists");
        assertThat(confirmations.rows).doesNotContainKey(row.id());
    }

    @Test
    void aRetakeBetweenTheResendsReadAndItsWriteKeepsTheRetakesLinkAndRefusesTheOlderPending() throws Exception {
        String email = address("raceretake");
        String pending = pendingOf(signUp(username("first"), email, INTRUDER_PHRASE, "pt-BR"));
        secrets.addAll(List.of(INTRUDER_PHRASE, token(latestMail(email))));
        AccountRow row = onlyPasswordAccountOf(email);
        String ownerUsername = username("owner");
        accounts.afterNextFindById = () -> pendingOf(unchecked(() -> signUp(ownerUsername, email, PASSWORD, "pt-BR")));

        HttpResponse<String> resent = resend(pending, "pt-BR");

        assertProblem(resent, 400, "request.pending_invalid");
        assertThat(accounts.afterNextFindById).isNull();
        JsonNode mail = latestMail(email);
        assertThat(mail.path("text").asString()).contains("Olá, " + ownerUsername + "!");
        String retakeLink = token(mail);
        secrets.add(retakeLink);
        assertThat(confirmations.rows.get(row.id()).tokenHash()).isEqualTo(vault.tokenHash("account-confirmation", retakeLink));
        HttpResponse<String> confirmed = confirm(retakeLink);
        assertThat(confirmed.statusCode()).as(confirmed.body()).isEqualTo(200);
        String session = json(confirmed).path("sessionToken").asString();
        secrets.add(session);
        assertThat(me(session).path("username").asString()).isEqualTo(ownerUsername);
    }

    @Test
    void anEarlierSignersPendingIsRefusedAfterTheOwnersRetakeAndTheOwnersOwnPendingWorks() throws Exception {
        String email = address("superseded");
        String earlier = pendingOf(signUp(username("first"), email, INTRUDER_PHRASE, "pt-BR"));
        secrets.addAll(List.of(INTRUDER_PHRASE, token(latestMail(email))));
        String ownerUsername = username("owner");
        HttpResponse<String> ownerAnswer = signUp(ownerUsername, email, PASSWORD, "pt-BR");
        AccountRow row = onlyPasswordAccountOf(email);
        String owners = assertPendingFor(ownerAnswer, row.id());
        String ownerLink = token(latestMail(email));
        secrets.add(ownerLink);

        assertProblem(resend(earlier, "pt-BR"), 400, "request.pending_invalid");
        assertThat(confirmations.rows.get(row.id()).tokenHash()).isEqualTo(vault.tokenHash("account-confirmation", ownerLink));

        assertThat(resend(owners, "pt-BR").statusCode()).isEqualTo(202);
        String fresh = token(latestMail(email));
        secrets.add(fresh);
        assertThat(fresh).isNotEqualTo(ownerLink);
        HttpResponse<String> confirmed = confirm(fresh);
        assertThat(confirmed.statusCode()).as(confirmed.body()).isEqualTo(200);
        String session = json(confirmed).path("sessionToken").asString();
        secrets.add(session);
        assertThat(me(session).path("username").asString()).isEqualTo(ownerUsername);
        // Once the account is active, even the earlier pending gets the "account exists" mail, as any address does. The
        // address had its 3 mails of the hour (Story 8.5): its counter is forgotten, as an hour later.
        guard.mails.clear();
        assertThat(resend(earlier, "pt-BR").statusCode()).isEqualTo(202);
        assertThat(latestMail(email).path("kind").asString()).isEqualTo("account_exists");
    }

    @Test
    void aRefusedSignUpHasNoPending() throws Exception {
        int stored = pendings.values.size();
        assertThat(json(signUp("ab", address("nopend"), PASSWORD, "pt-BR")).has("pending")).isFalse();
        assertThat(json(signUp(username("nopend"), address("nopend"), "qwerty123456", "pt-BR")).has("pending")).isFalse();
        assertThat(pendings.values).hasSize(stored);
    }

    // --- helpers ---

    /** An HTTP call made inside a store hook, which cannot throw a checked exception. */
    private interface Call<T> {
        T run() throws Exception;
    }

    private static <T> T unchecked(Call<T> call) {
        try {
            return call.run();
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    /**
     * The pending token of a 202 answer: 32 random bytes, kept only as its keyed hash naming {@code accountId} at its
     * current seal version, for one hour.
     */
    private String assertPendingFor(HttpResponse<String> answer, UUID accountId) {
        assertThat(answer.statusCode()).as(answer.body()).isEqualTo(202);
        JsonNode body = json(answer);
        assertThat(body.size()).as(answer.body()).isEqualTo(1);
        String pending = pendingOf(answer);
        assertThat(pending).matches("[A-Za-z0-9_-]{43}");
        String key = InMemorySignUpPendingStore.key(vault.tokenHash("sign-up-pending", pending));
        assertThat(key).startsWith("gmshield:sign-up:pending:");
        assertThat(pendings.values.get(key)).isEqualTo("{\"accountId\":\"" + accountId + "\",\"sealVersion\":"
                + accounts.findById(accountId).orElseThrow().sealVersion() + "}");
        assertThat(pendings.timesToLive.get(key)).isEqualTo(Duration.ofHours(1));
        return pending;
    }

    private String pendingOf(HttpResponse<String> answer) {
        assertThat(answer.statusCode()).as(answer.body()).isEqualTo(202);
        String pending = json(answer).path("pending").asString();
        pendingTokens.add(pending);
        return pending;
    }

    private HttpResponse<String> resend(String pending, String language) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("pending", pending);
        body.put("language", language);
        HttpResponse<String> response = post(SignUpController.RESEND, body);
        assertThat(response.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        return response;
    }

    private String signUpAndConfirm(String username, String email) throws Exception {
        assertThat(signUp(username, email, PASSWORD, "pt-BR").statusCode()).isEqualTo(202);
        String token = token(latestMail(email));
        secrets.add(token);
        HttpResponse<String> confirmed = confirm(token);
        assertThat(confirmed.statusCode()).as(confirmed.body()).isEqualTo(200);
        String session = json(confirmed).path("sessionToken").asString();
        secrets.add(session);
        return session;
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
                vault.fingerprint("account", "email", email.toLowerCase(java.util.Locale.ROOT))).stream()
                .filter(row -> row.googleIdFingerprint() == null).toList();
        assertThat(rows).hasSize(1);
        return rows.getFirst();
    }

    private String address(String prefix) {
        String email = prefix + "-" + UUID.randomUUID().toString().substring(0, 8) + "@example.test";
        secrets.add(email);
        return email;
    }

    private String username(String prefix) {
        String username = prefix + "_" + UUID.randomUUID().toString().substring(0, 8);
        secrets.add(username);
        return username;
    }

    private static Map<String, Object> body(String username, String email, String password, String language) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("username", username);
        body.put("email", email);
        body.put("password", password);
        body.put("termsAccepted", true);
        body.put("termsVersion", SignIn.TERMS_VERSION);
        body.put("language", language);
        return body;
    }

    private HttpResponse<String> signUp(String username, String email, String password, String language) throws Exception {
        return post(SignUpController.SIGN_UP, body(username, email, password, language));
    }

    private HttpResponse<String> confirm(String token) throws Exception {
        return confirm(token, PASSWORD);
    }

    private HttpResponse<String> confirm(String token, String password) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("token", token);
        body.put("password", password);
        HttpResponse<String> response = post(SignUpController.CONFIRM, body);
        assertThat(response.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        return response;
    }

    /** The kinds of the {@code mail.failed} lines logged so far; the lines carry the kind and failure class only. */
    private List<String> mailFailures() {
        JsonLineLogFormatter formatter = new JsonLineLogFormatter();
        List<String> kinds = new ArrayList<>();
        for (ILoggingEvent event : logged.list) {
            if ("mail.failed".equals(event.getFormattedMessage())) {
                JsonNode line = JSON.readTree(formatter.format(event));
                assertThat(line.path("failure").asString()).isEqualTo("MailSendException");
                kinds.add(line.path("kind").asString());
            }
        }
        return kinds;
    }

    private void assertNoMailTo(String email) throws Exception {
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                        + TestModeMailController.LATEST + "?to=" + URLEncoder.encode(email, StandardCharsets.UTF_8)))
                .header("Authorization", "Bearer " + SignInFlowTest.CREDENTIAL).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(404);
    }

    private JsonNode latestMail(String email) throws Exception {
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                        + TestModeMailController.LATEST + "?to=" + URLEncoder.encode(email, StandardCharsets.UTF_8)))
                .header("Authorization", "Bearer " + SignInFlowTest.CREDENTIAL).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        JsonNode mail = json(response);
        assertThat(mail.path("to").asString()).isEqualToIgnoringCase(email);
        return mail;
    }

    private static String token(JsonNode mail) {
        String link = mail.path("link").asString();
        assertThat(link).matches("/confirm\\?token=[A-Za-z0-9_-]{43}");
        assertThat(mail.path("text").asString()).contains(link);
        return link.substring("/confirm?token=".length());
    }

    private JsonNode me(String session) throws Exception {
        HttpResponse<String> response = get(SessionController.ME, session);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return json(response);
    }

    private static void assertInvalid(HttpResponse<String> response) {
        assertProblem(response, 400, "request.confirmation_invalid");
    }

    private static void assertProblem(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        if (code != null) {
            assertThat(json(response).path("code").asString()).isEqualTo(code);
        }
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
        HttpResponse<String> response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        if (!path.equals(SignInController.START) && !path.equals(SignInController.COMPLETE)
                && !path.equals(SignUpController.CONFIRM)) {
            bodies.add(response.body());
        }
        return response;
    }

    private HttpResponse<String> get(String path, String session) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Authorization", "Bearer " + SignInFlowTest.CREDENTIAL).GET();
        if (session != null) {
            request.header("X-Session-Token", session);
        }
        HttpResponse<String> response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        if (!path.equals(SessionController.ME)) {
            bodies.add(response.body());
        }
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
