package io.github.gmshield;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.test.context.ActiveProfiles;

/**
 * Test mode's built-in connection settings, as documented in docs/configuration.md ("Test mode"). They resolve
 * with no GMSHIELD_* variable set, because test mode reads none.
 */
@SpringBootTest(properties = "GMSHIELD_MODE=test")   // as the pipeline starts it (the vault checks it)
@ActiveProfiles({"test-mode", "unit"})
class TestModeSettingsTest {

    @Autowired
    private Environment environment;

    @Test
    void connectionSettingsAreTheDocumentedThrowawayValues() {
        assertThat(System.getenv().keySet()).noneMatch(name -> name.startsWith("GMSHIELD_"));

        assertThat(environment.getProperty("spring.datasource.url")).isEqualTo("jdbc:postgresql://postgres:5432/gmshield");
        assertThat(environment.getProperty("spring.datasource.username")).isEqualTo("gmshield");
        assertThat(environment.getProperty("spring.datasource.password")).isEqualTo("gmshield-test-mode");
        assertThat(environment.getProperty("spring.data.redis.host")).isEqualTo("redis");
        assertThat(environment.getProperty("spring.data.redis.port")).isEqualTo("6379");
        assertThat(environment.getProperty("spring.data.redis.password")).isEmpty();
        assertThat(environment.getProperty("spring.data.redis.username")).isEmpty();
        assertThat(environment.getProperty("spring.data.redis.ssl.enabled")).isEqualTo("false");
    }

    @Test
    void testModesServiceCredentialIsTheFixedOneTheFrontendKnows() throws Exception {
        org.springframework.beans.factory.config.YamlPropertiesFactoryBean yaml =
                new org.springframework.beans.factory.config.YamlPropertiesFactoryBean();
        yaml.setResources(new org.springframework.core.io.ClassPathResource("application-test-mode.yaml"));

        assertThat(yaml.getObject().getProperty("gmshield.frontend-credential"))
                .isEqualTo(io.github.gmshield.shared.service.StartupSettings.TEST_MODE_FRONTEND_CREDENTIAL)
                .isEqualTo("gmshield-test-mode-frontend-credential-not-a-secret");
        assertThat(environment.getProperty("gmshield.frontend-credential"))
                .isEqualTo(io.github.gmshield.shared.service.StartupSettings.TEST_MODE_FRONTEND_CREDENTIAL);
    }

    @Test
    void sessionTimingsAreTheDefaultsOfStartupSettings(
            @Autowired io.github.gmshield.shared.service.StartupSettings.SessionTimings timings) {
        assertThat(timings).isEqualTo(io.github.gmshield.shared.service.StartupSettings.sessionTimings(java.util.Map.of())
                .orElseThrow());
    }
}
