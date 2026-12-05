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

/**
 * The HTTPS listener (L9 part A, AD-23): a second connector beside the HTTP one, for the frontend's and the worker's
 * calls. TLS 1.3 only, with the backend's leaf of the private authority ({@code tls.crt} and {@code tls.key} in the
 * mounted certificates folder). It serves the same application: every filter and controller answers on both ports.
 *
 * <p>There is one only when {@code GMSHIELD_HTTPS_PORT} is set; {@link StartupSettings} has then already refused a
 * start without the leaf. The leaf is read once, at start: a renewed one is served after the next start. A connector
 * that cannot start (the port in use, a file that is no certificate or no key) stops the start. A key that is not the
 * certificate's does not: the server does not compare them, and every handshake then fails.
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
            @Value("${gmshield.https.certs-dir:" + StartupSettings.CERTS_DIR + "}") String certificates) {
        return factory -> StartupSettings.httpsPort(port).ifPresent(number -> {
            factory.addAdditionalConnectors(connector(number, Path.of(certificates)));
            log.atInfo().addKeyValue("port", number).addKeyValue("protocol", PROTOCOL).log("https_listener.added");
        });
    }

    /** The connector: the HTTP one's defaults, plus TLS with the leaf of the given folder. */
    static Connector connector(int port, Path certificates) {
        Connector connector = new Connector("org.apache.coyote.http11.Http11NioProtocol");
        connector.setPort(port);
        connector.setScheme("https");
        connector.setSecure(true);
        // As Spring Boot does for the HTTP connector: the port is bound when the server starts, not before, and a
        // connector that cannot start (a port in use, a leaf Tomcat cannot read) fails the start instead of a log line.
        connector.setProperty("bindOnInit", "false");
        connector.setThrowOnFailure(true);
        SSLHostConfig tls = new SSLHostConfig();
        tls.setProtocols(PROTOCOL);
        SSLHostConfigCertificate leaf = new SSLHostConfigCertificate(tls, SSLHostConfigCertificate.Type.UNDEFINED);
        leaf.setCertificateFile(certificates.resolve(StartupSettings.LEAF_CERTIFICATE).toString());
        leaf.setCertificateKeyFile(certificates.resolve(StartupSettings.LEAF_KEY).toString());
        tls.addCertificate(leaf);
        AbstractHttp11Protocol<?> protocol = (AbstractHttp11Protocol<?>) connector.getProtocolHandler();
        protocol.setSSLEnabled(true);
        protocol.addSslHostConfig(tls);
        return connector;
    }
}
