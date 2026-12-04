package io.github.gmshield.accounts.service;

import io.github.gmshield.shared.service.StartupSettings;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

/**
 * Where the mails of accounts go (Story 8.1), as {@link GoogleConfiguration} chooses Google. The {@link Mailer} every
 * flow gets is a {@link GuardedMailer} (Story 8.5: the limits per address and per day) around a {@link QueuedMailer}. Outside test mode it sends in the background through Gmail's SMTP from
 * {@code gmshield.mail.from}, shown as {@code gmshield.mail.from-name}, with the app password
 * {@code GMSHIELD_MAIL_APP_PASSWORD} (required by {@link StartupSettings} whenever password sign-up is on). In test mode
 * it runs inline into the in-memory outbox (or another {@link MailTransport} a test puts first), only when the pipeline
 * really started test mode. The {@link MailTransport} is a bean in both modes (Story 10.3): the incident notices' sender
 * ({@link IncidentNotices}) hands its mails to it directly.
 */
@Configuration
class MailConfiguration {

    @Bean
    @Primary
    Mailer guardedMailer(QueuedMailer queued, Guard guard) {
        return new GuardedMailer(queued, guard);
    }

    /**
     * Gmail's SMTP as the {@link MailTransport} bean (Story 10.3), so the incident notices' sender hands each mail over
     * itself and sees its failure. It is no {@code JavaMailSender}, so still no mail health check reaches Gmail.
     */
    @Bean
    @Profile("!" + StartupSettings.TEST_MODE_PROFILE)
    SmtpMailer smtpTransport(@Value("${gmshield.mail.host}") String host, @Value("${gmshield.mail.port}") int port,
                             @Value("${gmshield.mail.from}") String from,
                             @Value("${gmshield.mail.from-name:GMshield}") String fromName,
                             @Value("${gmshield.mail.app-password:}") String appPassword) {
        return smtp(host, port, from, fromName, appPassword);
    }

    @Bean
    @Profile("!" + StartupSettings.TEST_MODE_PROFILE)
    QueuedMailer mailer(MailTransport transport) {
        return QueuedMailer.background(transport);
    }

    /** Gmail's SMTP as configured. */
    static SmtpMailer smtp(String host, int port, String from, String fromName, String appPassword) {
        // Gmail shows the app password in groups of four with spaces; the spaces are not part of it.
        return new SmtpMailer(host, port, from, fromName, appPassword == null ? "" : appPassword.replace(" ", ""));
    }

    @Bean
    @Profile(StartupSettings.TEST_MODE_PROFILE)
    MailStandIn mailStandIn(Environment environment) {
        if (!StartupSettings.TEST_MODE.equals(environment.getProperty(StartupSettings.MODE))) {
            throw new IllegalStateException("the test-mode profile needs " + StartupSettings.MODE + "=test");
        }
        return new MailStandIn();
    }

    @Bean
    @Profile(StartupSettings.TEST_MODE_PROFILE)
    QueuedMailer testModeMailer(MailTransport transport) {
        return QueuedMailer.inline(transport);
    }
}
