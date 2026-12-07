package io.github.gmshield;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.gmshield.administration.service.RestoreCheck;
import io.github.gmshield.shared.service.SecretFiles;
import io.github.gmshield.shared.service.StartupSettings;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.bootstrap.DefaultBootstrapContext;
import org.springframework.boot.context.event.ApplicationEnvironmentPreparedEvent;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The decision taken before Spring exists: refuse and name the settings, or start in the right mode. */
class GmshieldApplicationTest {

    private static final Map<String, String> PRODUCTION = Map.ofEntries(
            Map.entry("GMSHIELD_DB_URL", "jdbc:postgresql://db.example:5432/gmshield"),
            Map.entry("GMSHIELD_DB_USER", "gmshield"),
            Map.entry("GMSHIELD_DB_PASSWORD", "value-never-printed"),
            Map.entry("GMSHIELD_REDIS_HOST", "redis.example"),
            Map.entry("GMSHIELD_REDIS_USERNAME", "backend"),
            Map.entry("GMSHIELD_REDIS_PASSWORD", "value-never-printed"),
            Map.entry("GMSHIELD_VAULT_MASTER_KEY", "BQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQU="),
            Map.entry("GMSHIELD_VAULT_INDEX_KEY", "BgYGBgYGBgYGBgYGBgYGBgYGBgYGBgYGBgYGBgYGBgY="),
            Map.entry("GMSHIELD_GOOGLE_CLIENT_ID", "client-id.apps.example"),
            Map.entry("GMSHIELD_GOOGLE_CLIENT_SECRET", "value-never-printed"),
            Map.entry("GMSHIELD_PUBLIC_URL", "http://localhost:3000"),
            Map.entry("GMSHIELD_FRONTEND_CREDENTIAL", "f".repeat(64)),
            Map.entry("GMSHIELD_WORKER_CREDENTIAL", "e".repeat(64)),
            Map.entry("GMSHIELD_HTTPS_PORT", "8443"));

    private final ByteArrayOutputStream printed = new ByteArrayOutputStream();
    private final PrintStream out = new PrintStream(printed, true, StandardCharsets.UTF_8);

    @TempDir
    private Path secrets;

    /** The mounted certificates folder with the backend's leaf (the start-up check only looks at the files). */
    @TempDir
    private Path certificates;

    @org.junit.jupiter.api.BeforeEach
    void leaf() throws Exception {
        Files.writeString(certificates.resolve(StartupSettings.LEAF_CERTIFICATE), "certificate");
        Files.writeString(certificates.resolve(StartupSettings.LEAF_KEY), "key");
    }

    /** {@link GmshieldApplication#prepare} with the default secrets folder and this test's certificates folder. */
    private Optional<SpringApplication> prepare(Map<String, String> environment) {
        return prepare(environment, Path.of(SecretFiles.SECRETS_DIR));
    }

    private Optional<SpringApplication> prepare(Map<String, String> environment, Path secretsFolder) {
        return GmshieldApplication.prepare(environment, secretsFolder, certificates, out);
    }

    @Test
    void exitStatusOfARefusedStartIs78() {
        assertThat(GmshieldApplication.EXIT_REFUSED).isEqualTo(78);
    }

    @Test
    void missingSettingsPrintOneRefusalLineAndCreateNoApplication() {
        Optional<SpringApplication> application = prepare(Map.of());

        assertThat(application).isEmpty();
        String[] lines = printed.toString(StandardCharsets.UTF_8).split("\\R");
        assertThat(lines).hasSize(1);
        JsonNode line = JsonMapper.builder().build().readTree(lines[0]);
        assertThat(line.path("event").asString()).isEqualTo("startup.refused");
        assertThat(line.path("reason").asString()).isEqualTo("setting.missing");
        List<String> required = new java.util.ArrayList<>(StartupSettings.REQUIRED);
        required.add(StartupSettings.HTTPS_PORT);
        assertThat(line.path("settings").valueStream().map(JsonNode::asString)).containsExactlyElementsOf(required);
    }

    @Test
    void productionWithoutTheHttpsPortPrintsOneRefusalLineNamingIt() {
        // L9 part B: outside test mode the backend serves HTTPS only, so a start without its port is refused.
        Map<String, String> environment = new HashMap<>(PRODUCTION);
        environment.remove(StartupSettings.HTTPS_PORT);

        Optional<SpringApplication> application = prepare(environment);

        assertThat(application).isEmpty();
        String[] lines = printed.toString(StandardCharsets.UTF_8).split("\\R");
        assertThat(lines).hasSize(1);
        JsonNode line = JsonMapper.builder().build().readTree(lines[0]);
        assertThat(line.path("event").asString()).isEqualTo("startup.refused");
        assertThat(line.path("reason").asString()).isEqualTo(StartupSettings.REASON_MISSING);
        assertThat(line.path("settings").valueStream().map(JsonNode::asString)).containsExactly("GMSHIELD_HTTPS_PORT");
        assertThat(lines[0]).doesNotContain("value-never-printed");
    }

