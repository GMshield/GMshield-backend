package io.github.gmshield.accounts.web;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.gmshield.accounts.data.AccountRow;
import io.github.gmshield.accounts.data.InMemoryAccountStore;
import io.github.gmshield.accounts.data.InMemoryGuardStore;
import io.github.gmshield.accounts.data.InMemoryIncidentNoticeStore;
import io.github.gmshield.accounts.service.IncidentNotices;
import io.github.gmshield.accounts.service.MailStandIn;
import io.github.gmshield.accounts.service.MailTransport;
import io.github.gmshield.accounts.service.OutgoingMail;
import io.github.gmshield.audit.data.AuditRow;
import io.github.gmshield.audit.data.InMemoryAuditStore;
import io.github.gmshield.library.service.SystemDeletion;
import io.github.gmshield.shared.service.JsonLineLogFormatter;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Story 10.3 over HTTP in test mode: an administrator publishes, mails and withdraws a security-incident notice, every
 * signed-in account reads it, and the rounds of its mails (called here; the schedule is off in the unit tests) go to the
 * outbox in each account's language, within the incident share of the guard's day total, from the stored cursor after a
 * failure, and stop at a withdrawal. Neither the log nor an audit entry ever holds the text or an address.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"GMSHIELD_MODE=test", "gmshield.first-administrator=Dona.Mesa@gmail.com"})
