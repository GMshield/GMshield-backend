package io.github.gmshield.accounts.service;

import io.github.gmshield.shared.service.ApiException;
import java.util.Properties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.mail.MailException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSenderImpl;

/**
 * Gmail's SMTP (Story 8.1): {@code smtp.gmail.com:587} with STARTTLS required, authenticated as the sender address
 * with its app password. The sender is built here and is no bean, so no mail health check reaches Gmail. A failure
 * is logged by its exception class only (an SMTP answer can quote the address) and answered as {@code server.unavailable}.
 */
final class SmtpMailer implements Mailer {

    private static final Logger log = LoggerFactory.getLogger(SmtpMailer.class);
    private static final String TIMEOUT_MILLIS = "10000";

    private final JavaMailSenderImpl sender;
    private final String from;

    SmtpMailer(String host, int port, String from, String appPassword) {
        this.from = from;
        sender = new JavaMailSenderImpl();
        sender.setHost(host);
        sender.setPort(port);
        sender.setUsername(from);
        sender.setPassword(appPassword);
        sender.setDefaultEncoding("UTF-8");
        Properties properties = sender.getJavaMailProperties();
        properties.put("mail.transport.protocol", "smtp");
        properties.put("mail.smtp.auth", "true");
        properties.put("mail.smtp.starttls.enable", "true");
        properties.put("mail.smtp.starttls.required", "true");
        properties.put("mail.smtp.ssl.checkserveridentity", "true");
        properties.put("mail.smtp.connectiontimeout", TIMEOUT_MILLIS);
        properties.put("mail.smtp.timeout", TIMEOUT_MILLIS);
        properties.put("mail.smtp.writetimeout", TIMEOUT_MILLIS);
    }

    /** The configured sender, for tests of its settings. */
    JavaMailSenderImpl sender() {
        return sender;
    }

    @Override
    public void send(OutgoingMail mail) {
        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom(from);
        message.setTo(mail.to());
        message.setSubject(mail.subject());
        message.setText(mail.text());
        try {
            sender.send(message);
        } catch (MailException failed) {
            log.atWarn().addKeyValue("kind", mail.kind()).addKeyValue("failure", failed.getClass().getSimpleName())
                    .log("mail.failed");
            throw new ApiException(AccountProblems.MAIL_UNAVAILABLE);
        }
        log.atInfo().addKeyValue("kind", mail.kind()).log("mail.sent");
    }
}
