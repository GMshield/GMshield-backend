package io.github.gmshield.shared.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.gmshield.HttpTestSupport;
import io.github.gmshield.TestLeaf;
import io.github.gmshield.shared.service.StartupSettings;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;
import org.apache.catalina.connector.Connector;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServer;
import org.springframework.core.Ordered;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The HTTPS listener (I/O matrices of L9 parts A and B). The whole application starts as in {@link HttpTestSupport}
 * (outside test mode: no {@code test-mode} profile), with the port and a leaf made for this run: HTTPS is then its only
 * listener (part B). Test mode's HTTPS connector beside HTTP (part A) is shown on a bare server.
 */
class HttpsListenerTest extends HttpTestSupport {

    private static final TestLeaf LEAF = TestLeaf.make();
    private static final int HTTPS_PORT = freePort();

    @Value("${local.server.port}")
    private int serverPort;

    @DynamicPropertySource
    static void httpsListener(DynamicPropertyRegistry registry) {
        registry.add("gmshield.https.port", () -> Integer.toString(HTTPS_PORT));
        registry.add("gmshield.https.certs-dir", () -> LEAF.folder().toString());
    }

    @Test
    void healthAnswersOverTls13WithTheLeaf() throws Exception {
        HttpResponse<String> response = trusting().send(request("/actuator/health"), HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(response.body()).path("status").asString()).isEqualTo("UP");
        SSLSession session = response.sslSession().orElseThrow();
        assertThat(session.getProtocol()).isEqualTo("TLSv1.3");
        assertThat(session.getPeerCertificates()[0]).isEqualTo(LEAF.certificate());
    }

    @Test
    void outsideTestModeTheHttpsListenerIsTheServersOnlyListener() {
        // The server's one connector took the HTTPS port: server.port (0 here, 8080 in production) is not bound.
        assertThat(serverPort).isEqualTo(HTTPS_PORT);
    }

    @Test
    void theFiltersAndControllersAnswerOverHttps() throws Exception {
        try (HttpClient client = trusting()) {
            HttpResponse<String> noCredential = client.send(request("/api/v1/version"), HttpResponse.BodyHandlers.ofString());
            assertThat(noCredential.statusCode()).isEqualTo(401);
            assertThat(JSON.readTree(noCredential.body()).path("code").asString()).isEqualTo("service.unauthenticated");
            // The trace id filter ran before the refusal.
            assertThat(JSON.readTree(noCredential.body()).path("traceId").asString()).matches("[0-9a-f]{32}");

            HttpResponse<String> frontend = client.send(request("/api/v1/version", CREDENTIAL), HttpResponse.BodyHandlers.ofString());
            assertThat(frontend.statusCode()).isEqualTo(200);

            // Each caller's credential opens its own contract only.
            assertThat(client.send(request("/internal/v1/version", CREDENTIAL), HttpResponse.BodyHandlers.ofString())
                    .statusCode()).isEqualTo(401);
            assertThat(client.send(request("/internal/v1/version", WORKER_CREDENTIAL), HttpResponse.BodyHandlers.ofString())
                    .statusCode()).isEqualTo(200);

            HttpResponse<String> actuator = client.send(request("/actuator/env", CREDENTIAL), HttpResponse.BodyHandlers.ofString());
            assertThat(actuator.statusCode()).isEqualTo(404);
            assertThat(JSON.readTree(actuator.body()).path("code").asString()).isEqualTo("request.not_found");
        }
    }

    @Test
    void aClientLimitedToTls12IsRefused() throws Exception {
        SSLParameters tls12 = new SSLParameters();
        tls12.setProtocols(new String[] {"TLSv1.2"});
        try (HttpClient client = HttpClient.newBuilder().sslContext(LEAF.trust()).sslParameters(tls12).build()) {
            assertThatThrownBy(() -> client.send(request("/actuator/health"), HttpResponse.BodyHandlers.ofString()))
                    .isInstanceOf(IOException.class);
        }
    }