    @Test
    void theRestoreCheckNeedsNeitherTheHttpsPortNorTheLeaf() {
        Map<String, String> restore = new HashMap<>(PRODUCTION);
        restore.remove(StartupSettings.HTTPS_PORT);
        restore.put("GMSHIELD_RESTORE_CHECK", "/var/lib/gmshield/restore/backup/manifest.json");

        // The default certificates folder: nothing is mounted there in this test.
        Optional<SpringApplication> application = GmshieldApplication.prepare(restore, out);

        assertThat(application).isPresent();
        assertThat(application.get().getWebApplicationType()).isEqualTo(WebApplicationType.NONE);
        assertThat(printed.size()).isZero();
    }

    @Test
    void testModeBesideAProductionSecretIsRefusedWithoutPrintingTheValue() {
        Optional<SpringApplication> application = prepare(
                Map.of("GMSHIELD_MODE", "test", "GMSHIELD_DB_PASSWORD", "value-never-printed"));

        assertThat(application).isEmpty();
        assertThat(printed.toString(StandardCharsets.UTF_8))
                .contains("mode.test_with_production_secret", "GMSHIELD_MODE", "GMSHIELD_DB_PASSWORD")
                .doesNotContain("value-never-printed");
    }

    @Test
    void aPreviousMasterKeyEqualToTheMasterKeyPrintsOneRefusalLineAndCreatesNoApplication() {
        Map<String, String> environment = new HashMap<>(PRODUCTION);
        environment.put("GMSHIELD_VAULT_PREVIOUS_MASTER_KEY", PRODUCTION.get("GMSHIELD_VAULT_MASTER_KEY"));

        Optional<SpringApplication> application = prepare(environment);

        assertThat(application).isEmpty();
        JsonNode line = JsonMapper.builder().build().readTree(printed.toString(StandardCharsets.UTF_8).strip());
        assertThat(line.path("reason").asString()).isEqualTo("setting.invalid");
        assertThat(line.path("settings").valueStream().map(JsonNode::asString))
                .contains("GMSHIELD_VAULT_PREVIOUS_MASTER_KEY");
        assertThat(printed.toString(StandardCharsets.UTF_8)).doesNotContain(PRODUCTION.get("GMSHIELD_VAULT_MASTER_KEY"));
    }

    @Test
    void anHttpsPortWithoutTheLeafPrintsOneRefusalLineAndCreatesNoApplication() {
        // Nothing is mounted at /run/gmshield/certs here, as in a container deployed without its certificates folder.
        for (Map<String, String> mode : java.util.List.of(PRODUCTION, Map.of("GMSHIELD_MODE", "test"))) {
            Map<String, String> environment = new HashMap<>(mode);
            environment.put("GMSHIELD_HTTPS_PORT", "8443");
            printed.reset();

            Optional<SpringApplication> application = GmshieldApplication.prepare(environment, out);

            assertThat(application).isEmpty();
            String[] lines = printed.toString(StandardCharsets.UTF_8).split("\\R");
            assertThat(lines).hasSize(1);
            JsonNode line = JsonMapper.builder().build().readTree(lines[0]);
            assertThat(line.path("event").asString()).isEqualTo("startup.refused");
            assertThat(line.path("reason").asString()).isEqualTo("setting.invalid");
            assertThat(line.path("settings").valueStream().map(JsonNode::asString))
                    .containsExactly("GMSHIELD_HTTPS_PORT");
            assertThat(lines[0]).doesNotContain("value-never-printed").doesNotContain("/run/gmshield");
        }
    }

    @Test
    void testModeActivatesTheTestModeProfile() {
        Optional<SpringApplication> application = prepare(Map.of("GMSHIELD_MODE", "test"));

        assertThat(application).isPresent();
        assertThat(application.get().getAdditionalProfiles()).containsExactly("test-mode");
        assertThat(printed.size()).isZero();
    }

    @Test
    void productionSettingsStartWithRedisTlsAndWithoutTheTestModeProfile() {
        Optional<SpringApplication> application = prepare(PRODUCTION);

        assertThat(application).isPresent();
        assertThat(application.get().getAdditionalProfiles()).containsExactly("redis-tls");
        assertThat(printed.size()).isZero();
    }

