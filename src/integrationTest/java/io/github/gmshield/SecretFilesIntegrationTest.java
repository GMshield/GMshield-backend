package io.github.gmshield;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import io.github.gmshield.shared.service.Ids;
import io.github.gmshield.vault.data.DataKeyStore;
import io.github.gmshield.vault.service.Binding;
import io.github.gmshield.vault.service.Vault;
import io.github.gmshield.vault.service.VaultUnderKeys;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * F17 part A's acceptance against the test-mode PostgreSQL and Redis: a production start (no {@code GMSHIELD_MODE}
 * in what {@link GmshieldApplication#prepare} checks) whose database and Redis passwords and vault keys exist only as
 * files in the secrets folder, each with a trailing line end. It connects to both and reads the vault, and a vault built
 * from the files' keys alone opens what it wrote. The rest of the environment comes as command-line properties, because
 * this JVM's environment holds only {@code GMSHIELD_MODE=test}; so do the test-only switches (the test-mode migrations
 * already in the shared database, no schedule, no master-key pass over other contexts' rows, own folders).
 */
class SecretFilesIntegrationTest {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final List<String> AS_FILES = List.of("GMSHIELD_DB_PASSWORD", "GMSHIELD_REDIS_PASSWORD",
            "GMSHIELD_VAULT_MASTER_KEY", "GMSHIELD_VAULT_INDEX_KEY");

    @TempDir
    private Path folder;

    @Test
    void thePasswordsAndTheVaultKeysOnlyAsFilesConnectAndReadTheVault() throws Exception {
        byte[] master = randomBytes(32);
        byte[] index = randomBytes(32);
        Path secrets = Files.createDirectory(folder.resolve("secrets"));
        Files.writeString(secrets.resolve("GMSHIELD_DB_PASSWORD"), "gmshield-test-mode\n");
        // The throwaway Redis has no password: its default user takes any, so the file's value is sent and accepted.
        Files.writeString(secrets.resolve("GMSHIELD_REDIS_PASSWORD"), "redis-password-from-a-file\r\n");
        Files.writeString(secrets.resolve("GMSHIELD_VAULT_MASTER_KEY"), Base64.getEncoder().encodeToString(master) + "\n");
        Files.writeString(secrets.resolve("GMSHIELD_VAULT_INDEX_KEY"), Base64.getEncoder().encodeToString(index) + "\n");
        Map<String, String> environment = Map.ofEntries(
                Map.entry("GMSHIELD_DB_URL", "jdbc:postgresql://postgres:5432/gmshield"),
                Map.entry("GMSHIELD_DB_USER", "gmshield"),
                Map.entry("GMSHIELD_REDIS_HOST", "redis"),
                Map.entry("GMSHIELD_REDIS_USERNAME", "default"),
                Map.entry("GMSHIELD_REDIS_TLS", "false"),
                Map.entry("GMSHIELD_GOOGLE_CLIENT_ID", "client-id.apps.example"),
                Map.entry("GMSHIELD_GOOGLE_CLIENT_SECRET", "google-client-secret"),
                Map.entry("GMSHIELD_PUBLIC_URL", "http://localhost:3000"),
                Map.entry("GMSHIELD_FRONTEND_CREDENTIAL", HexFormat.of().formatHex(randomBytes(32))),
                Map.entry("GMSHIELD_WORKER_CREDENTIAL", HexFormat.of().formatHex(randomBytes(32))),
                Map.entry("GMSHIELD_HTTPS_PORT", "8443"));
        // L9 part B: a production start needs the HTTPS port and its leaf; the start-up check only looks at the files,
        // and this application runs without a web server.
        Path certificates = Files.createDirectory(folder.resolve("certs"));
        Files.writeString(certificates.resolve("tls.crt"), "certificate");
        Files.writeString(certificates.resolve("tls.key"), "key");
        ByteArrayOutputStream printed = new ByteArrayOutputStream();

        SpringApplication application = GmshieldApplication.prepare(environment, secrets, certificates,
                new PrintStream(printed, true, StandardCharsets.UTF_8)).orElseThrow();
        assertThat(printed.size()).isZero();
        assertThat(application.getAdditionalProfiles()).isEmpty();
        application.setWebApplicationType(WebApplicationType.NONE);
        String[] args = environment.entrySet().stream().map(each -> "--" + each.getKey() + "=" + each.getValue())
                .toArray(String[]::new);
        String[] testOnly = {
            "--spring.flyway.locations=classpath:db/migration,classpath:db/test-mode-migration",
            "--gmshield.vault.master-rewrap.enabled=false",
            "--gmshield.files.dir=" + folder.resolve("files"),
            "--gmshield.accounts.ledger-dir=" + folder.resolve("ledger"),
            "--spring.profiles.include=restore-check"};

        try (ConfigurableApplicationContext context = application.run(concat(args, testOnly))) {
            for (String name : AS_FILES) {
                assertThat(System.getenv(name)).as(name).isNull();
            }
            assertThat(context.getBean(JdbcClient.class).sql("select 1").query(Integer.class).single()).isEqualTo(1);
            try (RedisConnection redis = context.getBean(RedisConnectionFactory.class).getConnection()) {
                assertThat(redis.ping()).isEqualTo("PONG");
            }
            UUID owner = Ids.newId();
            Binding binding = new Binding("note", "body", Ids.newId(), owner);
            byte[] stored = context.getBean(Vault.class).encryptText(binding, "read from the vault");

            assertThat(context.getBean(Vault.class).decryptText(binding, stored)).isEqualTo("read from the vault");
            Vault fromTheFiles = VaultUnderKeys.vault(context.getBean(DataKeyStore.class), master, index);
            assertThat(fromTheFiles.decryptText(binding, stored)).isEqualTo("read from the vault");
            context.getBean(Vault.class).destroyDataKeys(owner);
        }
    }

    /**
     * The unit tests run as root, which reads a file of mode 000: this stage runs as an unprivileged user, so the
     * unreadable row of the matrix is proven here.
     */
    @Test
    void aSecretFileThatCannotBeReadRefusesTheStartNamingIt() throws Exception {
        Path secrets = Files.createDirectory(folder.resolve("unreadable"));
        Path file = Files.writeString(secrets.resolve("GMSHIELD_DB_PASSWORD"), "value-never-printed\n");
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("---------"));
        assumeFalse(Files.isReadable(file), "root reads a file of mode 000");
        ByteArrayOutputStream printed = new ByteArrayOutputStream();

        assertThat(GmshieldApplication.prepare(Map.of(), secrets, new PrintStream(printed, true, StandardCharsets.UTF_8)))
                .isEmpty();
        assertThat(printed.toString(StandardCharsets.UTF_8)).contains("setting.file_unusable", "GMSHIELD_DB_PASSWORD")
                .doesNotContain("never-printed");
    }

    private static byte[] randomBytes(int count) {
        byte[] bytes = new byte[count];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    private static String[] concat(String[] first, String[] second) {
        String[] all = Arrays.copyOf(first, first.length + second.length);
        System.arraycopy(second, 0, all, first.length, second.length);
        return all;
    }
}
