package io.github.gmshield.shared.web;

import io.github.gmshield.shared.service.StartupSettings;
import java.nio.file.Path;
import org.apache.catalina.connector.Connector;
import org.apache.coyote.http11.AbstractHttp11Protocol;
import org.apache.tomcat.util.net.SSLHostConfig;
import org.apache.tomcat.util.net.SSLHostConfigCertificate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

/**
 * The HTTPS listener (L9, AD-23) for the frontend's and the worker's calls: TLS 1.3 only, with the backend's leaf of the
 * private authority ({@code tls.crt} and {@code tls.key} in the mounted certificates folder).
 *
 * <ul>
 *   <li>Outside test mode (L9 part B) it is the only listener: the server's one connector takes the port
 *       {@code GMSHIELD_HTTPS_PORT} and TLS, and nothing listens on {@code server.port}, not even on localhost.
 *       {@link StartupSettings} has refused a start without the port or without the leaf.</li>
 *   <li>In test mode it is a second connector beside the HTTP one of {@code server.port} (8080), which the
 *       pipeline's fixed stand-in addresses use (L9 part A).</li>
 * </ul>
 *
 * <p>Either way it serves the whole application: every filter and controller, the actuator included. Without the port
 * (unit tests only: a start is refused without it outside test mode) nothing changes. The leaf is read once, at start: a
 * renewed one is served after the next start. A connector that cannot start (the port in use, a file that is no
 * certificate or no key) stops the start. A key that is not the certificate's does not: the server does not compare
 * them, and every handshake then fails (the deploy's HTTPS health check then rolls the release back).
 */
@Configuration(proxyBeanMethods = false)
class HttpsListener {

    private static final Logger log = LoggerFactory.getLogger(HttpsListener.class);

    /** The only protocol version the listener speaks. */
    static final String PROTOCOL = "TLSv1.3";

    // Not static: Spring fills the parameters of an instance method here, and nothing needs this bean before the
    // configuration class exists (SonarQube S7178 refuses injection annotations on a static method).
    @Bean
    WebServerFactoryCustomizer<TomcatServletWebServerFactory> httpsListenerCustomizer(
            @Value("${gmshield.https.port:}") String port,
            @Value("${gmshield.https.certs-dir:" + StartupSettings.CERTS_DIR + "}") String certificates,
            Environment environment) {
        return customizer(port, Path.of(certificates),
                environment.acceptsProfiles(Profiles.of(StartupSettings.TEST_MODE_PROFILE)));
    }

    /**
     * Outside test mode the one connector becomes the HTTPS listener; in test mode an HTTPS connector is added beside
     * the HTTP one. Ordered last, so that the port set here is the one the server binds ({@code server.port} is applied
     * by Spring Boot's own customizer, before).
     */
    static WebServerFactoryCustomizer<TomcatServletWebServerFactory> customizer(String port, Path certificates,
                                                                                boolean testMode) {
        return new OrderedCustomizer(factory -> StartupSettings.httpsPort(port).ifPresent(number -> {
            if (testMode) {
                factory.addAdditionalConnectors(connector(number, certificates));
            } else {
                factory.setPort(number);
                factory.addConnectorCustomizers(main -> secure(main, certificates));
            }
            log.atInfo().addKeyValue("port", number).addKeyValue("protocol", PROTOCOL)
                    .addKeyValue("httpListener", testMode).log("https_listener.added");
        }));
    }

    /** A customizer that runs after every other one (Spring Boot's, which applies {@code server.port}, included). */
    private record OrderedCustomizer(WebServerFactoryCustomizer<TomcatServletWebServerFactory> customizer)
            implements WebServerFactoryCustomizer<TomcatServletWebServerFactory>, Ordered {

        @Override
        public void customize(TomcatServletWebServerFactory factory) {
            customizer.customize(factory);
        }

        @Override
        public int getOrder() {
            return Ordered.LOWEST_PRECEDENCE;
        }
    }

    /** The added connector of test mode: the HTTP one's defaults, plus TLS with the leaf of the given folder. */
    static Connector connector(int port, Path certificates) {
        Connector connector = new Connector("org.apache.coyote.http11.Http11NioProtocol");
        connector.setPort(port);
        // As Spring Boot does for its own connector: the port is bound when the server starts, not before, and a
        // connector that cannot start (a port in use, a leaf Tomcat cannot read) fails the start instead of a log line.
        connector.setProperty("bindOnInit", "false");
        connector.setThrowOnFailure(true);
        secure(connector, certificates);
        return connector;
    }

    /** TLS 1.3 only on the connector, with the leaf of the given folder. */
    static void secure(Connector connector, Path certificates) {
        connector.setScheme("https");
        connector.setSecure(true);
        SSLHostConfig tls = new SSLHostConfig();
        tls.setProtocols(PROTOCOL);
        SSLHostConfigCertificate leaf = new SSLHostConfigCertificate(tls, SSLHostConfigCertificate.Type.UNDEFINED);
        leaf.setCertificateFile(certificates.resolve(StartupSettings.LEAF_CERTIFICATE).toString());
        leaf.setCertificateKeyFile(certificates.resolve(StartupSettings.LEAF_KEY).toString());
        tls.addCertificate(leaf);
        AbstractHttp11Protocol<?> protocol = (AbstractHttp11Protocol<?>) connector.getProtocolHandler();
        protocol.setSSLEnabled(true);
        protocol.addSslHostConfig(tls);
    }
}