    @Test
    void theDevelopmentSetupCanSwitchRedisTlsOff() {
        Map<String, String> development = new HashMap<>(PRODUCTION);
        development.put("GMSHIELD_REDIS_TLS", "false");

        Optional<SpringApplication> application = prepare(development);

        assertThat(application).isPresent();
        assertThat(application.get().getAdditionalProfiles()).isEmpty();
    }

    @Test
    void theRestoreCheckStartsWithoutAWebServerAndWithItsProfile() {
        Map<String, String> restore = new HashMap<>(PRODUCTION);
        restore.put("GMSHIELD_RESTORE_CHECK", "/var/lib/gmshield/restore/backup/manifest.json");

        Optional<SpringApplication> application = prepare(restore);

        assertThat(application).isPresent();
        assertThat(application.get().getAdditionalProfiles()).containsExactly("redis-tls", "restore-check");
        assertThat(application.get().getWebApplicationType()).isEqualTo(WebApplicationType.NONE);
        assertThat(prepare(PRODUCTION).orElseThrow().getWebApplicationType())
                .isEqualTo(WebApplicationType.SERVLET);
    }

    @Test
    void aRestoreCheckWhoseApplicationDoesNotStartAnswersTheStartFailedStatus() {
        SpringApplication failing = new SpringApplication(GmshieldApplication.class) {
            @Override
            public org.springframework.context.ConfigurableApplicationContext run(String... args) {
                throw new IllegalStateException("flyway failed");
            }
        };

        assertThat(GmshieldApplication.restoreCheck(failing, java.nio.file.Path.of("/none.json"), new String[0]))
                .isEqualTo(RestoreCheck.EXIT_START_FAILED).isEqualTo(70);
    }

    @Test
    void anErrorOrAThrowAfterTheStartAlsoAnswersTheStartFailedStatus() {
        SpringApplication erring = new SpringApplication(GmshieldApplication.class) {
            @Override
            public org.springframework.context.ConfigurableApplicationContext run(String... args) {
                throw new OutOfMemoryError("heap");
            }
        };
        org.springframework.context.support.GenericApplicationContext empty =
                new org.springframework.context.support.GenericApplicationContext();
        empty.refresh();
        SpringApplication noCheck = new SpringApplication(GmshieldApplication.class) {
            @Override
            public org.springframework.context.ConfigurableApplicationContext run(String... args) {
                return empty;           // no RestoreCheck bean: getBean throws after the start
            }
        };

        assertThat(GmshieldApplication.restoreCheck(erring, java.nio.file.Path.of("/none.json"), new String[0]))
                .isEqualTo(RestoreCheck.EXIT_START_FAILED);
        assertThat(GmshieldApplication.restoreCheck(noCheck, java.nio.file.Path.of("/none.json"), new String[0]))
                .isEqualTo(RestoreCheck.EXIT_START_FAILED);
        assertThat(empty.isActive()).isFalse();
    }

    // F17 part A: the production secrets as files in the secrets folder.

    @Test
    void secretsGivenAsFilesStartAndReachSpringFirstButNeverTheProcessEnvironment() throws Exception {
        Map<String, String> environment = new HashMap<>(PRODUCTION);
        List<String> asFiles = List.of("GMSHIELD_DB_PASSWORD", "GMSHIELD_REDIS_PASSWORD", "GMSHIELD_VAULT_MASTER_KEY",
                "GMSHIELD_VAULT_INDEX_KEY");
        for (String name : asFiles) {
            Files.writeString(secrets.resolve(name), environment.remove(name) + "\n");
        }
        Files.writeString(secrets.resolve("OTHER"), "ignored");

        Optional<SpringApplication> application = prepare(environment, secrets);

        assertThat(application).isPresent();
        assertThat(printed.size()).isZero();
        StandardEnvironment spring = new StandardEnvironment();
        spring.getPropertySources().addFirst(new MapPropertySource("command-line", Map.of("GMSHIELD_DB_PASSWORD", "x")));
        application.get().getListeners().stream()
                .filter(GmshieldApplication.SecretFilesSource.class::isInstance)
                .map(GmshieldApplication.SecretFilesSource.class::cast)
                .forEach(listener -> listener.onApplicationEvent(new ApplicationEnvironmentPreparedEvent(
                        new DefaultBootstrapContext(), application.get(), new String[0], spring)));
        assertThat(spring.getPropertySources().iterator().next().getName())
                .isEqualTo(GmshieldApplication.SECRET_FILES_SOURCE);
        for (String name : asFiles) {
            assertThat(spring.resolveRequiredPlaceholders("${" + name + "}")).isEqualTo(PRODUCTION.get(name));
            assertThat(System.getenv(name)).isNull();
        }
        assertThat(spring.getProperty("OTHER")).isNull();
    }

