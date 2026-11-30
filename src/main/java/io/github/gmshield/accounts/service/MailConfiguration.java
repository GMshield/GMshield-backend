package io.github.gmshield.accounts.service;

import io.github.gmshield.shared.service.StartupSettings;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

/**
 * Where the mails of accounts go (Story 8.1), as {@link GoogleConfiguration} chooses Google. Outside test mode
 * Gmail's SMTP from {@code gmshield.mail.from}, with the app password {@code GMSHIELD_MAIL_APP_PASSWORD} (required by
 * {@link StartupSettings} whenever password sign-up is on). In test mode the in-memory outbox, only when the pipeline
 * really started test mode.
 */
@Configuration
class MailConfiguration {

    @Bean
    @Profile("!" + StartupSettings.TEST_MODE_PROFILE)
    Mailer mailer(@Value("${gmshield.mail.host}") String host, @Value("${gmshield.mail.port}") int port,
                  @Value("${gmshield.mail.from}") String from, @Value("${gmshield.mail.app-password:}") String appPassword) {
        // Gmail shows the app password in groups of four with spaces; the spaces are not part of it.
        return new SmtpMailer(host, port, from, appPassword == null ? "" : appPassword.replace(" ", ""));
    }

    @Bean
    @Profile(StartupSettings.TEST_MODE_PROFILE)
    MailStandIn mailStandIn(Environment environment) {
        if (!StartupSettings.TEST_MODE.equals(environment.getProperty(StartupSettings.MODE))) {
            throw new IllegalStateException("the test-mode profile needs " + StartupSettings.MODE + "=test");
        }
        return new MailStandIn();
    }
}
