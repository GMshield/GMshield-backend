package io.github.gmshield;

import io.github.gmshield.administration.service.RestoreCheck;
import io.github.gmshield.shared.service.SecretFiles;
import io.github.gmshield.shared.service.StartupSettings;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.event.ApplicationEnvironmentPreparedEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;

/**
 * The GMshield backend: one Spring modular monolith. Each direct sub-package is a module, split
 * into {@code web}, {@code service} and {@code data}; another module may use {@code service} only.
 */
@SpringBootApplication
public class GmshieldApplication {

    /** Exit status when the mode and the settings do not allow a start. */
    static final int EXIT_REFUSED = 78;
    /** The property source of the secrets given as files (F17 part A): first, above every other. */
    static final String SECRET_FILES_SOURCE = "gmshieldSecretFiles";

    public static void main(String[] args) {
        Optional<SpringApplication> application = prepare(System.getenv(), System.out);
        if (application.isEmpty()) {
            System.exit(EXIT_REFUSED);
        }
        if (application.get().getAdditionalProfiles().contains(StartupSettings.RESTORE_CHECK_PROFILE)) {
            System.exit(restoreCheck(application.get(), Path.of(System.getenv(StartupSettings.RESTORE_CHECK).strip()),
                    args));
        }
        boolean testMode = application.get().getAdditionalProfiles().contains(StartupSettings.TEST_MODE_PROFILE);
        application.get().run(args);
        LoggerFactory.getLogger(GmshieldApplication.class).atInfo()
                .addKeyValue("mode", testMode ? StartupSettings.TEST_MODE : "production")
                .log("application.started");
    }

    /** As {@link #prepare(Map, Path, PrintStream)} with the secrets' folder {@link SecretFiles#SECRETS_DIR}. */
    static Optional<SpringApplication> prepare(Map<String, String> environment, PrintStream out) {
        return prepare(environment, Path.of(SecretFiles.SECRETS_DIR), out);
    }

    /**
     * Decides from the environment and the secret files whether to start. A refused start prints the refusal line and
     * gives nothing back: Spring is never created. Test mode adds the {@code test-mode} profile;
     * production adds {@code redis-tls} unless the development setup switched it off, and the restore check
     * (Story 10.6 part B) adds {@code restore-check} and starts no web server.
     *
     * <p>F17 part A: each production secret may come as a file in {@code secrets} ({@link SecretFiles}). Their values are
     * checked with the environment, then given to Spring as its first property source, so every {@code ${...}}
     * placeholder reads them as it reads the environment; {@code System.getenv} never holds them. That source wins over
     * command-line arguments and system properties too (the conflict check sees only the environment). The values are
     * never logged, which holds while nothing dumps Spring's environment (today only {@code /actuator/health} answers).
     * Spring's {@code configtree:} import is not used: it has no conflict refusal, size limit or UTF-8 check, and comes
     * after this start-up check.
     */
    static Optional<SpringApplication> prepare(Map<String, String> environment, Path secrets, PrintStream out) {
        return prepare(environment, secrets, Path.of(StartupSettings.CERTS_DIR), out);
    }

    /** As {@link #prepare(Map, Path, PrintStream)}, with the folder the HTTPS listener's leaf is read from. */
    static Optional<SpringApplication> prepare(Map<String, String> environment, Path secrets, Path certificates,
                                               PrintStream out) {
        SecretFiles.Read files = SecretFiles.read(secrets, StartupSettings.SECRETS, environment);
        StartupSettings settings = files.refused()
                ? StartupSettings.refusedBy(files.refusalReason(), files.refusedSettings())
                : StartupSettings.check(files.merged(environment), certificates);
        if (settings.refused()) {
            // Printed before Spring and its logging exist: same one-line JSON shape, names only.
            out.println(settings.refusalLine());
            return Optional.empty();
        }
        SpringApplication application = new SpringApplication(GmshieldApplication.class);
        application.setAdditionalProfiles(settings.profiles().toArray(String[]::new));
        if (settings.restoreCheck()) {
            application.setWebApplicationType(WebApplicationType.NONE);
        }
        if (!files.values().isEmpty()) {
            application.addListeners(new SecretFilesSource(files.values()));
        }
        return Optional.of(application);
    }

    /**
     * Puts the secrets read from files first among the environment's property sources, once Spring has prepared it and
     * before any bean reads a setting. The values are never logged.
     */
    static final class SecretFilesSource implements ApplicationListener<ApplicationEnvironmentPreparedEvent> {

        private final Map<String, String> values;

        SecretFilesSource(Map<String, String> values) {
            this.values = Map.copyOf(values);
        }

        @Override
        public void onApplicationEvent(ApplicationEnvironmentPreparedEvent event) {
            event.getEnvironment().getPropertySources()
                    .addFirst(new MapPropertySource(SECRET_FILES_SOURCE, new HashMap<>(values)));
        }
    }

    /**
     * The restore check (Story 10.6 part B): a start as any other (Flyway, then the ledger's replay at ready), without
     * an HTTP listener or a schedule, then {@link RestoreCheck#run} once, then the end. Answers the exit status:
     * {@link RestoreCheck#EXIT_START_FAILED} when the application does not start (a Flyway error among others), or when
     * anything else throws on the way (the check itself, the context's close), with one {@code restore_check.failed}
     * line naming the error's type only.
     */
    static int restoreCheck(SpringApplication application, Path manifest, String[] args) {
        try (ConfigurableApplicationContext context = application.run(args)) {
            return context.getBean(RestoreCheck.class).run(manifest).exitStatus();
        } catch (RuntimeException | Error failure) {
            LoggerFactory.getLogger(GmshieldApplication.class).atError()
                    .addKeyValue("code", RestoreCheck.START_FAILED)
                    .addKeyValue("errorType", failure.getClass().getName()).log("restore_check.failed");
            return RestoreCheck.EXIT_START_FAILED;
        }
    }
}