    @Test
    void withoutSecretFilesNoPropertySourceIsAdded() {
        Optional<SpringApplication> application = prepare(PRODUCTION, secrets.resolve("absent"));

        assertThat(application.orElseThrow().getListeners())
                .noneMatch(GmshieldApplication.SecretFilesSource.class::isInstance);
    }

    @Test
    void aSecretInTheEnvironmentAndInAFileIsRefusedNamingIt() throws Exception {
        Files.writeString(secrets.resolve("GMSHIELD_DB_PASSWORD"), "file-value-never-printed\n");

        Optional<SpringApplication> application = prepare(PRODUCTION, secrets);

        assertThat(application).isEmpty();
        JsonNode line = JsonMapper.builder().build().readTree(printed.toString(StandardCharsets.UTF_8).strip());
        assertThat(line.path("event").asString()).isEqualTo("startup.refused");
        assertThat(line.path("reason").asString()).isEqualTo(SecretFiles.REASON_ENVIRONMENT_AND_FILE);
        assertThat(line.path("settings").valueStream().map(JsonNode::asString))
                .containsExactly("GMSHIELD_DB_PASSWORD");
        assertThat(printed.toString(StandardCharsets.UTF_8)).doesNotContain("never-printed");
    }

    @Test
    void anUnusableSecretFileIsRefusedNamingIt() throws Exception {
        Map<String, String> environment = new HashMap<>(PRODUCTION);
        environment.remove("GMSHIELD_VAULT_INDEX_KEY");
        Files.writeString(secrets.resolve("GMSHIELD_VAULT_INDEX_KEY"), "a".repeat(SecretFiles.MAX_BYTES + 1));

        Optional<SpringApplication> application = prepare(environment, secrets);

        assertThat(application).isEmpty();
        JsonNode line = JsonMapper.builder().build().readTree(printed.toString(StandardCharsets.UTF_8).strip());
        assertThat(line.path("reason").asString()).isEqualTo(SecretFiles.REASON_FILE_UNUSABLE);
        assertThat(line.path("settings").valueStream().map(JsonNode::asString))
                .containsExactly("GMSHIELD_VAULT_INDEX_KEY");
        assertThat(printed.toString(StandardCharsets.UTF_8)).doesNotContain(secrets.toString());
    }

    @Test
    void anEmptyFileOfARequiredSecretIsRefusedAsMissing() throws Exception {
        Map<String, String> environment = new HashMap<>(PRODUCTION);
        environment.remove("GMSHIELD_REDIS_PASSWORD");
        Files.writeString(secrets.resolve("GMSHIELD_REDIS_PASSWORD"), "");

        Optional<SpringApplication> application = prepare(environment, secrets);

        assertThat(application).isEmpty();
        JsonNode line = JsonMapper.builder().build().readTree(printed.toString(StandardCharsets.UTF_8).strip());
        assertThat(line.path("reason").asString()).isEqualTo(StartupSettings.REASON_MISSING);
        assertThat(line.path("settings").valueStream().map(JsonNode::asString))
                .containsExactly("GMSHIELD_REDIS_PASSWORD");
    }

    @Test
    void aSecretFileIsCheckedAsTheSameValueFromTheEnvironment() throws Exception {
        Map<String, String> environment = new HashMap<>(PRODUCTION);
        environment.remove("GMSHIELD_VAULT_MASTER_KEY");
        Files.writeString(secrets.resolve("GMSHIELD_VAULT_MASTER_KEY"), "not-a-key-never-printed\r\n");

        Optional<SpringApplication> application = prepare(environment, secrets);

        assertThat(application).isEmpty();
        assertThat(printed.toString(StandardCharsets.UTF_8)).contains(StartupSettings.REASON_INVALID,
                "GMSHIELD_VAULT_MASTER_KEY").doesNotContain("never-printed");
    }

    @Test
    void testModeBesideASecretFileIsRefusedAsBesideAProductionSecret() throws Exception {
        Files.writeString(secrets.resolve("GMSHIELD_WORKER_CREDENTIAL"), "value-never-printed");

        Optional<SpringApplication> application =
                prepare(Map.of("GMSHIELD_MODE", "test"), secrets);

        assertThat(application).isEmpty();
        assertThat(printed.toString(StandardCharsets.UTF_8))
                .contains("mode.test_with_production_secret", "GMSHIELD_MODE", "GMSHIELD_WORKER_CREDENTIAL")
                .doesNotContain("value-never-printed");
    }
}
