package io.github.gmshield.limits.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.ClassPathResource;

/** The request rates' settings (Story 9.4). */
class RequestRateSettingsTest {

    @Test
    void theRatesAreThoseOfTheStory() {
        Properties yaml = yaml("application.yaml");
        assertThat(yaml.getProperty("gmshield.request-rates.account-per-minute"))
                .isEqualTo("${GMSHIELD_RATE_ACCOUNT_PER_MINUTE:600}");
        assertThat(yaml.getProperty("gmshield.request-rates.address-per-minute"))
                .isEqualTo("${GMSHIELD_RATE_ADDRESS_PER_MINUTE:1200}");
    }

    @Test
    void testModeIsFarAboveWhatThePipelineSends() {
        assertThat(yaml("application-test-mode.yaml").getProperty("gmshield.request-rates.account-per-minute"))
                .isEqualTo("${GMSHIELD_RATE_ACCOUNT_PER_MINUTE:1000000}");
        assertThat(yaml("application-test-mode.yaml").getProperty("gmshield.request-rates.address-per-minute"))
                .isEqualTo("${GMSHIELD_RATE_ADDRESS_PER_MINUTE:1000000}");
    }

    @Test
    void aValueUnderSixIsRefusedNamingTheSettingsOnly() {
        assertThat(new RequestRateSettings(6, 6).accountPerMinute()).isEqualTo(6);
        assertThatThrownBy(() -> new RequestRateSettings(5, 1200)).hasMessageContaining(
                "setting.invalid: GMSHIELD_RATE_ACCOUNT_PER_MINUTE, GMSHIELD_RATE_ADDRESS_PER_MINUTE");
        assertThatThrownBy(() -> new RequestRateSettings(600, 5)).hasMessageContaining("setting.invalid");
    }

    private static Properties yaml(String name) {
        YamlPropertiesFactoryBean factory = new YamlPropertiesFactoryBean();
        factory.setResources(new ClassPathResource(name));
        return factory.getObject();
    }
}
