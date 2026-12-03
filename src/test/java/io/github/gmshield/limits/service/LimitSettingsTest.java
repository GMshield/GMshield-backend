package io.github.gmshield.limits.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ClassPathResource;

/** The limits application.yaml gives (Story 9.3), without the rest of the application. */
class LimitSettingsTest {

    private static final long MB = 1024L * 1024;
    private static final List<Long> DEFAULTS = List.of(100 * MB, 500 * MB, 500L, 50L, 85L);

    private static List<Long> values(String... environment) {
        YamlPropertiesFactoryBean factory = new YamlPropertiesFactoryBean();
        factory.setResources(new ClassPathResource("application.yaml"));
        Properties yaml = factory.getObject();
        String[] own = yaml.stringPropertyNames().stream().filter(name -> name.startsWith("gmshield.limits."))
                .map(name -> name + "=" + yaml.getProperty(name)).toArray(String[]::new);
        assertThat(own).hasSize(5);
        List<List<Long>> read = new java.util.ArrayList<>();
        new ApplicationContextRunner().withInitializer(context -> context.getBeanFactory()
                        .setConversionService(ApplicationConversionService.getSharedInstance()))
                .withUserConfiguration(LimitSettings.class).withPropertyValues(own)
                .withPropertyValues(environment).run(context -> {
                    LimitSettings settings = context.getBean(LimitSettings.class);
                    read.add(List.of(settings.fileBytes(), settings.storageBytes(), (long) settings.pagesPerMonth(),
                            (long) settings.questionsPerDay(), (long) settings.serverDiskPercent()));
                });
        return read.getFirst();
    }

    @Test
    void withNothingSetTheLimitsAreThoseOfTheStory() {
        assertThat(values()).isEqualTo(DEFAULTS);
    }

    @Test
    void eachVariableOverridesItsOwnLimitOnly() {
        Map<String, Integer> places = Map.of("GMSHIELD_LIMIT_FILE_SIZE=7MB", 0, "GMSHIELD_LIMIT_STORAGE=7MB", 1,
                "GMSHIELD_LIMIT_PAGES_PER_MONTH=7", 2, "GMSHIELD_LIMIT_QUESTIONS_PER_DAY=7", 3,
                "GMSHIELD_LIMIT_SERVER_DISK_PERCENT=7", 4);
        places.forEach((variable, place) -> {
            List<Long> expected = new java.util.ArrayList<>(DEFAULTS);
            expected.set(place, variable.endsWith("MB") ? 7 * MB : 7L);
            assertThat(values(variable)).as(variable).isEqualTo(expected);
        });
    }
}