@ActiveProfiles({"test-mode", "unit"})
@Import(SignUpFlowTest.Stores.class)
class IncidentNoticeFlowTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** A low-entropy phrase, so Gitleaks reads no secret. */
    private static final String PHRASE = "Aaaa bbbb ccc1";
    private static final String ADDRESS = "dona.mesa@gmail.com";
    private static final String ADMIN = "/api/v1/administration/incident-notice";
    private static final String SHOWN = IncidentNoticeController.INCIDENT_NOTICE;
    private static final String PT = "Detectamos um acesso indevido em 2026-12-03 & trocamos as chaves <agora>.";
    private static final String EN = "We detected unauthorised access on 2026-12-03 & rotated the keys <now>.";

    @Value("${local.server.port}")
    private int port;
    @Autowired
    private InMemoryAccountStore accounts;
    @Autowired
    private InMemoryAuditStore audit;
    @Autowired
    private InMemoryIncidentNoticeStore stored;
    @Autowired
    private InMemoryGuardStore guard;
    @Autowired
    private MailStandIn outbox;
    @Autowired
    private MailTransport transport;
    @Autowired
    private IncidentNotices notices;
    @Autowired
    private SignInFlowTest.MovableClock clock;
    /** What a deletion takes from the other modules: their stores are not in this context. */
    @MockitoBean
    private SystemDeletion deletion;

    private final HttpClient client = HttpClient.newHttpClient();
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
    private final Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);

    @BeforeEach
    void nobody() {
        accounts.rows.clear();
        audit.rows.clear();
        stored.rows.clear();
        guard.reset();
        ((SignUpFlowTest.RefusingTransport) transport).refusing = false;
        clock.advance(Duration.ofDays(2));
        logged.list = new CopyOnWriteArrayList<>();
        logged.start();
        root.addAppender(logged);
    }

    @AfterEach
    void neitherTheLogNorTheAuditHoldsTheTextOrAnAddress() {
        ((SignUpFlowTest.RefusingTransport) transport).refusing = true;
        root.detachAppender(logged);
        logged.stop();
        JsonLineLogFormatter formatter = new JsonLineLogFormatter();
        String lines = String.join("", logged.list.stream().map(formatter::format).toList());
        assertThat(lines).doesNotContain("acesso indevido").doesNotContain("unauthorised").doesNotContain("@example.test")
                .doesNotContain(ADDRESS);
        for (AuditRow row : audit.rows) {
            assertThat(row.details()).doesNotContain("acesso").doesNotContain("access").doesNotContain("@");
        }
    }

    @Test
    void aPublishedNoticeIsShownToEverySignedInAccountUntilItIsWithdrawn() throws Exception {
        String admin = administrator();
        String other = confirmed("outra", "outra@example.test");
        assertThat(json(call("GET", SHOWN, other, null), 200).path("notice").isNull()).isTrue();
        assertThat(json(call("GET", ADMIN, admin, null), 200).path("notice").isNull()).isTrue();

        JsonNode published = json(call("POST", ADMIN, admin, Map.of("textPtBr", "  " + PT + " ", "textEn", EN)), 201);
        String id = published.path("id").asString();
        assertThat(published.path("textPtBr").asString()).isEqualTo(PT);
        assertThat(published.path("withdrawnAt").isNull()).isTrue();
        assertThat(published.path("mail").isNull()).isTrue();

        HttpResponse<String> read = call("GET", SHOWN, other, null);
        assertThat(read.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        JsonNode shown = json(read, 200).path("notice");
        assertThat(shown.path("id").asString()).isEqualTo(id);
        assertThat(shown.path("textPtBr").asString()).isEqualTo(PT);
        assertThat(shown.path("textEn").asString()).isEqualTo(EN);
        assertThat(Instant.parse(shown.path("publishedAt").asString())).isNotNull();
        assertThat(actions()).containsExactly("incident.published");
        assertThat(entry("incident.published").details()).isEqualTo("{\"mail\":false,\"noticeId\":\"" + id + "\"}");
        assertThat(entry("incident.published").actorId()).isEqualTo(onlyAdministrator());
        assertThat(outbox.latest("outra@example.test").orElseThrow().kind()).isEqualTo(OutgoingMail.CONFIRMATION);

        // One at a time: nothing changes.
        assertThat(json(call("POST", ADMIN, admin, Map.of("textPtBr", "outro", "textEn", "other")), 409)
                .path("code").asString()).isEqualTo("request.notice_published");
        assertThat(stored.rows).hasSize(1);

        assertThat(call("DELETE", ADMIN + "/" + id, admin, null).statusCode()).isEqualTo(204);
        assertThat(json(call("GET", SHOWN, other, null), 200).path("notice").isNull()).isTrue();
        JsonNode last = json(call("GET", ADMIN, admin, null), 200).path("notice");
        assertThat(last.path("id").asString()).isEqualTo(id);
        assertThat(last.path("withdrawnAt").isNull()).isFalse();
        assertThat(entry("incident.withdrawn").details())
                .isEqualTo("{\"mailStopped\":false,\"noticeId\":\"" + id + "\",\"sent\":0}");

        // Withdrawn already: 204, not audited again; nor can it be mailed.
        assertThat(call("DELETE", ADMIN + "/" + id, admin, null).statusCode()).isEqualTo(204);
        assertThat(json(call("POST", ADMIN + "/" + id + "/mail", admin, null), 409).path("code").asString())
                .isEqualTo("request.notice_not_sendable");
        assertThat(actions()).containsExactly("incident.published", "incident.withdrawn");

        // Another one can be published now.
        json(call("POST", ADMIN, admin, Map.of("textPtBr", "Novo aviso", "textEn", "New notice")), 201);
        assertThat(json(call("GET", SHOWN, other, null), 200).path("notice").path("textEn").asString())
                .isEqualTo("New notice");
    }

    @Test
    void eachTextIsOneLineOfOneTo500CharactersAndARefusalNamesTheField() throws Exception {
        String admin = administrator();
        String longest = "a".repeat(500);
        for (String bad : new String[] {"", "   ", "a".repeat(501), "duas\nlinhas", "duas\rlinhas", "duas\u2028linhas",
                "tab\tbad"}) {
            JsonNode refused = json(call("POST", ADMIN, admin, Map.of("textPtBr", bad, "textEn", EN)), 400);
            assertThat(refused.path("code").asString()).isEqualTo("request.invalid");
            assertThat(refused.path("params").path("field").asString()).isEqualTo("textPtBr");
            assertThat(refused.path("params").path("max").asInt()).isEqualTo(500);
        }
        Map<String, Object> noEnglish = new HashMap<>();
        noEnglish.put("textPtBr", PT);
        JsonNode refused = json(call("POST", ADMIN, admin, noEnglish), 400);
        assertThat(refused.path("params").path("field").asString()).isEqualTo("textEn");
        assertThat(stored.rows).isEmpty();
        assertThat(actions()).isEmpty();

        // 500 characters, emoji counted as one each, pass; markup stays text.
        String emoji = "🛡".repeat(500);
        JsonNode published = json(call("POST", ADMIN, admin, Map.of("textPtBr", longest, "textEn", emoji)), 201);
        assertThat(published.path("textEn").asString()).isEqualTo(emoji);
    }

    @Test
    void onlyAdministratorsReachTheAdministrationRoutesAndOnlySignedInAccountsTheNotice() throws Exception {
        String admin = administrator();
        String other = confirmed("outra", "outra@example.test");
        String id = json(call("POST", ADMIN, admin, Map.of("textPtBr", PT, "textEn", EN)), 201).path("id").asString();

        for (String[] route : new String[][] {{"GET", ADMIN}, {"POST", ADMIN}, {"POST", ADMIN + "/" + id + "/mail"},
                {"DELETE", ADMIN + "/" + id}}) {
            Map<String, Object> body = route[0].equals("POST") && route[1].equals(ADMIN)
                    ? Map.of("textPtBr", "x", "textEn", "y") : null;
            assertThat(json(call(route[0], route[1], other, body), 404).path("code").asString())
                    .as(route[0] + " " + route[1]).isEqualTo("request.not_found");
            // F15: the administrator itself, in the session its password started.
            assertThat(json(call(route[0], route[1], administratorByPassword, body), 404).path("code").asString())
                    .as("password " + route[0] + " " + route[1]).isEqualTo("request.not_found");
        }
        assertThat(json(call("GET", SHOWN, null, null), 401).path("code").asString()).isEqualTo("session.required");
        assertThat(json(call("DELETE", ADMIN + "/" + UUID.randomUUID(), admin, null), 404).path("code").asString())
                .isEqualTo("request.not_found");
        assertThat(json(call("POST", ADMIN + "/not-an-id/mail", admin, null), 404).path("code").asString())
                .isEqualTo("request.not_found");
        assertThat(actions()).containsExactly("incident.published");
    }

    @Test
    void theMailGoesToConfirmedAccountsInTheirLanguageOrBothAndKeepsTheTextAsText() throws Exception {
        String admin = administrator();
        confirmed("ana", "ana@example.test");
        confirmed("bea", "bea@example.test");
        String blockedSession = confirmed("caio", "caio@example.test");
        signUp("davi", "davi@example.test");
        language("ana", "pt-BR");
        language("bea", "en");
        block("caio");
        assertThat(blockedSession).isNotEmpty();

        JsonNode published = json(call("POST", ADMIN, admin, Map.of("textPtBr", PT, "textEn", EN, "mail", true)), 201);
        String id = published.path("id").asString();
        assertThat(published.path("mail").path("state").asString()).isEqualTo("sending");
        assertThat(published.path("mail").path("total").asInt()).isEqualTo(4);
        assertThat(actions()).containsExactly("incident.published", "incident.mail_started");
        assertThat(entry("incident.published").details()).isEqualTo("{\"mail\":true,\"noticeId\":\"" + id + "\"}");
        assertThat(entry("incident.mail_started").details()).isEqualTo("{\"noticeId\":\"" + id + "\",\"total\":4}");

        notices.sendRound();

        OutgoingMail portuguese = outbox.latest("ana@example.test").orElseThrow();
        assertThat(portuguese.kind()).isEqualTo(OutgoingMail.INCIDENT);
        assertThat(portuguese.subject()).isEqualTo("Aviso de segurança do GMshield");
        assertThat(portuguese.text()).contains("Olá, ana!").contains(PT).doesNotContain(EN).doesNotContain("Hello");
        OutgoingMail english = outbox.latest("bea@example.test").orElseThrow();
        assertThat(english.subject()).isEqualTo("GMshield security notice");
        assertThat(english.text()).contains("Hello, bea!").contains(EN).doesNotContain(PT);
        assertThat(english.html()).contains("<html lang=\"en\">");
        // No stored language: pt-BR followed by en in one mail.
        OutgoingMail both = outbox.latest(ADDRESS).orElseThrow();
        assertThat(both.subject()).isEqualTo("Aviso de segurança do GMshield / GMshield security notice");
        assertThat(both.text().indexOf(PT)).isPositive().isLessThan(both.text().indexOf(EN));
        assertThat(both.text()).endsWith("GMshield\n");
        // Blocked accounts get it too; an unconfirmed one does not.
        assertThat(outbox.latest("caio@example.test").orElseThrow().kind()).isEqualTo(OutgoingMail.INCIDENT);
        assertThat(outbox.latest("davi@example.test").orElseThrow().kind()).isEqualTo(OutgoingMail.CONFIRMATION);
        // Text, never markup: escaped in the HTML, and no link.
        for (OutgoingMail mail : List.of(portuguese, english, both)) {
            assertThat(mail.html()).doesNotContain("<agora>").doesNotContain("<now>").doesNotContain(" & ")
                    .doesNotContain("href");
            assertThat(mail.text()).doesNotContain("http");
        }
        assertThat(portuguese.html()).contains("trocamos as chaves &lt;agora&gt;.").contains("2026-12-03 &amp; trocamos");

        JsonNode mail = json(call("GET", ADMIN, admin, null), 200).path("notice").path("mail");
        assertThat(mail.path("state").asString()).isEqualTo("finished");
        assertThat(mail.path("sent").asInt()).isEqualTo(4);
        assertThat(mail.path("failed").asInt()).isZero();
        assertThat(mail.path("endedAt").isNull()).isFalse();
        assertThat(entry("incident.mail_finished").details())
                .isEqualTo("{\"failed\":0,\"noticeId\":\"" + id + "\",\"sent\":4,\"total\":4}");
        assertThat(entry("incident.mail_finished").actorId()).isNull();

        // Sent already: not again.
        assertThat(json(call("POST", ADMIN + "/" + id + "/mail", admin, null), 409).path("code").asString())
                .isEqualTo("request.notice_not_sendable");
        notices.sendRound();
        assertThat(incidentMailsSent()).isEqualTo(4);
    }

    @Test
    void sendingWaitsWhileTheIncidentShareIsUsedAndGoesOnWhenTheWindowHasRoom() throws Exception {
        String admin = administrator();
        confirmed("ana", "ana@example.test");
        confirmed("bea", "bea@example.test");
        guard.reset();
        Instant full = clock.instant();
        for (int i = 0; i < 298; i++) {
            guard.day.add(full);
        }
        String id = json(call("POST", ADMIN, admin, Map.of("textPtBr", PT, "textEn", EN)), 201).path("id").asString();
        // Sent later, from the administration page.
        JsonNode started = json(call("POST", ADMIN + "/" + id + "/mail", admin, null), 200);
        assertThat(started.path("mail").path("total").asInt()).isEqualTo(3);

        notices.sendRound();

        JsonNode waiting = json(call("GET", ADMIN, admin, null), 200).path("notice").path("mail");
        assertThat(waiting.path("state").asString()).isEqualTo("waiting");
        assertThat(waiting.path("sent").asInt()).isEqualTo(2);
        assertThat(Instant.parse(waiting.path("continuesBy").asString())).isEqualTo(full.plus(Duration.ofHours(24)));
        assertThat(guard.day).hasSize(300);
        // The mails of accounts still have the rest of the day total (400).
        signUp("caio", "caio@example.test");
        assertThat(outbox.latest("caio@example.test")).isPresent();

        clock.advance(Duration.ofHours(12));
        notices.sendRound();
        assertThat(incidentMailsSent()).isEqualTo(2);

        clock.advance(Duration.ofHours(12));
        notices.sendRound();
        // A day later the session is over: read through the service.
        IncidentNotices.Mail finished = notices.latest().orElseThrow().mail();
        assertThat(finished.state()).isEqualTo("finished");
        assertThat(finished.sent()).isEqualTo(3);
        assertThat(finished.continuesBy()).isNull();
        // The account confirmed after sending started is not a recipient.
        assertThat(outbox.latest("caio@example.test").orElseThrow().kind()).isEqualTo(OutgoingMail.CONFIRMATION);
    }

    @Test
    void afterAFailureMidRoundSendingGoesOnFromTheLastStoredAccountAndNobodyGetsItTwice() throws Exception {
        String admin = administrator();
        confirmed("ana", "ana@example.test");
        confirmed("bea", "bea@example.test");
        guard.incidentFailureIn = 2;
        json(call("POST", ADMIN, admin, Map.of("textPtBr", PT, "textEn", EN, "mail", true)), 201);

        notices.sendRound();

        assertThat(incidentMailsSent()).isEqualTo(1);
        assertThat(logged.list).anyMatch(event -> "incident.mail_round_failed".equals(event.getFormattedMessage()));
        JsonNode mail = json(call("GET", ADMIN, admin, null), 200).path("notice").path("mail");
        assertThat(mail.path("state").asString()).isEqualTo("sending");
        assertThat(mail.path("sent").asInt()).isEqualTo(1);

        notices.sendRound();

        assertThat(incidentMailsSent()).isEqualTo(3);
        for (String to : List.of(ADDRESS, "ana@example.test", "bea@example.test")) {
            assertThat(outbox.latest(to).orElseThrow().kind()).isEqualTo(OutgoingMail.INCIDENT);
        }
        assertThat(json(call("GET", ADMIN, admin, null), 200).path("notice").path("mail").path("sent").asInt())
                .isEqualTo(3);
    }

    @Test
    void aDeliveryThatFailsThreeRoundsCountsAsFailedAndSendingMovesOn() throws Exception {
        String admin = administrator();
        confirmed("falha", "falha@refused.example.test");
        confirmed("ana", "ana@example.test");
        ((SignUpFlowTest.RefusingTransport) transport).refusing = true;
        String id = json(call("POST", ADMIN, admin, Map.of("textPtBr", PT, "textEn", EN, "mail", true)), 201)
                .path("id").asString();
        int counted = guard.day.size();

        // The first failed round waits 5 minutes: the next round, a minute later, hands nothing over.
        notices.sendRound();
        clock.advance(Duration.ofMinutes(1));
        notices.sendRound();
        IncidentNotices.Mail retrying = notices.latest().orElseThrow().mail();
        assertThat(retrying.state()).isEqualTo(IncidentNotices.STATE_WAITING);
        assertThat(retrying.continuesBy()).isAfter(clock.instant());
        assertThat(retrying.sent()).isEqualTo(1);
        assertThat(retrying.failed()).isZero();
        assertThat(failedDeliveries()).isEqualTo(1);
        // The failed mail gave its place in the day back: only the one sent is counted.
        assertThat(guard.day).hasSize(counted + 1);

        // The second failed round waits 30 minutes.
        clock.advance(Duration.ofMinutes(4));
        notices.sendRound();
        assertThat(failedDeliveries()).isEqualTo(2);
        clock.advance(Duration.ofMinutes(29));
        notices.sendRound();
        assertThat(failedDeliveries()).isEqualTo(2);
        assertThat(notices.latest().orElseThrow().mail().state()).isEqualTo(IncidentNotices.STATE_WAITING);

        // The third counts it failed and moves on.
        clock.advance(Duration.ofMinutes(1));
        notices.sendRound();
        notices.sendRound();

        IncidentNotices.Mail finished = notices.latest().orElseThrow().mail();
        assertThat(finished.state()).isEqualTo(IncidentNotices.STATE_FINISHED);
        assertThat(finished.sent()).isEqualTo(2);
        assertThat(finished.failed()).isEqualTo(1);
        assertThat(entry("incident.mail_finished").details())
                .isEqualTo("{\"failed\":1,\"noticeId\":\"" + id + "\",\"sent\":2,\"total\":3}");
        assertThat(failedDeliveries()).isEqualTo(3);
        assertThat(guard.day).hasSize(counted + 2);
    }

    @Test
    void withdrawingMidSendStopsTheMailsNotSentYet() throws Exception {
        String admin = administrator();
        confirmed("ana", "ana@example.test");
        confirmed("bea", "bea@example.test");
        guard.reset();
        for (int i = 0; i < 299; i++) {
            guard.day.add(clock.instant());
        }
        String id = json(call("POST", ADMIN, admin, Map.of("textPtBr", PT, "textEn", EN, "mail", true)), 201)
                .path("id").asString();
        notices.sendRound();
        assertThat(incidentMailsSent()).isEqualTo(1);

        assertThat(call("DELETE", ADMIN + "/" + id, admin, null).statusCode()).isEqualTo(204);

        assertThat(entry("incident.withdrawn").details())
                .isEqualTo("{\"mailStopped\":true,\"noticeId\":\"" + id + "\",\"sent\":1}");
        JsonNode stopped = json(call("GET", ADMIN, admin, null), 200).path("notice").path("mail");
        assertThat(stopped.path("state").asString()).isEqualTo("stopped");
        assertThat(stopped.path("sent").asInt()).isEqualTo(1);
        assertThat(stopped.path("total").asInt()).isEqualTo(3);
        clock.advance(Duration.ofHours(25));
        notices.sendRound();
        assertThat(incidentMailsSent()).isEqualTo(1);
        assertThat(notices.shown()).isEmpty();
    }

    @Test
    void aChangedAddressGetsTheMailAndADeletedAccountIsSkippedNotCounted() throws Exception {
        String admin = administrator();
        confirmed("ana", "ana@example.test");
        String bea = confirmed("bea", "bea@example.test");
        json(call("POST", ADMIN, admin, Map.of("textPtBr", PT, "textEn", EN, "mail", true)), 201);
        accounts.rows.remove(idOf("ana"));
        assertThat(call("POST", AccountController.EMAIL, bea, Map.of("email", "bea.nova@example.test",
                "currentPassword", PHRASE)).statusCode()).isBetween(200, 204);
        assertThat(call("POST", AccountController.EMAIL_CONFIRM, null, Map.of("token", token("bea.nova@example.test")))
                .statusCode()).isEqualTo(204);

        notices.sendRound();

        assertThat(outbox.latest("bea.nova@example.test").orElseThrow().kind()).isEqualTo(OutgoingMail.INCIDENT);
        assertThat(outbox.latest("bea@example.test").orElseThrow().kind()).isEqualTo(OutgoingMail.EMAIL_CHANGED);
        assertThat(outbox.latest("ana@example.test").orElseThrow().kind()).isEqualTo(OutgoingMail.CONFIRMATION);
        JsonNode mail = json(call("GET", ADMIN, admin, null), 200).path("notice").path("mail");
        assertThat(mail.path("state").asString()).isEqualTo("finished");
        assertThat(mail.path("total").asInt()).isEqualTo(3);
        assertThat(mail.path("sent").asInt()).isEqualTo(2);
        assertThat(mail.path("failed").asInt()).isZero();
    }

    @Test
    void anAccountWhoseSealFailsIsSkippedNotCountedAndTheNextOneGetsTheMail() throws Exception {
        String admin = administrator();
        confirmed("ana", "ana@example.test");
        confirmed("bea", "bea@example.test");
        AccountRow ana = accounts.findById(idOf("ana")).orElseThrow();
        // A tier edited by hand: the seal no longer holds.
        accounts.put(ana.withTier("allowlisted", ana.sealVersion(), ana.seal()));
        json(call("POST", ADMIN, admin, Map.of("textPtBr", PT, "textEn", EN, "mail", true)), 201);

        notices.sendRound();

        assertThat(outbox.latest("bea@example.test").orElseThrow().kind()).isEqualTo(OutgoingMail.INCIDENT);
        assertThat(outbox.latest("ana@example.test").orElseThrow().kind()).isEqualTo(OutgoingMail.CONFIRMATION);
        IncidentNotices.Mail mail = notices.latest().orElseThrow().mail();
        assertThat(mail.state()).isEqualTo(IncidentNotices.STATE_FINISHED);
        assertThat(mail.total()).isEqualTo(3);
        assertThat(mail.sent()).isEqualTo(2);
        assertThat(mail.failed()).isZero();
        assertThat(logged.list).anyMatch(event -> "account.recipient_unreadable".equals(event.getFormattedMessage()));
    }

    // --- helpers ---

    private long failedDeliveries() {
        return logged.list.stream().filter(event -> "mail.failed".equals(event.getFormattedMessage())
                && event.getKeyValuePairs() != null && event.getKeyValuePairs().stream()
                .anyMatch(pair -> "kind".equals(pair.key) && OutgoingMail.INCIDENT.equals(pair.value))).count();
    }

    private long incidentMailsSent() {
        return logged.list.stream().filter(event -> "mail.sent".equals(event.getFormattedMessage())
                && event.getKeyValuePairs() != null && event.getKeyValuePairs().stream()
                .anyMatch(pair -> "kind".equals(pair.key) && OutgoingMail.INCIDENT.equals(pair.value))).count();
    }

    private List<String> actions() {
        return audit.rows.stream().map(AuditRow::action).filter(action -> action.startsWith("incident.")).toList();
    }

    private AuditRow entry(String action) {
        return audit.rows.stream().filter(row -> row.action().equals(action)).reduce((first, second) -> second)
                .orElseThrow(() -> new AssertionError("no " + action));
    }

    private UUID onlyAdministrator() {
        return accounts.rows.values().stream().filter(row -> row.tier().equals("allowlisted")).map(AccountRow::id)
                .findFirst().orElseThrow();
    }

    /** The ids of the accounts signed up here, by username. */
    private final Map<String, UUID> ids = new HashMap<>();

    private UUID idOf(String username) {
        UUID id = ids.get(username);
        assertThat(id).as("the account " + username).isNotNull();
        return id;
    }

    private void language(String username, String language) {
        assertThat(accounts.updatePreferences(idOf(username), language, null)).isTrue();
    }

    /** Blocks the account as an administrator does (Story 9.7). */
    private void block(String username) throws Exception {
        String admin = signedIn.get("dona");
        assertThat(call("PUT", "/api/v1/administration/blocks/" + idOf(username), admin, null).statusCode())
                .isEqualTo(204);
        assertThat(accounts.findById(idOf(username)).orElseThrow().state()).isEqualTo("blocked");
    }

    private final Map<String, String> signedIn = new HashMap<>();
    /** The first administrator's session from a password sign-in: it does not administer (F15). */
    private String administratorByPassword;

    private void signUp(String username, String email) throws Exception {
        List<UUID> before = new ArrayList<>(accounts.rows.keySet());
        Map<String, Object> body = new HashMap<>();
        body.put("username", username);
        body.put("email", email);
        body.put("password", PHRASE);
        body.put("termsAccepted", true);
        body.put("language", "pt-BR");
        assertThat(call("POST", SignUpController.SIGN_UP, null, body).statusCode()).isEqualTo(202);
        accounts.rows.keySet().stream().filter(id -> !before.contains(id)).findFirst()
                .ifPresent(id -> ids.put(username, id));
        // Ids sort by the millisecond they were made in.
        Thread.sleep(2);
    }

    private String confirmed(String username, String email) throws Exception {
        signUp(username, email);
        String session = json(call("POST", SignUpController.CONFIRM, null, Map.of("token", token(email),
                "password", PHRASE)), 200).path("sessionToken").asString();
        signedIn.put(username, session);
        return session;
    }

    /**
     * The first administrator, signed up with a password and then signed in with Google, which links Google to it: F15,
     * only a session signed in with Google administers. Also signs it in with its password
     * ({@link #administratorByPassword}).
     */
    private String administrator() throws Exception {
        confirmed("dona", ADDRESS);
        String session = GoogleSignIns.callback(this::call, "sub-dona", ADDRESS).path("session").path("sessionToken")
                .asString();
        signedIn.put("dona", session);
        // After the link (which raised the seal version), a fresh password sign-in of the same account.
        administratorByPassword = json(call("POST", SignInController.PASSWORD, null, Map.of("login", "dona",
                "password", PHRASE)), 200).path("session").path("sessionToken").asString();
        return session;
    }

    /** The token of the link in the newest mail to this address. */
    private String token(String email) {
        String text = outbox.latest(email).orElseThrow().text();
        int start = text.indexOf("token=") + 6;
        int end = start;
        while (end < text.length() && !Character.isWhitespace(text.charAt(end))) {
            end++;
        }
        return java.net.URLDecoder.decode(text.substring(start, end), java.nio.charset.StandardCharsets.UTF_8);
    }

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
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static JsonNode json(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        return JSON.readTree(response.body());
    }
}
