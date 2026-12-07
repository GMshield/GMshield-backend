package io.github.gmshield.limits.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.gmshield.limits.data.AbuseEventStore.Kind;
import java.time.Duration;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ClassPathResource;

/** The thresholds application.yaml gives (Story 9.8), without the rest of the application. */
class AbuseSettingsTest {

    private static final Duration DAY = Duration.ofHours(24);
    private static final Duration HOUR = Duration.ofHours(1);

    @Test
    void withNothingSetTheThresholdsAreThoseOfTheStoryAndAVariableOverridesItsOwn() {
        YamlPropertiesFactoryBean factory = new YamlPropertiesFactoryBean();
        factory.setResources(new ClassPathResource("application.yaml"));
        Properties yaml = factory.getObject();
        String[] own = yaml.stringPropertyNames().stream().filter(name -> name.startsWith("gmshield.automatic-blocks."))
                .map(name -> name + "=" + yaml.getProperty(name)).toArray(String[]::new);
        assertThat(own).hasSize(6);
        ApplicationContextRunner runner = new ApplicationContextRunner().withInitializer(context -> context
                        .getBeanFactory().setConversionService(ApplicationConversionService.getSharedInstance()))
                .withUserConfiguration(AbuseSettings.class).withPropertyValues(own);
        runner.run(context -> {
            AbuseSettings settings = context.getBean(AbuseSettings.class);
            assertThat(settings.of(Kind.LIMIT)).isEqualTo(new AbuseSettings.Threshold(20, DAY));
            assertThat(settings.of(Kind.UPLOAD)).isEqualTo(new AbuseSettings.Threshold(10, DAY));
            assertThat(settings.of(Kind.RATE)).isEqualTo(new AbuseSettings.Threshold(10, HOUR));
        });
        runner.withPropertyValues("GMSHIELD_BLOCK_UPLOAD_COUNT=7", "GMSHIELD_BLOCK_RATE_WINDOW=2h").run(context -> {
            AbuseSettings settings = context.getBean(AbuseSettings.class);
            assertThat(settings.of(Kind.LIMIT)).isEqualTo(new AbuseSettings.Threshold(20, DAY));
            assertThat(settings.of(Kind.UPLOAD)).isEqualTo(new AbuseSettings.Threshold(7, DAY));
            assertThat(settings.of(Kind.RATE)).isEqualTo(new AbuseSettings.Threshold(10, Duration.ofHours(2)));
        });
    }

    @Test
    void aValueOutOfRangeRefusesTheStartNamingTheSettingsOnly() {
        for (Duration window : new Duration[] {Duration.ZERO, Duration.ofSeconds(59), Duration.ofDays(31)}) {
            assertThatThrownBy(() -> new AbuseSettings(20, DAY, 10, window, 10, HOUR))
                    .isInstanceOf(IllegalStateException.class).hasMessageStartingWith("setting.invalid: GMSHIELD_BLOCK_");
        }
        assertThatThrownBy(() -> new AbuseSettings(0, DAY, 10, DAY, 10, HOUR)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new AbuseSettings(20, DAY, 0, DAY, 10, HOUR)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new AbuseSettings(20, DAY, 10, DAY, 0, HOUR)).isInstanceOf(IllegalStateException.class);
    }
}
