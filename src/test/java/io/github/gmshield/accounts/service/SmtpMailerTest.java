package io.github.gmshield.accounts.service;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.gmshield.library.service.Language;
import io.github.gmshield.shared.service.JsonLineLogFormatter;
import jakarta.mail.Multipart;
import jakarta.mail.Part;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import java.io.ByteArrayOutputStream;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

/**
 * The production mail sender (Story 8.1) against a closed local port, under the queue: a failure is {@code mail.failed}
 * and its log line names neither the address nor the text; STARTTLS and authentication are required; the app password
 * loses the spaces Gmail shows it with; each mail is multipart (plain text and HTML) from "GMshield".
 */
class SmtpMailerTest {

    private static final String ADDRESS = "ana-smtp@example.test";
    private static final String TEXT = "Olá, mestre_ana! /confirm?token=segredo-do-link";

    @Test
    void aMailThatCannotBeSentIsLoggedByKindAndItsLogLineNamesNoAddressOrText() throws Exception {
        int port;
        try (ServerSocket socket = new ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            port = socket.getLocalPort();
        }
        Mailer mailer = QueuedMailer.inline(MailConfiguration.smtp("127.0.0.1", port, "resenhasecretarpg@gmail.com",
                "GMshield", "abcdefghijklmnop"));
        Logger logger = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        ListAppender<ILoggingEvent> logged = new ListAppender<>();
        logged.start();
        logger.addAppender(logged);
        try {
            // Never throws: the answer does not depend on the mail.
            mailer.send(new OutgoingMail(OutgoingMail.CONFIRMATION, ADDRESS, "Assunto", TEXT, "<p>" + TEXT + "</p>"));
        } finally {
            logger.detachAppender(logged);
        }
        JsonLineLogFormatter formatter = new JsonLineLogFormatter();
        String lines = String.join("", logged.list.stream().map(formatter::format).toList());
        assertThat(lines).contains("mail.failed").contains("\"kind\":\"confirmation\"").doesNotContain("mail.sent")
                .doesNotContain(ADDRESS).doesNotContain(TEXT).doesNotContain("segredo-do-link")
                .doesNotContain("abcdefghijklmnop");
    }

    @Test
    void starttlsAndAuthenticationAreRequiredAndTheAppPasswordLosesItsSpaces() {
        SmtpMailer mailer = MailConfiguration.smtp("smtp.gmail.com", 587, "resenhasecretarpg@gmail.com", "GMshield",
                "abcd efgh ijkl mnop");

        assertThat(mailer.sender().getJavaMailProperties().getProperty("mail.smtp.starttls.required")).isEqualTo("true");
        assertThat(mailer.sender().getJavaMailProperties().getProperty("mail.smtp.auth")).isEqualTo("true");
        assertThat(mailer.sender().getJavaMailProperties().getProperty("mail.smtp.timeout")).isEqualTo("10000");
        assertThat(mailer.sender().getPassword()).isEqualTo("abcdefghijklmnop");
        assertThat(mailer.sender().getUsername()).isEqualTo("resenhasecretarpg@gmail.com");
        assertThat(mailer.sender().getHost()).isEqualTo("smtp.gmail.com");
        assertThat(mailer.sender().getPort()).isEqualTo(587);
    }

    @Test
    void theProductionMailerSendsOnTheBackgroundSenderAfterSendReturns() throws Exception {
        int port;
        try (ServerSocket socket = new ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            port = socket.getLocalPort();
        }
        MailConfiguration configuration = new MailConfiguration();
        Mailer mailer = configuration.mailer(configuration.smtpTransport("127.0.0.1", port, "resenhasecretarpg@gmail.com",
                "GMshield", "abcd efgh ijkl mnop"));
        Logger logger = (Logger) LoggerFactory.getLogger(QueuedMailer.class);
        ListAppender<ILoggingEvent> logged = new ListAppender<>();
        logged.list = new java.util.concurrent.CopyOnWriteArrayList<>();
        logged.start();
        logger.addAppender(logged);
        try {
            mailer.send(new OutgoingMail(OutgoingMail.CONFIRMATION, ADDRESS, "Assunto", TEXT, "<p>x</p>"));
            ((QueuedMailer) mailer).settled().get(30, java.util.concurrent.TimeUnit.SECONDS);
        } finally {
            ((QueuedMailer) mailer).stop();
            logger.detachAppender(logged);
        }
        // Delivered, and failed, on the sender's thread, not in the caller's.
        assertThat(logged.list).filteredOn(event -> "mail.failed".equals(event.getFormattedMessage())).singleElement()
                .satisfies(event -> assertThat(event.getThreadName()).startsWith("mail-sender-")
                        .isNotEqualTo(Thread.currentThread().getName()));
    }

    @Test
    void aMailIsMultipartWithThePlainTextAndTheHtmlFromGmshield() throws Exception {
        SmtpMailer mailer = MailConfiguration.smtp("smtp.gmail.com", 587, "resenhasecretarpg@gmail.com", "GMshield", "x");
        OutgoingMail mail = new AccountMails("https://gmshield.example").confirmation(ADDRESS, "mestre_ana",
                "T".repeat(43), Language.PT_BR);

        MimeMessage message = mailer.prepared(mail);

        // Matrix row "Sender": From shows "GMshield".
        InternetAddress from = (InternetAddress) message.getFrom()[0];
        assertThat(from.getAddress()).isEqualTo("resenhasecretarpg@gmail.com");
        assertThat(from.getPersonal()).isEqualTo("GMshield");
        assertThat(message.getSubject()).isEqualTo("Confirme seu endereço no GMshield");
        assertThat(((InternetAddress) message.getAllRecipients()[0]).getAddress()).isEqualTo(ADDRESS);
        List<Part> leaves = new ArrayList<>();
        collect(message, leaves);
        assertThat(leaves).extracting(part -> part.getContentType().split(";")[0].strip().toLowerCase())
                .containsExactly("text/plain", "text/html");
        assertThat((String) leaves.get(0).getContent()).isEqualTo(mail.text());
        assertThat((String) leaves.get(1).getContent()).isEqualTo(mail.html());
        assertThat(leaves.get(1).getContentType()).containsIgnoringCase("charset=UTF-8");
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        message.writeTo(raw);
        assertThat(raw.toString(StandardCharsets.US_ASCII)).contains("multipart/alternative");
    }

    private static void collect(Part part, List<Part> leaves) throws Exception {
        if (part.isMimeType("multipart/*")) {
            Multipart multipart = (Multipart) part.getContent();
            for (int index = 0; index < multipart.getCount(); index++) {
                collect(multipart.getBodyPart(index), leaves);
            }
        } else {
            leaves.add(part);
        }
    }
}
