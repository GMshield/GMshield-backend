package io.github.gmshield.accounts.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.gmshield.accounts.data.AccountRow;
import io.github.gmshield.accounts.data.InMemoryAccountActivityStore;
import io.github.gmshield.accounts.data.InMemoryAccountStore;
import io.github.gmshield.accounts.service.AccountBlocks;
import io.github.gmshield.accounts.service.Accounts;
import io.github.gmshield.accounts.service.AutomaticBlock;
import io.github.gmshield.accounts.service.TestAccounts;
import io.github.gmshield.jobs.data.InMemoryJobStorage;
import io.github.gmshield.jobs.data.JobMemoryStores;
import io.github.gmshield.jobs.data.JobRow;
import io.github.gmshield.limits.data.InMemoryLimitStore;
import io.github.gmshield.limits.data.InMemoryLimitStore.AccountDay;
import io.github.gmshield.limits.data.InMemorySettingStore;
import io.github.gmshield.limits.data.InMemoryUsageStore;
import io.github.gmshield.limits.data.InMemoryUsageStore.AccountMonth;
import io.github.gmshield.limits.service.ServerFigures;
import io.github.gmshield.limits.service.StoredBytes;
import io.github.gmshield.limits.service.UsageLimits;
import io.github.gmshield.shared.service.OwnerContext;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Story 9.5 over HTTP in test mode: the accounts and the server as an administrator reads them, what stores an account's
 * last activity, and that both answers hold exactly the fields they may. Every test starts with no account.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"GMSHIELD_MODE=test", "gmshield.first-administrator=dona.mesa@gmail.com"})
