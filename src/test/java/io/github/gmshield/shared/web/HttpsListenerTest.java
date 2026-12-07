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
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The HTTPS listener beside the HTTP one (I/O matrix of L9 part A: HTTPS on, not configured). The whole application
 * starts as in {@link HttpTestSupport}, with a leaf made for this run, and is called over both listeners.
 */
class HttpsListenerTest extends HttpTestSupport {

    private static final TestLeaf LEAF = TestLeaf.make();
    private static final int HTTPS_PORT = freePort();

    @Value("${local.server.port}")
    private int httpPort;

    @DynamicPropertySource
    static void httpsListener(DynamicPropertyRegistry registry) {
        registry.add("gmshield.https.port", () -> Integer.toString(HTTPS_PORT));
        registry.add("gmshield.https.certs-dir", () -> LEAF.folder().toString());
    }

    @Test
    void healthAnswersOverTls13WithTheLeaf() throws Exception {
        HttpResponse<String> response = trusting().send(request("https", "/actuator/health"), HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(response.body()).path("status").asString()).isEqualTo("UP");
        SSLSession session = response.sslSession().orElseThrow();
        assertThat(session.getProtocol()).isEqualTo("TLSv1.3");
        assertThat(session.getPeerCertificates()[0]).isEqualTo(LEAF.certificate());
    }

    @Test
    void theHttpListenerAnswersAsBefore() throws Exception {
        HttpResponse<String> response = HttpClient.newHttpClient()
                .send(request("http", "/actuator/health"), HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.sslSession()).isEmpty();
        assertThat(JSON.readTree(response.body()).path("status").asString()).isEqualTo("UP");
    }

    @Test
    void theSameFiltersAndControllersAnswerOnBothListeners() throws Exception {
        try (HttpClient https = trusting(); HttpClient http = HttpClient.newHttpClient()) {
            for (String scheme : new String[] {"https", "http"}) {
                HttpClient client = "https".equals(scheme) ? https : http;

                HttpResponse<String> noCredential = client.send(request(scheme, "/api/v1/version"), HttpResponse.BodyHandlers.ofString());
                assertThat(noCredential.statusCode()).as(scheme).isEqualTo(401);
                assertThat(JSON.readTree(noCredential.body()).path("code").asString()).isEqualTo("service.unauthenticated");
                // The trace id filter ran before the refusal, as on the HTTP listener.
                assertThat(JSON.readTree(noCredential.body()).path("traceId").asString()).as(scheme).matches("[0-9a-f]{32}");

                HttpResponse<String> frontend = client.send(request(scheme, "/api/v1/version", CREDENTIAL), HttpResponse.BodyHandlers.ofString());
                assertThat(frontend.statusCode()).as(scheme).isEqualTo(200);

                // Each caller's credential opens its own contract only, on either listener.
                assertThat(client.send(request(scheme, "/internal/v1/version", CREDENTIAL), HttpResponse.BodyHandlers.ofString())
                        .statusCode()).as(scheme).isEqualTo(401);
                assertThat(client.send(request(scheme, "/internal/v1/version", WORKER_CREDENTIAL), HttpResponse.BodyHandlers.ofString())
                        .statusCode()).as(scheme).isEqualTo(200);

                HttpResponse<String> actuator = client.send(request(scheme, "/actuator/env", CREDENTIAL), HttpResponse.BodyHandlers.ofString());
                assertThat(actuator.statusCode()).as(scheme).isEqualTo(404);
                assertThat(JSON.readTree(actuator.body()).path("code").asString()).isEqualTo("request.not_found");
            }
        }
    }

    @Test
    void aClientLimitedToTls12IsRefused() throws Exception {
        SSLParameters tls12 = new SSLParameters();
        tls12.setProtocols(new String[] {"TLSv1.2"});
        try (HttpClient client = HttpClient.newBuilder().sslContext(LEAF.trust()).sslParameters(tls12).build()) {
            assertThatThrownBy(() -> client.send(request("https", "/actuator/health"), HttpResponse.BodyHandlers.ofString()))
                    .isInstanceOf(IOException.class);
        }
    }

    @Test
    void aClientThatDoesNotTrustTheLeafGetsNoAnswer() throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            assertThatThrownBy(() -> client.send(request("https", "/actuator/health"), HttpResponse.BodyHandlers.ofString()))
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
    void noPortMeansNoListenerAndAPortAddsOneConnectorWithTls13Only() {
        TomcatServletWebServerFactory none = new TomcatServletWebServerFactory();
        new HttpsListener().httpsListenerCustomizer("", LEAF.folder().toString()).customize(none);
        assertThat(none.getAdditionalConnectors()).isEmpty();
        new HttpsListener().httpsListenerCustomizer("  ", LEAF.folder().toString()).customize(none);
        assertThat(none.getAdditionalConnectors()).isEmpty();

        TomcatServletWebServerFactory one = new TomcatServletWebServerFactory();
        new HttpsListener().httpsListenerCustomizer("8443", LEAF.folder().toString()).customize(one);
        assertThat(one.getAdditionalConnectors()).hasSize(1);
        Connector connector = one.getAdditionalConnectors().iterator().next();
        assertThat(connector.getPort()).isEqualTo(8443);
        assertThat(connector.getScheme()).isEqualTo("https");
        assertThat(connector.getSecure()).isTrue();
        assertThat(connector.findSslHostConfigs()).hasSize(1);
        assertThat(connector.findSslHostConfigs()[0].getProtocols()).containsExactly("TLSv1.3");
        assertThat(connector.findSslHostConfigs()[0].getCertificates()).hasSize(1);
    }

    @Test
    void aPortTheStartWouldHaveRefusedNeverBecomesAListener() {
        TomcatServletWebServerFactory factory = new TomcatServletWebServerFactory();
        for (String bad : new String[] {"8080", "443", "https"}) {
            assertThatThrownBy(() -> new HttpsListener().httpsListenerCustomizer(bad, LEAF.folder().toString()).customize(factory))
                    .as(bad).isInstanceOf(IllegalArgumentException.class).hasMessage(StartupSettings.HTTPS_PORT);
        }
        assertThat(factory.getAdditionalConnectors()).isEmpty();
    }

    @Test
    void aLeafTheServerCannotUseStopsTheStart(@TempDir Path folder) throws Exception {
        // The start-up check only looks at the files; what is in them is the server's to judge.
        Files.writeString(folder.resolve(StartupSettings.LEAF_CERTIFICATE), "not a certificate");
        Files.writeString(folder.resolve(StartupSettings.LEAF_KEY), "not a key");

        assertThatThrownBy(() -> startAndStop(folder)).isInstanceOf(RuntimeException.class);
        // The same server with the run's leaf starts: the refusal above is the leaf's.
        startAndStop(LEAF.folder());
    }

    /** A bare server (no application) on free ports, with the HTTPS listener reading the given folder. */
    private static void startAndStop(Path certificates) {
        TomcatServletWebServerFactory factory = new TomcatServletWebServerFactory(0);
        new HttpsListener().httpsListenerCustomizer(Integer.toString(freePort()), certificates.toString()).customize(factory);
        WebServer server = factory.getWebServer();
        try {
            server.start();
        } finally {
            server.stop();
        }
    }

    private HttpRequest request(String scheme, String path, String... credential) {
        int port = "https".equals(scheme) ? HTTPS_PORT : httpPort;
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(scheme + "://127.0.0.1:" + port + path)).GET();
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
