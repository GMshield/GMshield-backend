package io.github.gmshield.accounts.service;

/**
 * What hands one mail over for delivery, under {@link QueuedMailer}: Gmail's SMTP ({@link SmtpMailer}) or test mode's
 * outbox ({@link MailStandIn}). It logs {@code mail.sent} once the mail is handed over and throws when it cannot be;
 * the exception's message may quote the address, so only its class is ever logged.
 */
public interface MailTransport {

    /** Hands {@code mail} over, or throws. */
    void deliver(OutgoingMail mail);
}
