package io.github.gmshield;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.gmshield.administration.service.RestoreCheck;
import io.github.gmshield.shared.service.StartupSettings;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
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
            Map.entry("GMSHIELD_WORKER_CREDENTIAL", "e".repeat(64)));

    private final ByteArrayOutputStream printed = new ByteArrayOutputStream();
    private final PrintStream out = new PrintStream(printed, true, StandardCharsets.UTF_8);

    @Test
    void exitStatusOfARefusedStartIs78() {
        assertThat(GmshieldApplication.EXIT_REFUSED).isEqualTo(78);
    }

    @Test
    void missingSettingsPrintOneRefusalLineAndCreateNoApplication() {
        Optional<SpringApplication> application = GmshieldApplication.prepare(Map.of(), out);

        assertThat(application).isEmpty();
        String[] lines = printed.toString(StandardCharsets.UTF_8).split("\\R");
        assertThat(lines).hasSize(1);
        JsonNode line = JsonMapper.builder().build().readTree(lines[0]);
        assertThat(line.path("event").asString()).isEqualTo("startup.refused");
        assertThat(line.path("reason").asString()).isEqualTo("setting.missing");
        assertThat(line.path("settings").valueStream().map(JsonNode::asString))
                .containsExactlyElementsOf(StartupSettings.REQUIRED);
    }

    @Test
    void testModeBesideAProductionSecretIsRefusedWithoutPrintingTheValue() {
        Optional<SpringApplication> application = GmshieldApplication.prepare(
                Map.of("GMSHIELD_MODE", "test", "GMSHIELD_DB_PASSWORD", "value-never-printed"), out);

        assertThat(application).isEmpty();
        assertThat(printed.toString(StandardCharsets.UTF_8))
                .contains("mode.test_with_production_secret", "GMSHIELD_MODE", "GMSHIELD_DB_PASSWORD")
                .doesNotContain("value-never-printed");
    }

    @Test
    void aPreviousMasterKeyEqualToTheMasterKeyPrintsOneRefusalLineAndCreatesNoApplication() {
        Map<String, String> environment = new HashMap<>(PRODUCTION);
        environment.put("GMSHIELD_VAULT_PREVIOUS_MASTER_KEY", PRODUCTION.get("GMSHIELD_VAULT_MASTER_KEY"));

        Optional<SpringApplication> application = GmshieldApplication.prepare(environment, out);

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
        Optional<SpringApplication> application = GmshieldApplication.prepare(Map.of("GMSHIELD_MODE", "test"), out);

        assertThat(application).isPresent();
        assertThat(application.get().getAdditionalProfiles()).containsExactly("test-mode");
        assertThat(printed.size()).isZero();
    }

    @Test
    void productionSettingsStartWithRedisTlsAndWithoutTheTestModeProfile() {
        Optional<SpringApplication> application = GmshieldApplication.prepare(PRODUCTION, out);

        assertThat(application).isPresent();
        assertThat(application.get().getAdditionalProfiles()).containsExactly("redis-tls");
        assertThat(printed.size()).isZero();
    }

    @Test
    void theDevelopmentSetupCanSwitchRedisTlsOff() {
        Map<String, String> development = new HashMap<>(PRODUCTION);
        development.put("GMSHIELD_REDIS_TLS", "false");

        Optional<SpringApplication> application = GmshieldApplication.prepare(development, out);

        assertThat(application).isPresent();
        assertThat(application.get().getAdditionalProfiles()).isEmpty();
    }

    @Test
    void theRestoreCheckStartsWithoutAWebServerAndWithItsProfile() {
        Map<String, String> restore = new HashMap<>(PRODUCTION);
        restore.put("GMSHIELD_RESTORE_CHECK", "/var/lib/gmshield/restore/backup/manifest.json");

        Optional<SpringApplication> application = GmshieldApplication.prepare(restore, out);

        assertThat(application).isPresent();
        assertThat(application.get().getAdditionalProfiles()).containsExactly("redis-tls", "restore-check");
        assertThat(application.get().getWebApplicationType()).isEqualTo(WebApplicationType.NONE);
        assertThat(GmshieldApplication.prepare(PRODUCTION, out).orElseThrow().getWebApplicationType())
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
}
