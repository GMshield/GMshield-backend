package io.github.gmshield.accounts.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.shared.service.JsonLineLogFormatter;
import java.net.ServerSocket;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

/**
 * The production mail sender (Story 8.1) against a closed local port: a failure is {@code server.unavailable} and its
 * log line names neither the address nor the text; STARTTLS and authentication are required; the app password loses
 * the spaces Gmail shows it with.
 */
class SmtpMailerTest {

    private static final String ADDRESS = "ana-smtp@example.test";
    private static final String TEXT = "Olá, mestre_ana! /confirm?token=segredo-do-link";

    @Test
    void aMailThatCannotBeSentIsUnavailableAndItsLogLineNamesNoAddressOrText() throws Exception {
        int port;
        try (ServerSocket socket = new ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            port = socket.getLocalPort();
        }
        SmtpMailer mailer = new SmtpMailer("127.0.0.1", port, "resenhasecretarpg@gmail.com", "abcdefghijklmnop");
        Logger logger = (Logger) LoggerFactory.getLogger(SmtpMailer.class);
        ListAppender<ILoggingEvent> logged = new ListAppender<>();
        logged.start();
        logger.addAppender(logged);
        try {
            assertThatThrownBy(() -> mailer.send(new OutgoingMail(OutgoingMail.CONFIRMATION, ADDRESS, "Assunto", TEXT)))
                    .isInstanceOfSatisfying(ApiException.class,
                            failure -> assertThat(failure.problem().code()).isEqualTo("server.unavailable"));
        } finally {
            logger.detachAppender(logged);
        }
        JsonLineLogFormatter formatter = new JsonLineLogFormatter();
        String lines = String.join("", logged.list.stream().map(formatter::format).toList());
        assertThat(lines).contains("mail.failed").doesNotContain(ADDRESS).doesNotContain(TEXT)
                .doesNotContain("segredo-do-link").doesNotContain("abcdefghijklmnop");
    }

    @Test
    void starttlsAndAuthenticationAreRequiredAndTheAppPasswordLosesItsSpaces() {
        SmtpMailer mailer = (SmtpMailer) new MailConfiguration().mailer("smtp.gmail.com", 587,
                "resenhasecretarpg@gmail.com", "abcd efgh ijkl mnop");

        assertThat(mailer.sender().getJavaMailProperties().getProperty("mail.smtp.starttls.required")).isEqualTo("true");
        assertThat(mailer.sender().getJavaMailProperties().getProperty("mail.smtp.auth")).isEqualTo("true");
        assertThat(mailer.sender().getPassword()).isEqualTo("abcdefghijklmnop");
        assertThat(mailer.sender().getUsername()).isEqualTo("resenhasecretarpg@gmail.com");
        assertThat(mailer.sender().getHost()).isEqualTo("smtp.gmail.com");
        assertThat(mailer.sender().getPort()).isEqualTo(587);
    }
}
