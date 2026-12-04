package io.github.gmshield;

import io.github.gmshield.administration.service.RestoreCheck;
import io.github.gmshield.shared.service.StartupSettings;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * The GMshield backend: one Spring modular monolith. Each direct sub-package is a module, split
 * into {@code web}, {@code service} and {@code data}; another module may use {@code service} only.
 */
@SpringBootApplication
public class GmshieldApplication {

    /** Exit status when the mode and the settings do not allow a start. */
    static final int EXIT_REFUSED = 78;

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

    /**
     * Decides from the environment whether to start. A refused start prints the refusal line and
     * gives nothing back: Spring is never created. Test mode adds the {@code test-mode} profile;
     * production adds {@code redis-tls} unless the development setup switched it off, and the restore check
     * (Story 10.6 part B) adds {@code restore-check} and starts no web server.
     */
    static Optional<SpringApplication> prepare(Map<String, String> environment, PrintStream out) {
        StartupSettings settings = StartupSettings.check(environment);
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
        return Optional.of(application);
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
