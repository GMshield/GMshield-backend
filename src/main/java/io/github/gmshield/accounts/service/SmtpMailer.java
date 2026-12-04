package io.github.gmshield.accounts.service;

import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;
import java.io.UnsupportedEncodingException;
import java.util.Properties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.mail.javamail.MimeMessageHelper;

/**
 * Gmail's SMTP (Story 8.1): {@code smtp.gmail.com:587} with STARTTLS required, authenticated as the sender address
 * with its app password. Each mail is multipart: the plain text and its HTML version, from "{@code from-name}
 * &lt;from&gt;". Its JavaMailSender is built here and is no bean, so no mail health check reaches Gmail. A failure is thrown
 * on as Spring's {@code MailException}; {@link QueuedMailer} logs it as {@code mail.failed} by its class only (an SMTP
 * answer can quote the address).
 */
final class SmtpMailer implements MailTransport {

    private static final Logger log = LoggerFactory.getLogger(SmtpMailer.class);
    private static final String TIMEOUT_MILLIS = "10000";

    private final JavaMailSenderImpl sender;
    private final String from;
    private final String fromName;

    SmtpMailer(String host, int port, String from, String fromName, String appPassword) {
        this.from = from;
        this.fromName = fromName;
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

    /** The message of {@code mail} as it is sent (its parts and headers), without sending it; for tests. */
    MimeMessage prepared(OutgoingMail mail) throws MessagingException, UnsupportedEncodingException {
        MimeMessage mime = sender.createMimeMessage();
        prepare(mime, mail);
        mime.saveChanges();
        return mime;
    }

    @Override
    public void deliver(OutgoingMail mail) {
        // A preparation or sending failure is a MailException, thrown on to the queue.
        sender.send(mime -> prepare(mime, mail));
        log.atInfo().addKeyValue("kind", mail.kind()).log("mail.sent");
    }

    private void prepare(MimeMessage mime, OutgoingMail mail) throws MessagingException, UnsupportedEncodingException {
        MimeMessageHelper message = new MimeMessageHelper(mime, true, "UTF-8");
        message.setFrom(from, fromName);
        message.setTo(mail.to());
        message.setSubject(mail.subject());
        message.setText(mail.text(), mail.html());
    }
}