    @Test
    void aClientThatDoesNotTrustTheLeafGetsNoAnswer() throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            assertThatThrownBy(() -> client.send(request("/actuator/health"), HttpResponse.BodyHandlers.ofString()))
                    .isInstanceOf(IOException.class);
        }
    }

    @Test
    void plainHttpOnTheHttpsPortIsNotServed() throws Exception {
        HttpRequest plain = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + HTTPS_PORT + "/api/v1/version"))
                .header("Authorization", "Bearer " + CREDENTIAL).GET().build();
        try (HttpClient client = HttpClient.newHttpClient()) {
            // Tomcat answers a plain request on a TLS port with 400 and no application behind it, or drops it.
            int status;
            try {
                status = client.send(plain, HttpResponse.BodyHandlers.ofString()).statusCode();
            } catch (IOException dropped) {
                status = 0;
            }
            assertThat(status).isIn(0, 400);
        }
    }

    @Test
    void outsideTestModeAPortMakesTheOneConnectorTheHttpsListener() {
        TomcatServletWebServerFactory factory = new TomcatServletWebServerFactory(8080);
        HttpsListener.customizer("8443", LEAF.folder(), false).customize(factory);

        assertThat(factory.getPort()).isEqualTo(8443);
        assertThat(factory.getAdditionalConnectors()).isEmpty();
        Connector connector = new Connector("org.apache.coyote.http11.Http11NioProtocol");
        factory.getConnectorCustomizers().forEach(customizer -> customizer.customize(connector));
        assertTls13WithOneLeaf(connector);
    }

    @Test
    void inTestModeAPortAddsOneConnectorWithTls13OnlyBesideHttp() {
        TomcatServletWebServerFactory factory = new TomcatServletWebServerFactory(8080);
        HttpsListener.customizer("8443", LEAF.folder(), true).customize(factory);

        assertThat(factory.getPort()).isEqualTo(8080);
        assertThat(factory.getConnectorCustomizers()).isEmpty();
        assertThat(factory.getAdditionalConnectors()).hasSize(1);
        Connector connector = factory.getAdditionalConnectors().iterator().next();
        assertThat(connector.getPort()).isEqualTo(8443);
        assertTls13WithOneLeaf(connector);
    }

    @Test
    void noPortChangesNothing() {
        for (boolean testMode : new boolean[] {true, false}) {
            TomcatServletWebServerFactory factory = new TomcatServletWebServerFactory(8080);
            for (String none : new String[] {"", "  "}) {
                HttpsListener.customizer(none, LEAF.folder(), testMode).customize(factory);
            }
            assertThat(factory.getPort()).isEqualTo(8080);
            assertThat(factory.getAdditionalConnectors()).isEmpty();
            assertThat(factory.getConnectorCustomizers()).isEmpty();
        }
    }

    @Test
    void theCustomizerRunsAfterSpringBootsOwn() {
        assertThat(HttpsListener.customizer("8443", LEAF.folder(), false)).isInstanceOfSatisfying(Ordered.class,
                ordered -> assertThat(ordered.getOrder()).isEqualTo(Ordered.LOWEST_PRECEDENCE));
    }

    @Test
    void aPortTheStartWouldHaveRefusedNeverBecomesAListener() {
        for (boolean testMode : new boolean[] {true, false}) {
            TomcatServletWebServerFactory factory = new TomcatServletWebServerFactory(8080);
            for (String bad : new String[] {"8080", "443", "https"}) {
                assertThatThrownBy(() -> HttpsListener.customizer(bad, LEAF.folder(), testMode).customize(factory))
                        .as(bad).isInstanceOf(IllegalArgumentException.class).hasMessage(StartupSettings.HTTPS_PORT);
            }
            assertThat(factory.getAdditionalConnectors()).isEmpty();
            assertThat(factory.getConnectorCustomizers()).isEmpty();
            assertThat(factory.getPort()).isEqualTo(8080);
        }
    }

    @Test
    void outsideTestModeABareServerListensOnHttpsOnlyAndInTestModeOnBoth() throws Exception {
        for (boolean testMode : new boolean[] {false, true}) {
            int http = freePort();
            int https = freePort();
            WebServer server = server(http, https, LEAF.folder(), testMode);
            try {
                server.start();
                try (HttpClient client = trusting()) {
                    // No application: Tomcat answers 404, over TLS 1.3 with the leaf.
                    HttpResponse<String> secure = client.send(HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + https + "/"))
                            .GET().build(), HttpResponse.BodyHandlers.ofString());
                    assertThat(secure.sslSession().orElseThrow().getProtocol()).as("testMode " + testMode).isEqualTo("TLSv1.3");
                }
                assertThat(answersHttp(http)).as("testMode " + testMode).isEqualTo(testMode);
            } finally {
                server.stop();
            }
        }
    }

    @Test
    void aLeafTheServerCannotUseStopsTheStart(@TempDir Path folder) throws Exception {
        // The start-up check only looks at the files; what is in them is the server's to judge.
        Files.writeString(folder.resolve(StartupSettings.LEAF_CERTIFICATE), "not a certificate");
        Files.writeString(folder.resolve(StartupSettings.LEAF_KEY), "not a key");

        for (boolean testMode : new boolean[] {false, true}) {
            assertThatThrownBy(() -> startAndStop(folder, testMode)).as("testMode " + testMode)
                    .isInstanceOf(RuntimeException.class);
            // The same server with the run's leaf starts: the refusal above is the leaf's.
            startAndStop(LEAF.folder(), testMode);
        }
    }

    private static void assertTls13WithOneLeaf(Connector connector) {
        assertThat(connector.getScheme()).isEqualTo("https");
        assertThat(connector.getSecure()).isTrue();
        assertThat(connector.findSslHostConfigs()).hasSize(1);
        assertThat(connector.findSslHostConfigs()[0].getProtocols()).containsExactly("TLSv1.3");
        assertThat(connector.findSslHostConfigs()[0].getCertificates()).hasSize(1);
    }

    /** A bare server (no application): HTTP on {@code http}, and the HTTPS listener on {@code https}. */
    private static WebServer server(int http, int https, Path certificates, boolean testMode) {
        TomcatServletWebServerFactory factory = new TomcatServletWebServerFactory(http);
        HttpsListener.customizer(Integer.toString(https), certificates, testMode).customize(factory);
        return factory.getWebServer();
    }

    private static void startAndStop(Path certificates, boolean testMode) {
        WebServer server = server(freePort(), freePort(), certificates, testMode);
        try {
            server.start();
        } finally {
            server.stop();
        }
    }

    /** Whether anything answers plain HTTP on the port (a refused connection: nothing listens). */
    private static boolean answersHttp(int port) throws InterruptedException {
        try (HttpClient client = HttpClient.newHttpClient()) {
            client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/")).GET().build(),
                    HttpResponse.BodyHandlers.discarding());
            return true;
        } catch (IOException refused) {
            return false;
        }
    }

    private HttpRequest request(String path, String... credential) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + HTTPS_PORT + path)).GET();
        if (credential.length > 0) {
            request.header("Authorization", "Bearer " + credential[0]);
        }
        return request.build();
    }

    /** A client that trusts the run's leaf and nothing else. */
    private static HttpClient trusting() {
        return HttpClient.newBuilder().sslContext(LEAF.trust()).build();
    }

    private static int freePort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
