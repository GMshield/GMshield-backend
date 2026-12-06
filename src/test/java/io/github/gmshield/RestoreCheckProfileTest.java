package io.github.gmshield;

import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

/**
 * The restore check's profile (Story 10.6 part B) starts no schedule and no fill at start: every switch
 * ({@code @ConditionalOnProperty} on a {@code gmshield.*.enabled} name) of the production classes is off in
 * {@code application-restore-check.yaml}, so a switch added later without it fails here. One exception: the
 * master-key pass at start (F6), which writes nothing under this profile.
 */
class RestoreCheckProfileTest {

    @Test
    void everySwitchOfAScheduleOrAFillAtStartIsOffInTheRestoreCheckProfile() throws IOException {
        Set<String> switches = new TreeSet<>();
        for (JavaClass type : new ClassFileImporter().withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages(GmshieldApplication.class.getPackageName())) {
            ConditionalOnProperty condition = type.reflect().getAnnotation(ConditionalOnProperty.class);
            if (condition != null) {
                Arrays.stream(condition.name()).filter(name -> name.startsWith("gmshield.") && name.endsWith(".enabled"))
                        .forEach(switches::add);
            }
        }
        List<PropertySource<?>> yaml = new YamlPropertySourceLoader().load("restore-check",
                new ClassPathResource("application-restore-check.yaml"));

        assertThat(switches).contains("gmshield.jobs.sweep.enabled", "gmshield.library.deletion-sweep.enabled",
                "gmshield.accounts.incident-mail.enabled");
        List<String> notOff = new ArrayList<>();
        // The master-key pass at start (F6) stays on: under this profile it writes nothing and only reports whether the
        // restored data keys open under the keys held (MasterKeyRewrapTest proves it writes nothing there).
        switches.remove("gmshield.vault.master-rewrap.enabled");
        for (String name : switches) {
            if (!"false".equals(String.valueOf(yaml.getFirst().getProperty(name)))) {
                notOff.add(name);
            }
        }
        assertThat(notOff).isEmpty();
    }
}