@ActiveProfiles({"test-mode", "unit"})
@Import({SignUpFlowTest.Stores.class, JobMemoryStores.class, AdministrationDashboardFlowTest.Usage.class})
class AdministrationDashboardFlowTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String ADDRESS = "dona.mesa@gmail.com";
    private static final String ACCOUNTS = "/api/v1/administration/accounts";
    private static final String SERVER = "/api/v1/administration/server";
    private static final String SPENDING = "/api/v1/spending";

    @TestConfiguration(proxyBeanMethods = false)
    static class Usage {
        @Bean
        @Primary
        InMemoryUsageStore inMemoryUsage() {
            return new InMemoryUsageStore();
        }
    }

    @Value("${local.server.port}")
    private int port;
    @Autowired
    private InMemoryAccountStore accounts;
    @Autowired
    private Accounts accountService;
    @Autowired
    private AccountBlocks blocks;
    @Autowired
    private InMemoryAccountActivityStore activity;
    @Autowired
    private InMemoryLimitStore limits;
    @Autowired
    private InMemorySettingStore settings;
    @Autowired
    private InMemoryUsageStore usage;
    @Autowired
    private InMemoryJobStorage jobs;
    @Autowired
    private SignInFlowTest.MovableClock clock;
    @MockitoBean
    private StoredBytes stored;
    @MockitoSpyBean
    private ServerFigures server;

    private final HttpClient client = HttpClient.newHttpClient();
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
    private final Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);

    @BeforeEach
    void nobody() {
        accounts.rows.clear();
        accounts.created.clear();
        activity.times.clear();
        activity.failing = false;
        usage.accountCosts.clear();
        usage.installationCosts.clear();
        limits.questions.clear();
        jobs.rows.clear();
        logged.list = new java.util.concurrent.CopyOnWriteArrayList<>();
        logged.start();
        root.addAppender(logged);
        when(stored.of(any())).thenReturn(0L);
    }

    @AfterEach
    void stopLog() {
        settings.rows.clear();
        usage.failing = false;
        root.detachAppender(logged);
    }

    @Test
    void everyAccountIsListedNewestFirstWithItsFigures() throws Exception {
        String session = administrator();
        UUID dona = onlyAccount();
        UUID used = ordinary(2);
        UUID fresh = ordinary(3);
        LocalDate today = LocalDate.ofInstant(clock.instant(), UsageLimits.ZONE);
        LocalDate first = today.withDayOfMonth(1);
        limits.questions.put(new AccountDay(used, first), 4);
        if (!today.equals(first)) {
            limits.questions.put(new AccountDay(used, today), 3);
        }
        limits.questions.put(new AccountDay(used, first.minusDays(1)), 50);
        limits.questions.put(new AccountDay(used, first.plusMonths(1)), 50);
        LocalDate month = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC).withDayOfMonth(1);
        usage.accountCosts.put(new AccountMonth(used, month), 9_007_199_254_740_993L);
        usage.accountCosts.put(new AccountMonth(used, month.minusMonths(1)), 5L);
        List<UUID> asOwner = new ArrayList<>();
        when(stored.of(any())).thenAnswer(call -> {
            UUID owner = call.getArgument(0);
            assertThat(OwnerContext.require()).isEqualTo(owner);
            asOwner.add(owner);
            return owner.equals(used) ? 1234L : 0L;
        });

        HttpResponse<String> answer = call("GET", ACCOUNTS, session, null);

        assertThat(answer.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        assertThat(answer.body()).doesNotContain("@");
        JsonNode page = json(answer, 200);
        assertThat(page.propertyNames()).containsExactlyInAnyOrder("items", "total");
        assertThat(page.path("total").asInt()).isEqualTo(3);
        assertThat(ids(page)).containsExactly(fresh, used, dona);
        assertThat(asOwner).containsExactlyInAnyOrder(fresh, used, dona);
        for (JsonNode item : page.path("items")) {
            assertThat(item.propertyNames()).containsExactlyInAnyOrder("id", "username", "tier", "state", "createdAt",
                    "lastActivityAt", "automaticBlock", "storageBytes", "questions", "costNanos");
            assertThat(item.path("automaticBlock").isNull()).isTrue();
        }
        JsonNode busy = page.path("items").path(1);
        assertThat(busy.path("storageBytes").asLong()).isEqualTo(1234);
        assertThat(busy.path("questions").asLong()).isEqualTo(today.equals(first) ? 4 : 7);
        assertThat(busy.path("costNanos").isString()).isTrue();
        assertThat(busy.path("costNanos").asString()).isEqualTo("9007199254740993");
        JsonNode idle = page.path("items").path(0);
        assertThat(idle.path("tier").asString()).isEqualTo("ordinary");
        assertThat(idle.path("state").asString()).isEqualTo("active");
        assertThat(idle.path("createdAt").asString()).isEqualTo("1970-01-01T00:00:03Z");
        assertThat(idle.path("lastActivityAt").isNull()).isTrue();
        assertThat(idle.path("storageBytes").asLong()).isZero();
        assertThat(idle.path("questions").asLong()).isZero();
        assertThat(idle.path("costNanos").asString()).isEqualTo("0");
        JsonNode self = page.path("items").path(2);
        assertThat(self.path("username").asString()).isEqualTo("dona");
        assertThat(self.path("tier").asString()).isEqualTo("allowlisted");
        assertThat(self.path("lastActivityAt").isNull()).isFalse();
        JsonNode second = json(call("GET", ACCOUNTS + "?limit=1&offset=1", session, null), 200);
        assertThat(ids(second)).containsExactly(used);
        assertThat(second.path("total").asInt()).isEqualTo(3);
    }

    @Test
    void theFiltersApplyTogetherAndTheUsernameIsExactWhateverItsCase() throws Exception {
        String session = administrator();
        UUID dona = onlyAccount();
        UUID ordinary = ordinary(2);
        UUID unconfirmed = UUID.randomUUID();
        OwnerContext.runAs(unconfirmed, () -> TestAccounts.unconfirmed(accountService, unconfirmed));

        assertThat(ids(json(call("GET", ACCOUNTS + "?account=DONA", session, null), 200))).containsExactly(dona);
        assertThat(ids(json(call("GET", ACCOUNTS + "?tier=ordinary", session, null), 200)))
                .containsExactlyInAnyOrder(ordinary, unconfirmed);
        assertThat(ids(json(call("GET", ACCOUNTS + "?tier=ordinary&state=unconfirmed", session, null), 200)))
                .containsExactly(unconfirmed);
        assertThat(ids(json(call("GET", ACCOUNTS + "?tier=allowlisted&state=blocked", session, null), 200))).isEmpty();
        assertThat(ids(json(call("GET", ACCOUNTS + "?account=dona&tier=ordinary", session, null), 200))).isEmpty();
        for (String unknown : new String[] {"don", "ninguem", "", "dona%20x", "a%40b.c"}) {
            JsonNode page = json(call("GET", ACCOUNTS + "?account=" + unknown, session, null), 200);
            assertThat(page.path("total").asInt()).as(unknown).isZero();
            assertThat(page.path("items").size()).as(unknown).isZero();
        }
    }

    @Test
    void anAutomaticBlockIsShownUntilItIsMadePermanent() throws Exception {
        String session = administrator();
        UUID dona = onlyAccount();
        UUID outra = ordinary(2);
        blocks.blockAutomatically(outra, new AutomaticBlock.Reason("limit", 20,
                List.of(new AutomaticBlock.Event(Instant.parse("2026-12-03T09:00:00Z"), "storage"))));

        JsonNode item = json(call("GET", ACCOUNTS + "?state=blocked", session, null), 200).path("items").path(0);
        assertThat(item.path("id").asString()).isEqualTo(outra.toString());
        JsonNode block = item.path("automaticBlock");
        assertThat(block.propertyNames()).containsExactlyInAnyOrder("kind", "count", "events", "startedAt", "endsAt");
        assertThat(block.path("kind").asString()).isEqualTo("limit");
        assertThat(block.path("count").asInt()).isEqualTo(20);
        assertThat(Instant.parse(block.path("endsAt").asString()))
                .isEqualTo(Instant.parse(block.path("startedAt").asString()).plus(Duration.ofHours(24)));
        assertThat(block.path("events").path(0).path("at").asString()).isEqualTo("2026-12-03T09:00:00Z");
        assertThat(block.path("events").path(0).path("limit").asString()).isEqualTo("storage");

        blocks.keep(dona, outra);

        JsonNode kept = json(call("GET", ACCOUNTS + "?state=blocked", session, null), 200).path("items").path(0);
        assertThat(kept.path("state").asString()).isEqualTo("blocked");
        assertThat(kept.path("automaticBlock").isNull()).isTrue();
    }

    @Test
    void aBadLimitOffsetTierOrStateIsRefused() throws Exception {
        String session = administrator();

        for (String bad : new String[] {"limit=0", "limit=51", "limit=x", "limit=", "offset=-1", "offset=100001",
            "tier=", "tier=ORDINARY", "tier=admin", "state=", "state=gone", "account=ninguem&state=gone",
            "account=ninguem&limit=0"}) {
            assertThat(json(call("GET", ACCOUNTS + "?" + bad, session, null), 400).path("code").asString()).as(bad)
                    .isEqualTo("request.invalid");
        }
        for (String state : new String[] {"active", "unconfirmed", "blocked", "deleting"}) {
            assertThat(call("GET", ACCOUNTS + "?limit=50&offset=100000&state=" + state, session, null).statusCode())
                    .isEqualTo(200);
        }
    }

    @Test
    void aDeletingAccountHasNoUsernameAndItsNameFindsNothing() throws Exception {
        String session = administrator();
        UUID dona = onlyAccount();
        String name = "Vai_Embora";
        google("sub-going", "vai@example.test", name);
        UUID going = accounts.rows.keySet().stream().filter(id -> !id.equals(dona)).findFirst().orElseThrow();
        assertThat(ids(json(call("GET", ACCOUNTS + "?account=" + name, session, null), 200))).containsExactly(going);
        OwnerContext.runAs(going, () -> TestAccounts.deleting(accountService, going));

        JsonNode item = json(call("GET", ACCOUNTS + "?state=deleting", session, null), 200).path("items").path(0);
        assertThat(item.path("id").asString()).isEqualTo(going.toString());
        assertThat(item.path("username").isNull()).isTrue();
        assertThat(item.path("state").asString()).isEqualTo("deleting");
        assertThat(item.path("tier").asString()).isEqualTo("ordinary");
        assertThat(ids(json(call("GET", ACCOUNTS + "?account=" + name, session, null), 200))).isEmpty();
    }

    @Test
    void aDeletingAccountWhoseKeyIsGoneStillShowsItsTierAndState() throws Exception {
        String session = administrator();
        UUID going = ordinary(2);
        OwnerContext.runAs(going, () -> TestAccounts.deleting(accountService, going));
        AccountRow row = accounts.findById(going).orElseThrow();
        // Not sealed: the seal still holds, and decrypting the username fails.
        accounts.put(row.withCredentials(new byte[] {1}, row.usernameFingerprint(), row.passwordHash(),
                row.termsVersion(), row.termsAcceptedAt(), row.sealVersion(), row.seal()));

        JsonNode item = json(call("GET", ACCOUNTS + "?state=deleting", session, null), 200).path("items").path(0);

        assertThat(item.path("id").asString()).isEqualTo(going.toString());
        assertThat(item.path("username").isNull()).isTrue();
        assertThat(item.path("tier").asString()).isEqualTo("ordinary");
        assertThat(item.path("state").asString()).isEqualTo("deleting");
        assertThat(lines()).doesNotContain("account.list_unreadable");
    }

    @Test
    void aTierEditedByHandKeepsTheRowWithoutNameTierOrState() throws Exception {
        String session = administrator();
        UUID edited = ordinary(2);
        AccountRow row = accounts.findById(edited).orElseThrow();
        accounts.put(row.withTier("allowlisted", row.sealVersion(), row.seal()));

        JsonNode page = json(call("GET", ACCOUNTS, session, null), 200);

        assertThat(page.path("total").asInt()).isEqualTo(2);
        JsonNode item = page.path("items").path(0);
        assertThat(item.path("id").asString()).isEqualTo(edited.toString());
        assertThat(item.path("createdAt").asString()).isEqualTo("1970-01-01T00:00:02Z");
        for (String field : List.of("username", "tier", "state")) {
            assertThat(item.path(field).isNull()).as(field).isTrue();
        }
        assertThat(lines()).contains("account.list_unreadable");
    }

    @Test
    void twoRequestsInAMinuteStoreOneActivityWhateverTheirSessions() throws Exception {
        String one = administrator();
        UUID dona = onlyAccount();
        String two = callback("sub-dona", ADDRESS).path("session").path("sessionToken").asString();
        clock.advance(Duration.ofMinutes(2));
        int before = activity.writes.get();

        me(one);
        me(one);
        me(two);
        assertThat(activity.writes.get()).isEqualTo(before + 1);
        Instant stored = activity.times.get(dona);
        clock.advance(Duration.ofMinutes(1));
        me(two);
        assertThat(activity.writes.get()).isEqualTo(before + 2);
        assertThat(activity.times.get(dona)).isEqualTo(stored.plus(Duration.ofMinutes(1)));
    }

    @Test
    void aRenewalStoresTheActivity() throws Exception {
        String session = administrator();
        UUID dona = onlyAccount();
        clock.advance(Duration.ofMinutes(2));

        assertThat(call("POST", SessionController.RENEWAL, session, null).statusCode()).isEqualTo(200);

        assertThat(activity.times.get(dona)).isEqualTo(clock.instant().truncatedTo(ChronoUnit.MILLIS));
    }

    @Test
    void anActivityThatCannotBeStoredIsLoggedAndTheRequestAndSignInAreServed() throws Exception {
        activity.failing = true;
        String session = administrator();
        clock.advance(Duration.ofMinutes(2));

        me(session);

        assertThat(activity.times).isEmpty();
        assertThat(lines()).contains("account.activity_not_stored");
    }

    @Test
    void theServerIsTheJobsDiskMemoryAndSpending() throws Exception {
        String session = administrator();
        Instant now = clock.instant();
        job("ingestion", "waiting", now);
        job("ingestion", "offered", now);
        job("ingestion", "running", now);
        job("ingestion", "failed", now.minus(Duration.ofDays(7)));
        job("ingestion", "failed", now.minus(Duration.ofDays(7)).minusSeconds(1));
        job("ingestion", "done", now);
        job("interactive", "waiting", now);
        job("interactive", "failed", now);
        LocalDate month = LocalDate.ofInstant(now, ZoneOffset.UTC).withDayOfMonth(1);
        usage.installationCosts.put(month, 2_500_000_000L);
        usage.installationCosts.put(month.minusMonths(1), 7L);
        doReturn(Optional.of(new ServerFigures.Disk(1000, 400, 42))).when(server).disk();
        doReturn(Optional.of(new ServerFigures.Memory(800, 300))).when(server).memory();

        HttpResponse<String> answer = call("GET", SERVER, session, null);

        assertThat(answer.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        assertThat(json(answer, 200)).isEqualTo(JSON.readTree("""
                {"jobs": {"waiting": 2, "running": 1, "failed": 1},
                 "disk": {"totalBytes": 1000, "usedBytes": 400, "usedPercent": 42},
                 "memory": {"totalBytes": 800, "usedBytes": 300}, "costNanos": "2500000000",
                 "spendingCeiling": null, "spendingLevel": "none"}"""));
    }

    @Test
    void aDiskOrMemoryThatCannotBeReadIsNullAndTheRestIsShown() throws Exception {
        String session = administrator();
        doReturn(Optional.empty()).when(server).disk();
        doReturn(Optional.of(new ServerFigures.Memory(800, 300))).when(server).memory();
        JsonNode state = json(call("GET", SERVER, session, null), 200);
        assertThat(state.propertyNames()).containsExactlyInAnyOrder("jobs", "disk", "memory", "costNanos",
                "spendingCeiling", "spendingLevel");
        assertThat(state.path("disk").isNull()).isTrue();
        assertThat(state.path("memory").path("totalBytes").asLong()).isEqualTo(800);
        assertThat(state.path("costNanos").asString()).isEqualTo("0");

        doReturn(Optional.of(new ServerFigures.Disk(1000, 400, 42))).when(server).disk();
        doReturn(Optional.empty()).when(server).memory();
        state = json(call("GET", SERVER, session, null), 200);
        assertThat(state.path("disk").path("usedPercent").asInt()).isEqualTo(42);
        assertThat(state.path("memory").isNull()).isTrue();
    }

    @Test
    void theServerNamesTheCeilingAndItsLevelAndEveryAccountLearnsOnlyWhetherItIsReached() throws Exception {
        String administrator = administrator();
        String ordinary = google("sub-outra", "outra@example.test", "outra");
        LocalDate month = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC).withDayOfMonth(1);
        usage.installationCosts.put(month, 2_500_000_000L);
        String end = month.plusMonths(1) + "T00:00:00Z";
        for (Object[] step : new Object[][] {{null, "none", null}, {1000L, "normal", null}, {312L, "warning", null},
            {250L, "reached", end}, {100L, "reached", end}, {251L, "warning", null}, {null, "none", null}}) {
            settings.set("spending_ceiling", (Long) step[0]);

            JsonNode state = json(call("GET", SERVER, administrator, null), 200);

            assertThat(state.path("costNanos").asString()).isEqualTo("2500000000");
            assertThat(state.path("spendingCeiling").isNull()).isEqualTo(step[0] == null);
            assertThat(state.path("spendingCeiling").asLong(0)).isEqualTo(step[0] == null ? 0L : (Long) step[0]);
            assertThat(state.path("spendingLevel").asString()).isEqualTo(step[1]);
            for (String session : new String[] {administrator, ordinary}) {
                HttpResponse<String> answer = call("GET", SPENDING, session, null);
                assertThat(answer.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
                assertThat(json(answer, 200)).isEqualTo(JSON.readTree("{\"ceilingReachedUntil\": "
                        + (step[2] == null ? "null" : "\"" + step[2] + "\"") + "}"));
            }
        }
    }

    @Test
    void theSpendingNeedsASessionAndAFailedReadIsAnError() throws Exception {
        assertThat(json(call("GET", SPENDING, null, null), 401).path("code").asString()).isEqualTo("session.required");
        String session = google("sub-outra", "outra@example.test", "outra");
        usage.failing = true;
        assertThat(call("GET", SPENDING, session, null).statusCode()).isEqualTo(500);
    }

    @Test
    void anOrdinaryUserGetsNotFoundAndNobodySignedInMustSignIn() throws Exception {
        String session = google("sub-outra", "outra@example.test", "outra");

        for (String path : new String[] {ACCOUNTS, ACCOUNTS + "?limit=0", SERVER}) {
            HttpResponse<String> answer = call("GET", path, session, null);
            assertThat(json(answer, 404).path("code").asString()).as(path).isEqualTo("request.not_found");
            assertThat(answer.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
            assertThat(json(call("GET", path, null, null), 401).path("code").asString()).isEqualTo("session.required");
        }
    }

    // --- helpers

    private String administrator() throws Exception {
        return google("sub-dona", ADDRESS, "dona");
    }

    private UUID onlyAccount() {
        assertThat(accounts.rows).hasSize(1);
        return accounts.rows.keySet().iterator().next();
    }

    /** A new ordinary account, created this many seconds after the epoch. */
    private UUID ordinary(long second) {
        UUID id = TestAccounts.ordinary(accountService);
        accounts.created.put(id, Instant.ofEpochSecond(second));
        return id;
    }

    private void job(String lane, String state, Instant updatedAt) {
        UUID id = UUID.randomUUID();
        jobs.rows.put(id, new JobRow(id, UUID.randomUUID(), "probe", lane, state, 1, "0".repeat(32), null, null, null,
                null, null, null, updatedAt.minus(Duration.ofDays(30)), updatedAt, null, null, null));
    }

    private void me(String session) throws Exception {
        assertThat(call("GET", SessionController.ME, session, null).statusCode()).isEqualTo(200);
    }

    private List<String> lines() {
        return logged.list.stream().map(ILoggingEvent::getMessage).toList();
    }

    private static List<UUID> ids(JsonNode page) {
        List<UUID> ids = new ArrayList<>();
        page.path("items").forEach(item -> ids.add(UUID.fromString(item.path("id").asString())));
        return ids;
    }

    private String google(String sub, String email, String username) throws Exception {
        Map<String, String> attempt = start();
        assertThat(callback(attempt, sub, email).path("outcome").asString()).isEqualTo("username_required");
        return json(call("POST", SignInController.COMPLETE, null, Map.of("attemptToken", attempt.get("token"),
                "username", username, "termsAccepted", true)), 200).path("sessionToken").asString();
    }

    private JsonNode callback(String sub, String email) throws Exception {
        return callback(start(), sub, email);
    }

    private JsonNode callback(Map<String, String> attempt, String sub, String email) throws Exception {
        return json(call("POST", SignInController.CALLBACK, null, Map.of("attemptToken", attempt.get("token"), "state",
                attempt.get("state"), "code", "stand-in." + sub + "." + email)), 200);
    }

    private Map<String, String> start() throws Exception {
        JsonNode attempt = json(call("POST", SignInController.START, null, null), 200);
        Map<String, String> started = new HashMap<>();
        started.put("token", attempt.path("attemptToken").asString());
        for (String pair : URI.create(attempt.path("authorizationUrl").asString()).getRawQuery().split("&")) {
            if (pair.startsWith("state=")) {
                started.put("state", URLDecoder.decode(pair.substring(6), StandardCharsets.UTF_8));
            }
        }
        return started;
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
