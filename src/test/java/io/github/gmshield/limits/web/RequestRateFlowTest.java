package io.github.gmshield.limits.web;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.gmshield.accounts.data.InMemoryAccountStore;
import io.github.gmshield.jobs.data.MutableClock;
import io.github.gmshield.limits.data.AbuseEventStore;
import io.github.gmshield.limits.data.InMemoryAbuseEventStore;
import io.github.gmshield.limits.data.InMemoryRateStore;
import io.github.gmshield.materials.web.MaterialFlowStores;
import io.github.gmshield.shared.service.JsonLineLogFormatter;
import io.github.gmshield.vault.service.Vault;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The request rates over HTTP (Story 9.4): every backend row of the story's matrix, with a moved clock. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {"GMSHIELD_MODE=test",
    "gmshield.request-rates.account-per-minute=12", "gmshield.request-rates.address-per-minute=18"})
@ActiveProfiles({"test-mode", "unit"})
@Import({MaterialFlowStores.class, RequestRateFlowTest.Rates.class})
class RequestRateFlowTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String CREDENTIAL = "gmshield-test-mode-frontend-credential-not-a-secret";
    private static final String ME = "/api/v1/me";
    private static final int ACCOUNT = 12;
    private static final int ADDRESS = 18;
    /** Documentation addresses (RFC 5737 and RFC 3849). */
    private static final String HERE = "198.51.100.23";
    private static final String THERE = "198.51.100.24";
    private static final String V6 = "2001:db8:5:6::17";
    private static final String V6_SAME_64 = "2001:db8:5:6:a::1";

    @TestConfiguration(proxyBeanMethods = false)
    static class Rates {
        @Bean
        @Primary
        InMemoryRateStore inMemoryRates(MutableClock clock) {
            return new InMemoryRateStore(clock);
        }
    }

    @Value("${local.server.port}")
    private int port;
    @Autowired
    private InMemoryRateStore rates;
    @Autowired
    private InMemoryAccountStore accounts;
    @Autowired
    private InMemoryAbuseEventStore events;
    @Autowired
    private MutableClock clock;
    @Autowired
    private Vault vault;

    private final HttpClient client = HttpClient.newHttpClient();
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
    private final Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);

    private final Map<UUID, String> subs = new LinkedHashMap<>();

    record Gm(UUID id, String session) {
    }

    @BeforeEach
    void fresh() {
        rates.reset();
        logged.list = new CopyOnWriteArrayList<>();
        logged.start();
        root.addAppender(logged);
    }

    @AfterEach
    void noAddressOrHashWasLogged() {
        root.detachAppender(logged);
        logged.stop();
        assertThat(lines()).doesNotContain("198.51.100.", "2001:db8");
        for (String key : rates.keys()) {
            if (key.contains(":address:")) {
                assertThat(lines()).doesNotContain(key.substring(key.lastIndexOf(':') + 1));
            }
        }
        rates.reset();
    }

    @Test
    void underTheRateEveryRequestIsServed() throws Exception {
        Gm gm = signUp();
        for (int i = 0; i < ACCOUNT; i++) {
            assertThat(get(ME, gm.session(), HERE).statusCode()).isEqualTo(200);
        }
    }

    @Test
    void aboveItsRateAnAccountIsRefusedInBothItsSessionsAndAnotherAccountIsServed() throws Exception {
        Gm gm = signUp();
        String second = signInAgain(gm);
        Gm other = signUp();
        rates.reset();
        for (int i = 0; i < ACCOUNT; i++) {
            assertThat(get(ME, i % 2 == 0 ? gm.session() : second, null).statusCode()).isEqualTo(200);
        }

        long wait = assertRefused(get(ME, gm.session(), null));
        assertRefused(get(ME, second, null));
        assertThat(get(ME, other.session(), null).statusCode()).isEqualTo(200);
        assertThat(lines()).contains("limit.refused", "\"count\":\"account\"", gm.id().toString());
        // Story 9.8: two refusals, one minute.
        assertThat(events.size(AbuseEventStore.Kind.RATE, gm.id())).isEqualTo(1);
        assertThat(events.size(AbuseEventStore.Kind.RATE, other.id())).isZero();

        clock.advance(Duration.ofSeconds(wait));
        assertThat(get(ME, gm.session(), null).statusCode()).as("after the stated wait").isEqualTo(200);
        assertThat(get(ME, gm.session(), null).statusCode()).as("a step gives back a sixth").isEqualTo(200);
        assertRefused(get(ME, gm.session(), null));
    }

    @Test
    void aboveItsRateAnAddressIsRefusedForEveryAccountAndAnotherAddressIsServed() throws Exception {
        Gm gm = signUp();
        Gm other = signUp();
        rates.reset();
        for (int i = 0; i < ADDRESS; i++) {
            assertThat(get(ME, i % 2 == 0 ? gm.session() : other.session(), HERE).statusCode()).isEqualTo(200);
        }

        assertRefused(get(ME, gm.session(), HERE));
        assertRefused(get(ME, other.session(), HERE));
        // Story 9.8: the address's refusals are no account's events.
        assertThat(events.size(AbuseEventStore.Kind.RATE, gm.id())).isZero();
        assertThat(lines()).contains("\"count\":\"address\"", gm.id().toString());
        // Refused for the address, so not counted for the account: it still has 3 of its 12.
        for (int i = 0; i < ACCOUNT - ADDRESS / 2; i++) {
            assertThat(get(ME, gm.session(), THERE).statusCode()).isEqualTo(200);
        }
        assertRefused(get(ME, gm.session(), THERE));
    }

    @Test
    void aRequestRefusedForTheAccountStillCountsForTheAddress() throws Exception {
        Gm gm = signUp();
        rates.reset();
        for (int i = 0; i < ADDRESS; i++) {
            get(ME, gm.session(), HERE);
        }
        assertRefused(get("/api/v1/test-mode/nothing", null, HERE));
    }

    @Test
    void anIpv6AddressCountsByItsSlash64() throws Exception {
        for (int i = 0; i < ADDRESS; i++) {
            assertThat(get(ME, null, V6).statusCode()).isEqualTo(401);
        }
        assertRefused(get(ME, null, V6_SAME_64));
    }

    @Test
    void twiceTheRateAtOnceServesExactlyTheRate() throws Exception {
        Gm gm = signUp();
        rates.reset();
        List<CompletableFuture<HttpResponse<String>>> sent = new ArrayList<>();
        for (int i = 0; i < 2 * ACCOUNT; i++) {
            sent.add(client.sendAsync(request(ME, gm.session(), null), HttpResponse.BodyHandlers.ofString()));
        }
        List<Integer> statuses = sent.stream().map(answer -> answer.join().statusCode()).toList();
        assertThat(statuses).containsOnly(200, 429);
        assertThat(statuses.stream().filter(status -> status == 200)).hasSize(ACCOUNT);
    }

    @Test
    void signedOutWithoutAnAddressNothingIsCounted() throws Exception {
        for (int i = 0; i < 3 * ADDRESS; i++) {
            assertThat(get(ME, null, null).statusCode()).isEqualTo(401);
        }
        get(ME, null, "not an address");
        assertThat(rates.keys()).isEmpty();
    }

    @Test
    void aMadeUpSessionTokenCountsForTheAddressOnly() throws Exception {
        for (String token : List.of("x".repeat(43), "short")) {
            HttpResponse<String> answer = get(ME, token, HERE);
            assertThat(JSON.readTree(answer.body()).path("code").asString()).isEqualTo("session.required");
        }
        assertThat(rates.keys()).singleElement().asString()
                .matches("gmshield:limit:rate:address:[0-9a-f]{64}");
    }

    @Test
    void theHealthPathAndOtherApisAreNeverCounted() throws Exception {
        Gm gm = signUp();
        rates.reset();
        for (int i = 0; i < ACCOUNT; i++) {
            get(ME, gm.session(), null);
        }
        assertRefused(get(ME, gm.session(), null));
        for (String path : List.of("/api/v1/version", "/actuator/health")) {
            assertThat(get(path, gm.session(), HERE).statusCode()).as(path).isEqualTo(200);
        }
        get("/internal/v1/version", gm.session(), HERE);
        assertThat(rates.keys()).containsExactly("gmshield:limit:rate:account:" + gm.id());
    }

    @Test
    void withoutTheServiceCredentialNothingIsCounted() throws Exception {
        HttpResponse<String> answer = client.send(HttpRequest.newBuilder(uri(ME)).header("X-Client-Address", HERE).GET()
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(answer.statusCode()).isEqualTo(401);
        assertThat(rates.keys()).isEmpty();
    }

    @Test
    void anUploadIsRefusedBeforeItsOwnFilterReadsIt() throws Exception {
        Gm gm = signUp();
        rates.reset();
        for (int i = 0; i < ACCOUNT; i++) {
            get(ME, gm.session(), null);
        }
        // No Tus-Resumable header: the upload protocol's own answer would be 412.
        assertRefused(get("/api/v1/uploads/" + UUID.randomUUID(), gm.session(), null));
    }

    @Test
    void whenRedisFailsTheRequestGoesOnAndTheFailureIsLogged() throws Exception {
        Gm gm = signUp();
        rates.reset();
        rates.failing = true;
        for (int i = 0; i < 2 * ADDRESS; i++) {
            assertThat(get(ME, gm.session(), i % 2 == 0 ? HERE : null).statusCode()).isEqualTo(200);
        }
        assertThat(lines()).contains("limit.rate_unavailable").doesNotContain("limit.refused");
    }

    @Test
    void theAddressKeyIsAHashThatIsNotTheGuards() throws Exception {
        get(ME, null, HERE);
        // HERE as ClientAddress counts it.
        String counted = "4:c6336417";
        assertThat(rates.keys()).containsExactly("gmshield:limit:rate:address:" + hex("rate-address", counted));
        assertThat(hex("rate-address", counted)).isNotEqualTo(hex("guard-address", counted));
    }

    private String hex(String purpose, String value) {
        return HexFormat.of().formatHex(vault.tokenHash(purpose, value));
    }

    private long assertRefused(HttpResponse<String> answer) {
        assertThat(answer.statusCode()).as(answer.body()).isEqualTo(429);
        JsonNode problem = JSON.readTree(answer.body());
        assertThat(problem.path("code").asString()).isEqualTo("limit.request_rate");
        assertThat(problem.path("category").asString()).isEqualTo("limit");
        assertThat(problem.path("params").propertyNames()).containsExactlyInAnyOrder("limit", "retryAfterSeconds");
        assertThat(problem.path("params").path("limit").asString()).isEqualTo("request_rate");
        long wait = problem.path("params").path("retryAfterSeconds").asLong();
        assertThat(wait).isBetween(1L, 10L);
        assertThat(answer.headers().firstValue("Retry-After")).hasValue(Long.toString(wait));
        return wait;
    }

    private HttpResponse<String> get(String path, String session, String address) throws Exception {
        return client.send(request(path, session, address), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest request(String path, String session, String address) {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri(path)).header("Authorization", "Bearer " + CREDENTIAL);
        if (session != null) {
            request.header("X-Session-Token", session);
        }
        if (address != null) {
            request.header("X-Client-Address", address);
        }
        return request.GET().build();
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private String lines() {
        return String.join("", Stream.of(logged.list.toArray(ILoggingEvent[]::new))
                .map(new JsonLineLogFormatter()::format).toList());
    }

    /** A new account and its first session, through the Google stand-in. */
    private Gm signUp() throws Exception {
        String sub = "rate-" + UUID.randomUUID();
        JsonNode started = callback(sub, "username_required");
        Map<String, Object> complete = new LinkedHashMap<>();
        complete.put("attemptToken", started.path("attemptToken").asString());
        complete.put("username", "u" + sub.substring(sub.length() - 12).replace("-", "_"));
        complete.put("termsAccepted", true);
        JsonNode done = post("/api/v1/sign-in/complete", complete);
        UUID id = accounts.findByGoogleIdFingerprint(vault.fingerprint("account", "google_id", sub)).orElseThrow().id();
        subs.put(id, sub);
        return new Gm(id, token(done));
    }

    private String signInAgain(Gm gm) throws Exception {
        return token(callback(subs.get(gm.id()), "signed_in"));
    }

    /** Starts a sign-in and answers Google's return; the attempt's token is added to the answer. */
    private JsonNode callback(String sub, String outcome) throws Exception {
        JsonNode started = post("/api/v1/sign-in/google", null);
        String query = URI.create(started.path("authorizationUrl").asString()).getQuery();
        String state = Stream.of(query.split("&")).filter(pair -> pair.startsWith("state=")).findFirst().orElseThrow()
                .substring("state=".length());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("attemptToken", started.path("attemptToken").asString());
        body.put("state", state);
        body.put("code", "stand-in." + sub + ".gm@example.test");
        JsonNode answer = post("/api/v1/sign-in/google/callback", body);
        assertThat(answer.path("outcome").asString()).isEqualTo(outcome);
        return outcome.equals("signed_in") ? answer : started;
    }

    private static String token(JsonNode answer) {
        String token = answer.findPath("sessionToken").asString();
        assertThat(token).isNotBlank();
        return token;
    }

    private JsonNode post(String path, Map<String, Object> body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri(path)).header("Authorization", "Bearer " + CREDENTIAL);
        if (body != null) {
            request.header("Content-Type", "application/json");
        }
        HttpResponse<String> answer = client.send(request.POST(body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(answer.statusCode()).as(answer.body()).isEqualTo(200);
        return JSON.readTree(answer.body());
    }
}
