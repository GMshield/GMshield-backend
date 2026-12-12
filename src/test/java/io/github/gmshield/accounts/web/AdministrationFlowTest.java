package io.github.gmshield.accounts.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.gmshield.accounts.data.AccountRow;
import io.github.gmshield.accounts.data.InMemoryAccountStore;
import io.github.gmshield.accounts.service.AccountBlocks;
import io.github.gmshield.accounts.service.AutomaticBlock;
import io.github.gmshield.accounts.service.DeletionLedger;
import io.github.gmshield.audit.data.AuditRow;
import io.github.gmshield.audit.data.InMemoryAuditStore;
import io.github.gmshield.library.service.SystemDeletion;
import io.github.gmshield.limits.data.InMemorySettingStore;
import io.github.gmshield.shared.service.JsonLineLogFormatter;
import io.github.gmshield.vault.service.Vault;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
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
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Story 9.1 over HTTP in test mode, with a first administrator's address set: each way an account becomes active or
 * changes its address makes it the administrator, and the audit log's route answers administrators only. Every test
 * starts with no account and no entry.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"GMSHIELD_MODE=test", "gmshield.first-administrator=Dona.Mesa@gmail.com"})
@ActiveProfiles({"test-mode", "unit"})
@Import(SignUpFlowTest.Stores.class)
class AdministrationFlowTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** A low-entropy phrase, so Gitleaks reads no secret. */
    private static final String PHRASE = "Aaaa bbbb ccc1";
    private static final String ADDRESS = "dona.mesa@gmail.com";
    private static final String AUDIT = "/api/v1/administration/audit";
    private static final String ALLOWLIST = "/api/v1/administration/allowlist/";
    private static final String SETTINGS = "/api/v1/administration/settings";
    private static final String BLOCKS = "/api/v1/administration/blocks/";
    private static final String ACCOUNTS = "/api/v1/administration/accounts/";
    private static final String[][] ACTIONS = {{"PUT", BLOCKS}, {"DELETE", BLOCKS}, {"DELETE", ACCOUNTS}};

    @Value("${local.server.port}")
    private int port;
    @Autowired
    private InMemoryAccountStore accounts;
    @Autowired
    private InMemoryAuditStore audit;
    @Autowired
    private InMemorySettingStore changedSettings;
    @Autowired
    private Vault vault;
    @Autowired
    private SignInFlowTest.MovableClock clock;
    @Autowired
    private AccountBlocks blocks;
    @Autowired
    private DeletionLedger ledger;
    @Autowired
    private ConfigurableApplicationContext application;
    /** What a deletion takes from the other modules: their stores are not in this context. */
    @MockitoBean
    private SystemDeletion deletion;

    private final HttpClient client = HttpClient.newHttpClient();
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
    private final Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);

    @AfterEach
    void stopListening() {
        root.detachAppender(logged);
        logged.stop();
    }

    @BeforeEach
    void nobody() {
        logged.list = new CopyOnWriteArrayList<>();
        logged.start();
        root.addAppender(logged);
        accounts.rows.clear();
        audit.rows.clear();
        changedSettings.rows.clear();
        accounts.failingTiers = false;
        audit.failing = false;
        clock.advance(Duration.ofHours(2));
    }

    @Test
    void aFirstGoogleSignInAtTheAddressIsTheAdministratorAtOnceWithoutARenewal() throws Exception {
        String session = google("sub-1", ADDRESS, "dona");

        JsonNode me = json(call("GET", SessionController.ME, session, null), 200);
        assertThat(me.path("administrator").asBoolean()).isTrue();
        assertThat(me.path("administrationNeedsGoogle").asBoolean()).isFalse();
        assertThat(json(call("GET", AccountController.ACCOUNT, session, null), 200).path("tier").asString())
                .isEqualTo("allowlisted");
        assertGrantedOnce();
    }

    @Test
    void aConfirmedAddressIsTheAdministratorWhoAdministersOnlyInASessionSignedInWithGoogle() throws Exception {
        String session = confirmed("dona", ADDRESS);
        String other = confirmed("outra", "outra@example.test");
        UUID donaId = onlyAdministrator();
        UUID outraId = other(donaId);

        // F15: the sign-up confirmation's session is a password session, so the administrator is an ordinary account in it.
        assertSignedIn(session, false, true);
        assertSignedIn(other, false, false);
        assertGrantedOnce();
        long routes = assertNoAdministration(session, outraId);
        assertThat(refusalsForTheSignInMethod()).isEqualTo(routes);
        // An ordinary account is refused as before, and no such line is written for it.
        assertNoAdministration(other, donaId);
        assertThat(refusalsForTheSignInMethod()).isEqualTo(routes);

        // Google at its address links Google to it: in that session it administers.
        String google = callback("sub-c", ADDRESS).path("session").path("sessionToken").asString();
        assertSignedIn(google, true, false);
        assertThat(call("GET", AUDIT, google, null).statusCode()).isEqualTo(200);
        assertThat(call("GET", SETTINGS, google, null).statusCode()).isEqualTo(200);
        // The same account signed in again with its password: still not.
        String password = passwordSession("dona", PHRASE);
        assertSignedIn(password, false, true);
        assertNoAdministration(password, outraId);
        assertThat(accounts.findById(outraId).orElseThrow().state()).isEqualTo("active");
        assertThat(logged.list.stream().map(this::formatted).filter(line -> line.contains("administration.refused")))
                .allSatisfy(line -> assertThat(line).contains("\"accountId\":\"" + donaId + "\"")
                        .doesNotContain(ADDRESS).doesNotContain("dona\""));
    }

    @Test
    void anAdministratorWithoutGoogleCannotMoveToAGoogleAddressToAdministerThroughGoogle() throws Exception {
        String dona = google("sub-f", ADDRESS, "dona");
        UUID donaId = onlyAccount();
        String outra = confirmed("outra", "outra@example.test");
        UUID outraId = other(donaId);
        assertThat(call("PUT", ALLOWLIST + outraId, dona, null).statusCode()).isEqualTo(204);
        String stolen = renewed(outra);
        String attacker = "atacante@gmail.com";

        // F15: with the password alone, the address of an administrator does not move.
        assertThat(json(call("POST", AccountController.EMAIL, stolen, Map.of("email", attacker, "currentPassword", PHRASE)),
                409).path("code").asString()).isEqualTo("request.account_allowlisted");
        assertThat(call("GET", TestModeMailController.LATEST + "?to=" + URLEncoder.encode(attacker, StandardCharsets.UTF_8),
                null, null).statusCode()).isNotEqualTo(200);
        assertThat(logged.list).anyMatch(event -> "email_change.request_refused".equals(event.getFormattedMessage())
                && event.getKeyValuePairs().stream().anyMatch(pair -> "reason".equals(pair.key)
                        && "administrator".equals(pair.value)));
        // Google at that address finds no account to link: a new one would start there, an ordinary one.
        assertThat(callback("sub-attacker", attacker).path("outcome").asString()).isEqualTo("username_required");
        assertSignedIn(stolen, false, true);
        assertThat(json(call("GET", AUDIT, stolen, null), 404).path("code").asString()).isEqualTo("request.not_found");
        assertThat(json(call("GET", AccountController.ACCOUNT, stolen, null), 200).path("email").asString())
                .isEqualTo("outra@example.test");
    }

    @Test
    void aRenewalAndAPasswordChangeKeepTheSignInMethod() throws Exception {
        confirmed("dona", ADDRESS);
        String google = callback("sub-d", ADDRESS).path("session").path("sessionToken").asString();

        String renewed = renewed(google);
        assertSignedIn(renewed, true, false);
        assertThat(call("GET", AUDIT, renewed, null).statusCode()).isEqualTo(200);

        // A change asked from the Google session: the new session is a Google session.
        String changed = changePassword(renewed, PHRASE, "Aaaa bbbb eee1");
        assertSignedIn(changed, true, false);
        assertThat(call("GET", AUDIT, changed, null).statusCode()).isEqualTo(200);
        // A change asked from a password session: a password session.
        String password = passwordSession("dona", "Aaaa bbbb eee1");
        assertThat(json(call("GET", AUDIT, password, null), 404).path("code").asString()).isEqualTo("request.not_found");
        String changedAgain = changePassword(password, "Aaaa bbbb eee1", PHRASE);
        assertSignedIn(changedAgain, false, true);
        assertThat(json(call("GET", AUDIT, changedAgain, null), 404).path("code").asString()).isEqualTo("request.not_found");
    }

    @Test
    void aRecoveryThatConfirmsTheAddressGrants() throws Exception {
        signUp("dona", ADDRESS);
        assertThat(call("POST", "/api/v1/password-recovery", null, Map.of("email", ADDRESS)).statusCode()).isEqualTo(202);

        JsonNode grant = json(call("POST", "/api/v1/password-recovery/reset", null,
                Map.of("token", token(), "password", "Aaaa bbbb ddd1")), 200);

        // F15: a recovery starts a password session.
        assertSignedIn(grant.path("sessionToken").asString(), false, true);
        assertGrantedOnce();
    }

    @Test
    void googleReachingTheUnconfirmedAccountGrants() throws Exception {
        signUp("dona", ADDRESS);

        JsonNode answer = callback("sub-2", ADDRESS);

        assertThat(json(call("GET", SessionController.ME, answer.path("session").path("sessionToken").asString(), null), 200)
                .path("administrator").asBoolean()).isTrue();
        assertGrantedOnce();
    }

    @Test
    void aConfirmedEmailChangeGrantsAndTheSessionRenews() throws Exception {
        String session = confirmed("dona", "antes@example.test");
        assertThat(call("POST", AccountController.EMAIL, session, Map.of("email", ADDRESS, "currentPassword", PHRASE))
                .statusCode()).isBetween(200, 204);
        assertThat(call("POST", AccountController.EMAIL_CONFIRM, null, Map.of("token", token())).statusCode()).isEqualTo(204);

        assertThat(json(call("GET", SessionController.ME, session, null), 401).path("code").asString())
                .isEqualTo("session.renewal_required");
        String renewed = json(call("POST", SessionController.RENEWAL, session, null), 200).path("sessionToken").asString();
        // F15: the renewed session is still the sign-up confirmation's password session.
        assertSignedIn(renewed, false, true);
        assertGrantedOnce();
    }

    @Test
    void aReturningGoogleAccountWhoseAddressChangedGrants() throws Exception {
        google("sub-3", "antes@gmail.com", "dona");
        assertThat(audit.rows).isEmpty();

        JsonNode answer = callback("sub-3", ADDRESS);

        assertThat(json(call("GET", SessionController.ME, answer.path("session").path("sessionToken").asString(), null), 200)
                .path("administrator").asBoolean()).isTrue();
        assertGrantedOnce();
    }

    @Test
    void aFailedGrantLeavesTheSignInWorking() throws Exception {
        accounts.failingTiers = true;

        String session = google("sub-4", ADDRESS, "dona");

        assertThat(json(call("GET", SessionController.ME, session, null), 200).path("administrator").asBoolean()).isFalse();
        assertThat(audit.rows).isEmpty();
    }

    @Test
    void theStartGrantsTheAccountThatAlreadyHasTheAddress() throws Exception {
        UUID dona = eligibleAccountNotYetGranted();

        started();

        assertThat(accounts.findById(dona).orElseThrow().tier()).isEqualTo("allowlisted");
        assertGrantedOnce();
    }

    @Test
    void theStartDeletesAgainWhatTheLedgerListsBeforeItLooksForTheAdministrator() throws Exception {
        UUID dona = eligibleAccountNotYetGranted();
        ledger.pending(dona, Instant.now());
        ledger.confirmed(dona, Instant.now());

        started();

        AccountRow after = accounts.findById(dona).orElseThrow();
        assertThat(after.state()).isEqualTo("deleting");
        assertThat(after.tier()).isEqualTo("ordinary");
        assertThat(audit.rows).noneMatch(entry -> entry.action().equals("account.allowlisted"));
    }

    @Test
    void theAuditLogIsNewestFirstWithUsernamesAndNoAddress() throws Exception {
        String session = google("sub-5", ADDRESS, "dona");
        UUID dona = onlyAccount();
        UUID gone = UUID.randomUUID();
        Instant later = audit.rows.getFirst().at().plusSeconds(60);
        audit.rows.add(row(later, "account.blocked", dona, gone));
        audit.rows.add(row(later, "account.blocked", dona, dona));

        HttpResponse<String> answer = call("GET", AUDIT + "?limit=2", session, null);

        assertThat(answer.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        assertThat(answer.body()).doesNotContainIgnoringCase(ADDRESS).doesNotContain("@");
        JsonNode page = json(answer, 200);
        assertThat(page.path("total").asInt()).isEqualTo(3);
        assertThat(page.path("items").size()).isEqualTo(2);
        JsonNode newest = page.path("items").path(0);
        assertThat(newest.path("id").asString()).isGreaterThan(page.path("items").path(1).path("id").asString());
        JsonNode last = json(call("GET", AUDIT + "?limit=2&offset=2", session, null), 200).path("items").path(0);
        assertThat(last.path("action").asString()).isEqualTo("account.allowlisted");
        assertThat(last.path("actorId").isNull()).isTrue();
        assertThat(last.path("actorUsername").isNull()).isTrue();
        assertThat(last.path("accountId").asString()).isEqualTo(dona.toString());
        assertThat(last.path("accountUsername").asString()).isEqualTo("dona");
        assertThat(last.path("details").path("source").asString()).isEqualTo("installation");
        JsonNode blocked = json(call("GET", AUDIT + "?action=account.blocked", session, null), 200);
        assertThat(blocked.path("total").asInt()).isEqualTo(2);
        for (JsonNode item : blocked.path("items")) {
            assertThat(item.path("actorUsername").asString()).isEqualTo("dona");
            assertThat(item.path("accountUsername").isNull()).isEqualTo(item.path("accountId").asString().equals(gone.toString()));
        }
    }

    @Test
    void theAccountFilterIsAnExactUsernameWhateverItsCaseAndAnUnknownOneIsAnEmptyPage() throws Exception {
        String session = google("sub-6", ADDRESS, "dona");
        audit.rows.add(row(Instant.now(), "account.blocked", null, UUID.randomUUID()));

        assertThat(json(call("GET", AUDIT + "?account=DONA", session, null), 200).path("total").asInt()).isEqualTo(1);
        for (String unknown : new String[] {"don", "ninguem", "", "dona%20x", "a%40b.c"}) {
            JsonNode page = json(call("GET", AUDIT + "?account=" + unknown, session, null), 200);
            assertThat(page.path("total").asInt()).as(unknown).isZero();
            assertThat(page.path("items").size()).as(unknown).isZero();
        }
        assertThat(json(call("GET", AUDIT + "?action=other.unknown", session, null), 200).path("total").asInt()).isZero();
    }

    @Test
    void aBadLimitOffsetOrActionIsRefused() throws Exception {
        String session = google("sub-7", ADDRESS, "dona");

        for (String bad : new String[] {"limit=0", "limit=51", "limit=x", "limit=", "offset=-1", "offset=100001",
            "offset=x", "action=", "action=Block", "action=account", "limit=99999999999"}) {
            assertThat(json(call("GET", AUDIT + "?" + bad, session, null), 400).path("code").asString()).as(bad)
                    .isEqualTo("request.invalid");
        }
        assertThat(call("GET", AUDIT + "?limit=50&offset=100000", session, null).statusCode()).isEqualTo(200);
    }

    @Test
    void anOrdinaryUserGetsWhatAnUnknownAddressGetsWhateverTheRequest() throws Exception {
        String session = confirmed("outra", "outra@example.test");
        JsonNode unknown = json(call("GET", "/api/v1/no-such-address", session, null), 404);

        for (String[] request : new String[][] {{"GET", AUDIT}, {"GET", AUDIT + "?limit=0"}, {"POST", AUDIT},
            {"DELETE", AUDIT}, {"GET", "/api/v1/administration"}, {"GET", "/api/v1/administration/x"}}) {
            HttpResponse<String> answer = call(request[0], request[1], session, null);
            JsonNode body = json(answer, 404);
            assertThat(answer.headers().firstValue("Allow")).as(request[0] + request[1]).isEmpty();
            assertThat(answer.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
            for (String field : unknown.propertyNames()) {
                if (!field.equals("traceId")) {
                    assertThat(body.path(field)).as(field).isEqualTo(unknown.path(field));
                }
            }
        }
    }

    @Test
    void withoutASessionItIsRequired() throws Exception {
        assertThat(json(call("GET", AUDIT, null, null), 401).path("code").asString()).isEqualTo("session.required");
        assertThat(json(call("GET", AUDIT, "A".repeat(43), null), 401).path("code").asString())
                .isEqualTo("session.required");
    }

    @Test
    void anAdministratorHasNoWayToChangeAnEntry() throws Exception {
        String session = google("sub-8", ADDRESS, "dona");

        for (String method : new String[] {"POST", "PUT", "PATCH", "DELETE"}) {
            assertThat(call(method, AUDIT, session, null).statusCode()).as(method).isEqualTo(405);
            assertThat(call(method, AUDIT + "/" + audit.rows.getFirst().id(), session, null).statusCode()).isEqualTo(404);
        }
        assertThat(audit.rows).hasSize(1);
    }

    @Test
    void aTierEditedByHandGivesNoPrivilege() throws Exception {
        String session = confirmed("outra", "outra@example.test");
        AccountRow row = accounts.rows.values().iterator().next();
        accounts.put(row.withTier("allowlisted", row.sealVersion(), row.seal()));

        assertThat(json(call("GET", AUDIT, session, null), 500).path("code").asString()).isEqualTo("integrity.failed");
    }

    @Test
    void whatAUserDoesToTheirOwnAccountNamesThemAsTheActor() throws Exception {
        confirmed("outra", "outra@example.test");

        assertThat(audit.rows).singleElement().satisfies(entry -> {
            assertThat(entry.action()).isEqualTo("account.confirmed");
            assertThat(entry.actorId()).isEqualTo(entry.accountId()).isEqualTo(onlyAccount());
        });
    }

    @Test
    void anAddedAccountRenewsIntoAnAdministratorAndARemovedOneOutOfIt() throws Exception {
        String dona = google("sub-9", ADDRESS, "dona");
        UUID donaId = onlyAccount();
        String outra = google("sub-9b", "outra@gmail.com", "outra");
        UUID outraId = other(donaId);

        HttpResponse<String> added = call("PUT", ALLOWLIST + outraId, dona, null);
        assertThat(added.statusCode()).as(added.body()).isEqualTo(204);
        assertThat(added.body()).isEmpty();
        assertThat(added.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        assertThat(call("PUT", ALLOWLIST + outraId, dona, null).statusCode()).isEqualTo(204);

        assertThat(json(call("GET", AUDIT, outra, null), 401).path("code").asString())
                .isEqualTo("session.renewal_required");
        String renewed = renewed(outra);
        JsonNode entry = json(call("GET", AUDIT + "?account=outra&action=account.allowlisted", renewed, null), 200);
        assertThat(entry.path("total").asInt()).isEqualTo(1);
        assertThat(entry.path("items").path(0).path("actorUsername").asString()).isEqualTo("dona");

        HttpResponse<String> removed = call("DELETE", ALLOWLIST + outraId, dona, null);
        assertThat(removed.statusCode()).as(removed.body()).isEqualTo(204);
        assertThat(removed.body()).isEmpty();
        assertThat(removed.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        assertThat(json(call("GET", SessionController.ME, renewed, null), 401).path("code").asString())
                .isEqualTo("session.renewal_required");
        String ordinary = renewed(renewed);
        assertThat(json(call("GET", SessionController.ME, ordinary, null), 200).path("administrator").asBoolean()).isFalse();
        assertThat(json(call("GET", AUDIT, ordinary, null), 404).path("code").asString()).isEqualTo("request.not_found");
        assertThat(audit.rows.stream().filter(row -> outraId.equals(row.accountId()) && donaId.equals(row.actorId()))
                .map(AuditRow::action)).containsExactly("account.allowlisted", "account.allowlist_removed");
    }

    @Test
    void anAdministratorTakesThemselvesOffWhileAnotherIsLeftAndTheLastOneCannot() throws Exception {
        String dona = google("sub-10", ADDRESS, "dona");
        UUID donaId = onlyAccount();
        String outra = google("sub-10b", "outra@gmail.com", "outra");
        UUID outraId = other(donaId);
        assertThat(json(call("DELETE", ALLOWLIST + donaId, dona, null), 409).path("code").asString())
                .isEqualTo("request.last_administrator");
        assertThat(call("PUT", ALLOWLIST + outraId, dona, null).statusCode()).isEqualTo(204);

        assertThat(call("DELETE", ALLOWLIST + donaId, dona, null).statusCode()).isEqualTo(204);

        assertThat(json(call("GET", AUDIT, dona, null), 401).path("code").asString()).isEqualTo("session.renewal_required");
        assertThat(json(call("GET", AUDIT, renewed(dona), null), 404).path("code").asString())
                .isEqualTo("request.not_found");
        String last = renewed(outra);
        assertThat(json(call("DELETE", ALLOWLIST + outraId, last, null), 409).path("code").asString())
                .isEqualTo("request.last_administrator");
        assertThat(call("GET", AUDIT, last, null).statusCode()).isEqualTo(200);
    }

    @Test
    void theRefusalsOfTheAllowlistHaveTheirProblems() throws Exception {
        String dona = google("sub-11", ADDRESS, "dona");
        UUID donaId = onlyAccount();
        signUp("outra", "outra@example.test");
        UUID outraId = other(donaId);

        for (String method : new String[] {"PUT", "DELETE"}) {
            for (String unknown : new String[] {UUID.randomUUID().toString(), "x", "1-1-1-1-1"}) {
                assertThat(json(call(method, ALLOWLIST + unknown, dona, null), 404).path("code").asString())
                        .as(method + " " + unknown).isEqualTo("request.not_found");
            }
            assertThat(json(call(method, ALLOWLIST + outraId, null, null), 401).path("code").asString())
                    .isEqualTo("session.required");
        }
        assertThat(json(call("PUT", ALLOWLIST + outraId, dona, null), 409).path("code").asString())
                .isEqualTo("request.account_not_eligible");
        AccountRow row = accounts.findById(outraId).orElseThrow();
        AccountRow edited = row.withTier("allowlisted", row.sealVersion(), row.seal());
        accounts.put(edited);
        for (String method : new String[] {"PUT", "DELETE"}) {
            assertThat(json(call(method, ALLOWLIST + outraId, dona, null), 500).path("code").asString())
                    .isEqualTo("integrity.failed");
        }
        assertThat(accounts.findById(outraId)).contains(edited);
        assertGrantedOnce();
    }

    @Test
    void aFailedEntryIsAnErrorAndTheTierStays() throws Exception {
        String dona = google("sub-12", ADDRESS, "dona");
        UUID donaId = onlyAccount();
        confirmed("outra", "outra@example.test");
        UUID outraId = other(donaId);
        AccountRow before = accounts.findById(outraId).orElseThrow();
        audit.failing = true;

        assertThat(call("PUT", ALLOWLIST + outraId, dona, null).statusCode()).isEqualTo(500);

        assertThat(accounts.findById(outraId)).contains(before);
    }

    @Test
    void anOrdinaryUserCannotChangeTheAllowlist() throws Exception {
        google("sub-13", ADDRESS, "dona");
        UUID donaId = onlyAccount();
        String outra = confirmed("outra", "outra@example.test");
        UUID outraId = other(donaId);

        for (String[] request : new String[][] {{"PUT", outraId.toString()}, {"DELETE", donaId.toString()},
            {"PUT", "x"}, {"DELETE", "x"}}) {
            assertThat(json(call(request[0], ALLOWLIST + request[1], outra, null), 404).path("code").asString())
                    .isEqualTo("request.not_found");
        }
        assertThat(accounts.findById(donaId).orElseThrow().tier()).isEqualTo("allowlisted");
        assertThat(accounts.findById(outraId).orElseThrow().tier()).isEqualTo("ordinary");
    }

    @Test
    void aBlockedAccountIsSignedOutAndRefusedUntilItIsUnblockedAndNoOldSessionComesBack() throws Exception {
        String dona = google("sub-20", ADDRESS, "dona");
        UUID donaId = onlyAccount();
        String outra = confirmed("outra", "outra@example.test");
        UUID outraId = other(donaId);

        for (int i = 0; i < 2; i++) {
            done(call("PUT", BLOCKS + outraId, dona, null));
        }

        assertThat(accounts.findById(outraId).orElseThrow().state()).isEqualTo("blocked");
        assertCode(call("GET", SessionController.ME, outra, null), 401, "session.required");
        assertCode(passwordSignIn("outra"), 403, "request.account_blocked");

        for (int i = 0; i < 2; i++) {
            done(call("DELETE", BLOCKS + outraId, dona, null));
        }

        assertCode(call("GET", SessionController.ME, outra, null), 401, "session.required");
        assertCode(call("POST", SessionController.RENEWAL, outra, null), 401, "session.required");
        String again = json(passwordSignIn("outra"), 200).path("session").path("sessionToken").asString();
        assertThat(call("GET", SessionController.ME, again, null).statusCode()).isEqualTo(200);
        assertThat(audit.rows.stream().filter(row -> outraId.equals(row.accountId()) && donaId.equals(row.actorId()))
                .map(AuditRow::action)).containsExactly("account.blocked", "account.unblocked");
    }

    private static final AutomaticBlock.Reason REASON = new AutomaticBlock.Reason("limit", 20,
            List.of(new AutomaticBlock.Event(Instant.parse("2026-12-03T09:00:00Z"), "storage")));

    @Test
    void anAutomaticBlockSaysUntilWhenAndEndsAtASignIn() throws Exception {
        google("sub-31", ADDRESS, "dona");
        UUID donaId = onlyAccount();
        String outra = confirmed("outra", "outra@example.test");
        UUID outraId = other(donaId);
        blocks.blockAutomatically(outraId, REASON);

        assertCode(call("GET", SessionController.ME, outra, null), 401, "session.required");
        JsonNode refused = json(passwordSignIn("outra"), 403);
        assertThat(refused.path("code").asString()).isEqualTo("request.account_blocked");
        String until = refused.path("params").path("until").asString();
        assertThat(Instant.parse(until)).isEqualTo(clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MICROS)
                .plus(Duration.ofHours(24)));

        clock.advance(Duration.ofHours(24));
        String again = json(passwordSignIn("outra"), 200).path("session").path("sessionToken").asString();

        assertThat(call("GET", SessionController.ME, again, null).statusCode()).isEqualTo(200);
        assertCode(call("GET", SessionController.ME, outra, null), 401, "session.required");
    }

    @Test
    void aKeptBlockHasNoUntilAndOnlyAnAdministratorKeepsOne() throws Exception {
        String dona = google("sub-32", ADDRESS, "dona");
        UUID donaId = onlyAccount();
        String outra = confirmed("outra", "outra@example.test");
        UUID outraId = other(donaId);
        assertCode(call("PUT", BLOCKS + donaId + "/permanent", outra, null), 404, "request.not_found");
        assertCode(call("PUT", BLOCKS + outraId + "/permanent", dona, null), 409, "request.account_not_eligible");
        assertCode(call("PUT", BLOCKS + "x/permanent", dona, null), 404, "request.not_found");
        blocks.blockAutomatically(outraId, REASON);

        for (int i = 0; i < 2; i++) {
            done(call("PUT", BLOCKS + outraId + "/permanent", dona, null));
        }

        JsonNode refused = json(passwordSignIn("outra"), 403);
        assertThat(refused.path("code").asString()).isEqualTo("request.account_blocked");
        assertThat(refused.path("params").isEmpty()).isTrue();
        assertThat(audit.rows.stream().filter(row -> outraId.equals(row.accountId())).map(AuditRow::action))
                .containsSubsequence("account.blocked_automatically", "account.block_kept");
        done(call("DELETE", BLOCKS + outraId, dona, null));
        assertThat(passwordSignIn("outra").statusCode()).isEqualTo(200);
    }

    @Test
    void googleSaysUntilWhenAndEndsADueBlock() throws Exception {
        google("sub-33", ADDRESS, "dona");
        UUID donaId = onlyAccount();
        google("sub-34", "outra@gmail.com", "outra");
        blocks.blockAutomatically(other(donaId), REASON);
        JsonNode refused = json(googleSignIn("sub-34", "outra@gmail.com"), 403);
        assertThat(refused.path("params").path("until").asString()).isNotBlank();

        clock.advance(Duration.ofHours(24));

        assertThat(json(googleSignIn("sub-34", "outra@gmail.com"), 200).path("outcome").asString()).isEqualTo("signed_in");
    }

    @Test
    void googleAtThePasswordAccountsAddressSaysUntilWhenOnlyIfItHostsIt() throws Exception {
        google("sub-35", ADDRESS, "dona");
        UUID donaId = onlyAccount();
        confirmed("outra", "outra@gmail.com");
        UUID hosted = other(donaId);
        blocks.blockAutomatically(hosted, REASON);
        assertThat(json(googleSignIn("sub-36", "outra@gmail.com"), 403).path("params").has("until")).isTrue();

        clock.advance(Duration.ofHours(24));
        JsonNode linked = json(googleSignIn("sub-36", "outra@gmail.com"), 200);
        assertThat(linked.path("outcome").asString()).isEqualTo("signed_in");
        JsonNode me = json(call("GET", SessionController.ME, linked.path("session").path("sessionToken").asString(),
                null), 200);
        assertThat(me.path("id").asString()).isEqualTo(hosted.toString());
        assertThat(accounts.rows.get(hosted).googleIdFingerprint()).isNotNull();
        accounts.rows.remove(hosted);

        confirmed("fora", "fora@example.test");
        blocks.blockAutomatically(other(donaId), REASON);
        JsonNode refused = json(googleSignIn("sub-37", "fora@example.test"), 403);
        assertThat(refused.path("code").asString()).isEqualTo("request.account_blocked");
        assertThat(refused.path("params").isEmpty()).isTrue();
    }

    private HttpResponse<String> googleSignIn(String sub, String email) throws Exception {
        Map<String, String> attempt = start();
        return call("POST", SignInController.CALLBACK, null, Map.of("attemptToken", attempt.get("token"), "state",
                attempt.get("state"), "code", "stand-in." + sub + "." + email));
    }

    @Test
    void aBlockedGoogleAccountIsRefusedAtItsSignIn() throws Exception {
        String dona = google("sub-21", ADDRESS, "dona");
        UUID donaId = onlyAccount();
        google("sub-22", "outra@gmail.com", "outra");
        done(call("PUT", BLOCKS + other(donaId), dona, null));

        Map<String, String> attempt = start();
        assertCode(call("POST", SignInController.CALLBACK, null, Map.of("attemptToken", attempt.get("token"), "state",
                attempt.get("state"), "code", "stand-in.sub-22.outra@gmail.com")), 403, "request.account_blocked");
    }

    @Test
    void aDeletedAccountIsDeletingOnceWithTheAdministratorAsTheActor() throws Exception {
        String dona = google("sub-23", ADDRESS, "dona");
        UUID donaId = onlyAccount();
        String outra = confirmed("outra", "outra@example.test");
        UUID outraId = other(donaId);

        for (int i = 0; i < 2; i++) {
            done(call("DELETE", ACCOUNTS + outraId, dona, null));
        }

        assertThat(accounts.findById(outraId).orElseThrow().state()).isEqualTo("deleting");
        assertCode(call("GET", SessionController.ME, outra, null), 401, "session.required");
        assertThat(ledger.entries()).contains(new DeletionLedger.Entry(outraId, true));
        verify(deletion, times(1)).deleteAccount();
        JsonNode entry = json(call("GET", AUDIT + "?action=account.deletion_requested", dona, null), 200);
        assertThat(entry.path("total").asInt()).isEqualTo(1);
        assertThat(entry.path("items").path(0).path("actorUsername").asString()).isEqualTo("dona");
        assertThat(entry.path("items").path(0).path("accountId").asString()).isEqualTo(outraId.toString());
        for (String method : new String[] {"PUT", "DELETE"}) {
            assertCode(call(method, BLOCKS + outraId, dona, null), 409, "request.account_not_eligible");
        }
    }

    @Test
    void anOldSignInDeletesNothingAlsoAfterARenewalAndAFreshOneDoes() throws Exception {
        String dona = google("sub-24", ADDRESS, "dona");
        UUID donaId = onlyAccount();
        signUp("outra", "outra@example.test");
        UUID outraId = other(donaId);
        Map<UUID, AccountRow> before = Map.copyOf(accounts.rows);
        clock.advance(Duration.ofMinutes(11));

        assertCode(call("DELETE", ACCOUNTS + outraId, dona, null), 403, "session.reauthentication_required");
        String renewed = renewed(dona);
        assertCode(call("DELETE", ACCOUNTS + outraId, renewed, null), 403, "session.reauthentication_required");
        assertThat(accounts.rows).isEqualTo(before);
        // A block needs no fresh sign-in, and the session goes on.
        assertCode(call("PUT", BLOCKS + outraId, renewed, null), 409, "request.account_not_eligible");

        String fresh = callback("sub-24", ADDRESS).path("session").path("sessionToken").asString();
        done(call("DELETE", ACCOUNTS + outraId, fresh, null));
        assertThat(accounts.findById(outraId).orElseThrow().state()).isEqualTo("deleting");
    }

    @Test
    void anAdministratorIsNeitherBlockedNorDeletedByAnAdministrator() throws Exception {
        String dona = google("sub-25", ADDRESS, "dona");
        UUID donaId = onlyAccount();
        confirmed("outra", "outra@example.test");
        UUID outraId = other(donaId);
        assertThat(call("PUT", ALLOWLIST + outraId, dona, null).statusCode()).isEqualTo(204);
        Map<UUID, AccountRow> before = Map.copyOf(accounts.rows);

        for (UUID target : List.of(donaId, outraId)) {
            assertCode(call("PUT", BLOCKS + target, dona, null), 409, "request.account_allowlisted");
            assertCode(call("DELETE", ACCOUNTS + target, dona, null), 409, "request.account_allowlisted");
        }

        assertThat(accounts.rows).isEqualTo(before);
    }

    @Test
    void theLastAdministratorCannotDeleteTheirOwnAccountAndOneOfTwoCan() throws Exception {
        String dona = google("sub-26", ADDRESS, "dona");
        UUID donaId = onlyAccount();
        AccountRow before = accounts.findById(donaId).orElseThrow();

        assertCode(call("DELETE", AccountController.ACCOUNT, dona, null), 409, "request.last_administrator");

        assertThat(accounts.findById(donaId)).contains(before);
        assertThat(call("GET", AUDIT, dona, null).statusCode()).isEqualTo(200);
        // F15: the other administrator counts only with Google linked.
        google("sub-26b", "outra@gmail.com", "outra");
        UUID outraId = other(donaId);
        assertThat(call("PUT", ALLOWLIST + outraId, dona, null).statusCode()).isEqualTo(204);
        assertThat(call("DELETE", AccountController.ACCOUNT, dona, null).statusCode()).isEqualTo(204);
        assertThat(accounts.findById(donaId).orElseThrow().state()).isEqualTo("deleting");
        assertThat(accounts.findById(outraId).orElseThrow().tier()).isEqualTo("allowlisted");
    }

    @Test
    void theRefusalsOfTheActionsHaveTheirProblems() throws Exception {
        String dona = google("sub-27", ADDRESS, "dona");
        UUID donaId = onlyAccount();
        signUp("outra", "outra@example.test");
        UUID outraId = other(donaId);

        for (String[] action : ACTIONS) {
            for (String unknown : new String[] {UUID.randomUUID().toString(), "x", "1-1-1-1-1"}) {
                assertCode(call(action[0], action[1] + unknown, dona, null), 404, "request.not_found");
            }
            assertCode(call(action[0], action[1] + outraId, null, null), 401, "session.required");
        }
        for (String method : new String[] {"PUT", "DELETE"}) {
            assertCode(call(method, BLOCKS + outraId, dona, null), 409, "request.account_not_eligible");
        }
        AccountRow row = accounts.findById(outraId).orElseThrow();
        AccountRow edited = row.withState("active", true, row.sealVersion(), row.seal());
        accounts.put(edited);
        for (String[] action : ACTIONS) {
            assertCode(call(action[0], action[1] + outraId, dona, null), 500, "integrity.failed");
        }
        assertThat(accounts.findById(outraId)).contains(edited);
    }

    @Test
    void aFailedEntryLeavesTheState() throws Exception {
        String dona = google("sub-28", ADDRESS, "dona");
        UUID donaId = onlyAccount();
        confirmed("outra", "outra@example.test");
        UUID outraId = other(donaId);
        AccountRow before = accounts.findById(outraId).orElseThrow();
        audit.failing = true;

        assertThat(call("PUT", BLOCKS + outraId, dona, null).statusCode()).isEqualTo(500);
        assertThat(call("DELETE", ACCOUNTS + outraId, dona, null).statusCode()).isEqualTo(500);

        assertThat(accounts.findById(outraId)).contains(before);
        assertThat(ledger.entries()).noneMatch(entry -> entry.accountId().equals(outraId));
    }

    @Test
    void anOrdinaryUserCannotBlockUnblockOrDelete() throws Exception {
        google("sub-29", ADDRESS, "dona");
        UUID donaId = onlyAccount();
        String outra = confirmed("outra", "outra@example.test");
        Map<UUID, AccountRow> before = Map.copyOf(accounts.rows);

        for (String[] action : ACTIONS) {
            for (String target : new String[] {donaId.toString(), other(donaId).toString(), "x"}) {
                assertCode(call(action[0], action[1] + target, outra, null), 404, "request.not_found");
            }
        }
        assertThat(accounts.rows).isEqualTo(before);
    }

    // --- helpers

    private static void done(HttpResponse<String> answer) {
        assertThat(answer.statusCode()).as(answer.body()).isEqualTo(204);
        assertThat(answer.body()).isEmpty();
        assertThat(answer.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
    }

    private static void assertCode(HttpResponse<String> answer, int status, String code) {
        assertThat(json(answer, status).path("code").asString()).isEqualTo(code);
    }

    private HttpResponse<String> passwordSignIn(String login) throws Exception {
        return call("POST", "/api/v1/sign-in/password", null, Map.of("login", login, "password", PHRASE));
    }

    private UUID other(UUID known) {
        assertThat(accounts.rows).hasSize(2);
        return accounts.rows.keySet().stream().filter(id -> !id.equals(known)).findFirst().orElseThrow();
    }

    @Test
    void anAdministratorChangesSettingsFromTheNextRequestOnAndAnotherAccountFindsNothing() throws Exception {
        String dona = google("sub-settings", ADDRESS, "dona");
        String outra = confirmed("outra", "outra@example.test");
        audit.rows.clear();

        JsonNode first = setting(json(call("GET", SETTINGS, dona, null), 200), "questions");
        assertThat(first.path("version").asInt()).isZero();
        assertThat(first.path("value")).isEqualTo(first.path("defaultValue"));
        assertThat(setting(json(call("GET", SETTINGS, dona, null), 200), "spending_ceiling").path("value").isNull()).isTrue();
        Map<String, Object> body = settings("{\"name\":\"questions\",\"value\":0,\"version\":0}");
        for (String method : new String[] {"GET", "PUT"}) {
            assertThat(json(call(method, SETTINGS, outra, method.equals("PUT") ? body : null), 404).path("code").asString())
                    .isEqualTo("request.not_found");
            assertThat(call(method, SETTINGS, null, method.equals("PUT") ? body : null).statusCode()).isEqualTo(401);
        }

        JsonNode after = setting(json(call("PUT", SETTINGS, dona, body), 200), "questions");

        assertThat(after.path("value").asInt()).isZero();
        assertThat(after.path("version").asInt()).isEqualTo(1);
        assertThat(audit.rows).singleElement().satisfies(entry ->
                assertThat(entry.action()).isEqualTo("setting.changed"));
        JsonNode stale = json(call("PUT", SETTINGS, dona, body), 409);
        assertThat(stale.path("code").asString()).isEqualTo("request.stale_version");
        assertThat(stale.path("params").path("setting").asString()).isEqualTo("questions");
    }

    @Test
    void aBodyThatIsNoListOfChangesIsInvalidAndAValueIsToldWithItsReason() throws Exception {
        String dona = google("sub-settings-2", ADDRESS, "dona");
        for (String value : new String[] {"\"60\"", "60.5", "60.0", "1e2", "true", "{}", "[]", "null"}) {
            JsonNode refused = json(call("PUT", SETTINGS, dona,
                    settings("{\"name\":\"pages\",\"value\":" + value + ",\"version\":0}")), 400);
            assertThat(refused.path("code").asString()).isEqualTo("request.invalid");
            assertThat(refused.path("params").path("setting").asString()).as(value).isEqualTo("pages");
            assertThat(refused.path("params").path("reason").asString()).isEqualTo("not_whole");
        }
        for (String change : new String[] {"", "1", "null", "{\"name\":\"spending_ceiling\",\"version\":0}",
            "{\"name\":\"pages\",\"value\":6}", "{\"name\":\"pages\",\"value\":6,\"version\":\"0\"}",
            "{\"name\":1,\"value\":6,\"version\":0}", "{\"name\":\"other\",\"value\":6,\"version\":0}",
            "{\"name\":\"other\",\"value\":\"x\",\"version\":0}"}) {
            assertThat(json(call("PUT", SETTINGS, dona, settings(change)), 400).path("code").asString()).as(change)
                    .isEqualTo("request.invalid");
        }
        assertThat(json(call("PUT", SETTINGS, dona, Map.of()), 400).path("code").asString()).isEqualTo("request.invalid");
        assertThat(audit.rows).noneMatch(entry -> entry.action().equals("setting.changed"));
    }

    private static Map<String, Object> settings(String changes) {
        return Map.of("settings", JSON.readTree("[" + changes + "]"));
    }

    private static JsonNode setting(JsonNode answer, String name) {
        for (JsonNode item : answer.path("settings")) {
            if (item.path("name").asString().equals(name)) {
                return item;
            }
        }
        throw new AssertionError("no setting " + name);
    }

    private String renewed(String session) throws Exception {
        return json(call("POST", SessionController.RENEWAL, session, null), 200).path("sessionToken").asString();
    }

    /** An active account at the address, its grant at sign-in failed; the store works again. */
    private UUID eligibleAccountNotYetGranted() throws Exception {
        accounts.failingTiers = true;
        google("sub-start-" + UUID.randomUUID(), ADDRESS, "dona");
        accounts.failingTiers = false;
        UUID id = onlyAccount();
        AccountRow row = accounts.findById(id).orElseThrow();
        assertThat(row.state()).isEqualTo("active");
        assertThat(row.tier()).isEqualTo("ordinary");
        assertThat(audit.rows).isEmpty();
        return id;
    }

    private void started() {
        application.publishEvent(new ApplicationReadyEvent(new SpringApplication(), new String[0], application,
                Duration.ZERO));
    }

    private void assertGrantedOnce() {
        List<AuditRow> granted = audit.rows.stream().filter(entry -> entry.action().equals("account.allowlisted")).toList();
        assertThat(granted).singleElement().satisfies(entry -> {
            assertThat(entry.actorId()).isNull();
            assertThat(entry.details()).isEqualTo("{\"source\":\"installation\"}");
        });
    }

    private UUID onlyAccount() {
        assertThat(accounts.rows).hasSize(1);
        return accounts.rows.keySet().iterator().next();
    }

    private static AuditRow row(Instant at, String action, UUID actor, UUID account) {
        return new AuditRow(UUID.randomUUID(), at, action, actor, account, "0".repeat(32), "{}");
    }

    private void signUp(String username, String email) throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("username", username);
        body.put("email", email);
        body.put("password", PHRASE);
        body.put("termsAccepted", true);
        body.put("language", "pt-BR");
        assertThat(call("POST", SignUpController.SIGN_UP, null, body).statusCode()).isEqualTo(202);
        lastMailTo = email;
    }

    /** What GET /api/v1/me says of administration in this session (F15). */
    private void assertSignedIn(String session, boolean administrator, boolean administrationNeedsGoogle) throws Exception {
        JsonNode me = json(call("GET", SessionController.ME, session, null), 200);
        assertThat(me.path("administrator").asBoolean()).as("administrator").isEqualTo(administrator);
        assertThat(me.path("administrationNeedsGoogle").asBoolean()).as("administrationNeedsGoogle")
                .isEqualTo(administrationNeedsGoogle);
    }

    /** Every administration route answers this session 404, as an unknown address; answers how many were called. */
    private long assertNoAdministration(String session, UUID target) throws Exception {
        List<String[]> routes = new ArrayList<>(List.of(new String[] {"GET", AUDIT}, new String[] {"GET", SETTINGS},
                new String[] {"PUT", ALLOWLIST + target}, new String[] {"DELETE", ALLOWLIST + target}));
        for (String[] action : ACTIONS) {
            routes.add(new String[] {action[0], action[1] + target});
        }
        for (String[] route : routes) {
            assertThat(json(call(route[0], route[1], session, null), 404).path("code").asString())
                    .as(route[0] + " " + route[1]).isEqualTo("request.not_found");
        }
        return routes.size();
    }

    private long refusalsForTheSignInMethod() {
        return logged.list.stream().filter(event -> "administration.refused".equals(event.getFormattedMessage())
                && event.getKeyValuePairs() != null && event.getKeyValuePairs().stream()
                .anyMatch(pair -> "reason".equals(pair.key) && "sign_in_method".equals(pair.value))).count();
    }

    private String formatted(ILoggingEvent event) {
        return new JsonLineLogFormatter().format(event);
    }

    private UUID onlyAdministrator() {
        List<UUID> administrators = accounts.rows.values().stream().filter(row -> row.tier().equals("allowlisted"))
                .map(AccountRow::id).toList();
        assertThat(administrators).hasSize(1);
        return administrators.getFirst();
    }

    private String passwordSession(String login, String password) throws Exception {
        return json(call("POST", SignInController.PASSWORD, null, Map.of("login", login, "password", password)), 200)
                .path("session").path("sessionToken").asString();
    }

    private String changePassword(String session, String current, String newPassword) throws Exception {
        return json(call("POST", AccountController.PASSWORD, session, Map.of("currentPassword", current,
                "newPassword", newPassword, "language", "pt-BR")), 200).path("sessionToken").asString();
    }

    private String confirmed(String username, String email) throws Exception {
        signUp(username, email);
        return json(call("POST", SignUpController.CONFIRM, null, Map.of("token", token(), "password", PHRASE)), 200)
                .path("sessionToken").asString();
    }

    private String lastMailTo = ADDRESS;

    /** The token of the link in the newest mail: to the last signed-up address, else to the administrator's. */
    private String token() throws Exception {
        List<String> candidates = new ArrayList<>(List.of(ADDRESS, lastMailTo));
        for (String email : candidates) {
            HttpResponse<String> mail = call("GET", TestModeMailController.LATEST + "?to="
                    + URLEncoder.encode(email, StandardCharsets.UTF_8), null, null);
            String link = mail.statusCode() == 200 ? JSON.readTree(mail.body()).path("link").asString() : "";
            if (link.contains("token=") && !used.contains(link)) {
                used.add(link);
                return link.substring(link.indexOf("token=") + 6);
            }
        }
        throw new AssertionError("no fresh link was mailed");
    }

    private static final List<String> used = new ArrayList<>();

    private String google(String sub, String email, String username) throws Exception {
        Map<String, String> attempt = start();
        assertThat(callback(attempt, sub, email).path("outcome").asString()).isEqualTo("username_required");
        return json(call("POST", SignInController.COMPLETE, null, Map.of("attemptToken", attempt.get("token"),
                "username", username, "termsAccepted", true)), 200).path("sessionToken").asString();
    }

    private JsonNode callback(String sub, String email) throws Exception {
        return GoogleSignIns.callback(this::call, sub, email);
    }

    private JsonNode callback(Map<String, String> attempt, String sub, String email) throws Exception {
        return GoogleSignIns.callback(this::call, attempt, sub, email);
    }

    private Map<String, String> start() throws Exception {
        return GoogleSignIns.start(this::call);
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
