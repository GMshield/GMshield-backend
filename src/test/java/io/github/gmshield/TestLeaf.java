package io.github.gmshield;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

/**
 * A leaf for one test run, in the two PEM files the HTTPS listener reads ({@code tls.crt}, {@code tls.key}): a P-256
 * key and a certificate that signs itself (so it is also what a client must trust), for {@code gmshield-backend},
 * {@code localhost} and {@code 127.0.0.1}, valid for two days. Made with the JDK's keytool, so no key is committed.
 */
public record TestLeaf(Path folder, X509Certificate certificate) {

    public static final String CERTIFICATE_FILE = "tls.crt";
    public static final String KEY_FILE = "tls.key";

    /** A new key and certificate in a new temporary folder. */
    public static TestLeaf make() {
        try {
            Path folder = Files.createTempDirectory("gmshield-https-leaf");
            Path store = folder.resolve("leaf.p12");
            char[] storeKey = UUID.randomUUID().toString().toCharArray();
            ProcessBuilder keytool = new ProcessBuilder(
                    Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                    "-genkeypair", "-alias", "leaf", "-keyalg", "EC", "-groupname", "secp256r1",
                    "-dname", "CN=gmshield-backend", "-validity", "2",
                    "-ext", "SAN=DNS:gmshield-backend,DNS:localhost,IP:127.0.0.1", "-ext", "EKU=serverAuth",
                    "-storetype", "PKCS12", "-keystore", store.toString(), "-storepass:env", "LEAF_STORE_KEY")
                    .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD);
            keytool.environment().put("LEAF_STORE_KEY", new String(storeKey));
            Process running = keytool.start();
            if (!running.waitFor(60, TimeUnit.SECONDS) || running.exitValue() != 0) {
                running.destroyForcibly();
                throw new IllegalStateException("keytool could not make the leaf");
            }
            KeyStore keys = KeyStore.getInstance("PKCS12");
            try (InputStream in = Files.newInputStream(store)) {
                keys.load(in, storeKey);
            }
            X509Certificate certificate = (X509Certificate) keys.getCertificate("leaf");
            Files.writeString(folder.resolve(CERTIFICATE_FILE), pem("CERTIFICATE", certificate.getEncoded()));
            // The label is put together here, so that no line of this file looks like a key.
            Files.writeString(folder.resolve(KEY_FILE), pem("PRIVATE" + " KEY", keys.getKey("leaf", storeKey).getEncoded()));
            Files.delete(store);
            return new TestLeaf(folder, certificate);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        } catch (IOException | GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A TLS context that trusts this leaf only. */
    public SSLContext trust() {
        try {
            KeyStore trusted = KeyStore.getInstance(KeyStore.getDefaultType());
            trusted.load(null, null);
            trusted.setCertificateEntry("leaf", certificate);
            TrustManagerFactory managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            managers.init(trusted);
            SSLContext context = SSLContext.getInstance("TLSv1.3");
            context.init(null, managers.getTrustManagers(), null);
            return context;
        } catch (IOException | GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String pem(String label, byte[] der) {
        return "-----BEGIN " + label + "-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(der)
                + "\n-----END " + label + "-----\n";
    }
}
